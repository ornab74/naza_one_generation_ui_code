package com.qroadscan.nazacam

import android.annotation.SuppressLint
import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import androidx.core.content.FileProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.max
import kotlin.math.min

private object HardenedContract {
    const val protocol = 1
    const val methods = "naza.cam/native"
    const val events = "naza.cam/events"
    const val notificationChannel = "naza_cam_recording"
    const val notificationId = 7401
    const val actionStop = "com.qroadscan.nazacam.STOP_RECORDING"
    const val databaseName = "naza_cam_recordings.sqlite3"
    const val keyAlias = "naza_cam_native_metadata_key_v1"
    const val mimeHevc = "video/hevc"
    const val mimeAvc = "video/avc"
    const val mib = 1024L * 1024L
    const val gib = 1024L * mib
    const val monitorMs = 5000L
    const val maxRecords = 100000
    const val maxMetadataBytes = 64 * 1024
    const val logTag = "NazaCam"
}

private fun utcNow(): String = Instant.now().toString()
private fun randomId(): String = UUID.randomUUID().toString().replace("-", "")

private fun Map<*, *>.stringValue(key: String, fallback: String = ""): String =
    this[key]?.toString() ?: fallback

private fun Map<*, *>.boolValue(key: String, fallback: Boolean = false): Boolean =
    this[key] as? Boolean ?: fallback

private fun Map<*, *>.intValue(key: String, fallback: Int, minimum: Int, maximum: Int): Int =
    ((this[key] as? Number)?.toInt() ?: fallback).coerceIn(minimum, maximum)

private fun Map<*, *>.longValue(key: String, fallback: Long, minimum: Long, maximum: Long): Long =
    ((this[key] as? Number)?.toLong() ?: fallback).coerceIn(minimum, maximum)

private fun Map<*, *>.mapValue(key: String): Map<*, *> =
    this[key] as? Map<*, *> ?: emptyMap<String, Any>()

private fun validRecordId(value: String): Boolean =
    value.length in 1..64 && value.all { it.isLetterOrDigit() || it == '_' || it == '-' }

internal class HardenedKeyVault(
    private val context: Context,
    private val alias: String = HardenedContract.keyAlias,
    private val databaseName: String = HardenedContract.databaseName,
    private val scope: String = "recording",
) {
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun initialize() {
        key()
    }

    @Synchronized
    private fun key(): SecretKey {
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey) return existing

        check(!databaseContainsEncryptedRows()) {
            "Encrypted $scope data exists but its Android Keystore key is unavailable"
        }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    private fun databaseContainsEncryptedRows(): Boolean {
        val file = context.getDatabasePath(databaseName)
        if (!file.isFile || file.length() == 0L) return false

        var database: SQLiteDatabase? = null
        try {
            database = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            val hasRecordsTable = database.query(
                "sqlite_master",
                arrayOf("name"),
                "type = ? AND name = ?",
                arrayOf("table", "records"),
                null,
                null,
                null,
                "1",
            ).use { it.moveToFirst() }
            if (!hasRecordsTable) return false
            return database.query(
                "records",
                arrayOf("id"),
                null,
                null,
                null,
                null,
                null,
                "1",
            ).use { it.moveToFirst() }
        } catch (exception: SQLiteException) {
            throw IllegalStateException(
                "Unable to inspect the existing encrypted $scope index",
                exception,
            )
        } finally {
            database?.close()
        }
    }

    data class Encrypted(val nonce: ByteArray, val ciphertext: ByteArray)

    private fun associatedData(id: String): ByteArray =
        "naza-cam|$scope|$id".toByteArray(StandardCharsets.UTF_8)

    fun encrypt(id: String, plaintext: ByteArray): Encrypted {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(associatedData(id))
        return Encrypted(cipher.iv, cipher.doFinal(plaintext))
    }

    fun decrypt(id: String, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        require(nonce.size == 12) { "Invalid AES-GCM nonce" }
        require(ciphertext.size >= 16) { "Invalid AES-GCM ciphertext" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
        cipher.updateAAD(associatedData(id))
        return cipher.doFinal(ciphertext)
    }
}

private data class HardenedRecord(
    val id: String,
    val fileName: String,
    val started: String,
    val ended: String,
    val bytes: Long,
    val protected: Boolean = false,
    val verified: Boolean = false,
    val cameraId: String = "",
    val cameraRole: String = "unknown",
    val sessionId: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val codec: String = "",
    val orientation: Int = 0,
    val evidenceSequence: Long = 0L,
    val videoSha256: String = "",
    val plainBytes: Long = 0L,
) {
    fun evidenceMeta() = EvidenceMeta(
        id, cameraId, cameraRole, sessionId, started, ended, width, height,
        fps, codec, orientation,
    )

    fun sealedClip() = SealedClip(evidenceSequence, videoSha256, plainBytes)

    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("fileName", fileName)
        .put("started", started)
        .put("ended", ended)
        .put("bytes", bytes)
        .put("protected", protected)
        .put("verified", verified)
        .put("cameraId", cameraId)
        .put("cameraRole", cameraRole)
        .put("sessionId", sessionId)
        .put("width", width)
        .put("height", height)
        .put("fps", fps)
        .put("codec", codec)
        .put("orientation", orientation)
        .put("evidenceSequence", evidenceSequence)
        .put("videoSha256", videoSha256)
        .put("plainBytes", plainBytes)

    fun map(): Map<String, Any> = mapOf(
        "id" to id,
        "fileName" to fileName,
        "started" to started,
        "ended" to ended,
        "bytes" to bytes,
        "protected" to protected,
        "verified" to verified,
        "cameraId" to cameraId,
        "cameraRole" to cameraRole,
        "sessionId" to sessionId,
        "width" to width,
        "height" to height,
        "fps" to fps,
        "codec" to codec,
        "orientation" to orientation,
        "evidenceSequence" to evidenceSequence,
        "videoSha256" to videoSha256,
        "plainBytes" to plainBytes,
    )

    companion object {
        fun fromJson(json: JSONObject): HardenedRecord = HardenedRecord(
            id = json.getString("id"),
            fileName = json.getString("fileName"),
            started = json.getString("started"),
            ended = json.getString("ended"),
            bytes = json.getLong("bytes"),
            protected = json.optBoolean("protected"),
            verified = json.optBoolean("verified"),
            cameraId = json.optString("cameraId"),
            cameraRole = json.optString("cameraRole", "unknown"),
            sessionId = json.optString("sessionId"),
            width = json.optInt("width"),
            height = json.optInt("height"),
            fps = json.optInt("fps"),
            codec = json.optString("codec"),
            orientation = json.optInt("orientation"),
            evidenceSequence = json.optLong("evidenceSequence"),
            videoSha256 = json.optString("videoSha256"),
            plainBytes = json.optLong("plainBytes"),
        )
    }
}

private class HardenedIndex(
    context: Context,
    private val vault: HardenedKeyVault,
) : SQLiteOpenHelper(context, HardenedContract.databaseName, null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Do not issue query-returning PRAGMAs through execSQL(). Android's
        // SQLite wrapper rejects those on some vendor builds.
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE records(
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                id TEXT NOT NULL UNIQUE,
                nonce BLOB NOT NULL,
                payload BLOB NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Explicit encrypted-index migration required: $oldVersion -> $newVersion")
    }

    @Synchronized
    fun save(record: HardenedRecord) {
        require(validRecordId(record.id)) { "Invalid recording id" }
        val plaintext = record.json().toString().toByteArray(StandardCharsets.UTF_8)
        require(plaintext.size <= HardenedContract.maxMetadataBytes) {
            "Recording metadata exceeds the safe size limit"
        }
        try {
            val encrypted = vault.encrypt(record.id, plaintext)
            val values = ContentValues().apply {
                put("id", record.id)
                put("nonce", encrypted.nonce)
                put("payload", encrypted.ciphertext)
            }
            val database = writableDatabase
            database.beginTransaction()
            try {
                val changed = database.update("records", values, "id = ?", arrayOf(record.id))
                if (changed == 0) database.insertOrThrow("records", null, values)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun decode(id: String, nonce: ByteArray, payload: ByteArray): HardenedRecord {
        require(nonce.size == 12) { "Invalid encrypted-record nonce" }
        require(payload.size in 16..(HardenedContract.maxMetadataBytes + 16)) {
            "Invalid encrypted-record payload size"
        }
        val plaintext = vault.decrypt(id, nonce, payload)
        try {
            val record = HardenedRecord.fromJson(
                JSONObject(String(plaintext, StandardCharsets.UTF_8)),
            )
            check(record.id == id && validRecordId(record.id)) {
                "Encrypted recording identity mismatch"
            }
            check(record.fileName.isNotBlank() && record.bytes >= 0L) {
                "Invalid encrypted recording metadata"
            }
            Instant.parse(record.started)
            Instant.parse(record.ended)
            return record
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun get(id: String): HardenedRecord? {
        require(validRecordId(id)) { "Invalid recording id" }
        readableDatabase.query(
            "records",
            arrayOf("id", "nonce", "payload"),
            "id = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return decode(cursor.getString(0), cursor.getBlob(1), cursor.getBlob(2))
        }
    }

    @Synchronized
    fun list(newestFirst: Boolean = true): List<HardenedRecord> {
        val database = readableDatabase
        val count = android.database.DatabaseUtils.queryNumEntries(database, "records")
        check(count <= HardenedContract.maxRecords) {
            "Recording index exceeds the safe record limit"
        }
        val result = ArrayList<HardenedRecord>(count.toInt())
        database.query(
            "records",
            arrayOf("id", "nonce", "payload"),
            null,
            null,
            null,
            null,
            "sequence ${if (newestFirst) "DESC" else "ASC"}",
            HardenedContract.maxRecords.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(decode(cursor.getString(0), cursor.getBlob(1), cursor.getBlob(2)))
            }
        }
        return result
    }

    @Synchronized
    fun delete(id: String) {
        require(validRecordId(id)) { "Invalid recording id" }
        writableDatabase.delete("records", "id = ?", arrayOf(id))
    }
}

private class HardenedStorage(
    private val context: Context,
    private val index: HardenedIndex,
) {
    val root: File = File(context.filesDir, "recordings").apply {
        check(exists() || mkdirs()) { "Unable to create recording directory" }
    }.canonicalFile

    var maximumBytes: Long = 16L * HardenedContract.gib
    var reserveBytes: Long = 2L * HardenedContract.gib
    var retentionHours: Long = 72L
    var adaptiveRetention: Boolean = true

    private val records = LinkedHashMap<String, HardenedRecord>()
    private var indexedBytes = 0L
    private var protectedBytes = 0L
    private val activeFiles = LinkedHashMap<String, Long>()
    private val activeBytes: Long get() = activeFiles.values.sum()
    private var pendingSeals = 0
    private val pendingRecords = LinkedHashMap<String, HardenedRecord>()
    private val pendingProtection = HashSet<String>()
    private var missingSealedCount = 0
    private val sealExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val evidence by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        EvidenceVault(context, root)
    }

    fun ensureEvidence() {
        evidence.fingerprint()
    }

    @Synchronized
    fun pending(): Int = pendingSeals
    private var orphanBytes = 0L
    private var validCount = 0
    private var lastReconcileMs = 0L

    init {
        for (record in index.list(newestFirst = false)) {
            records[record.id] = record
        }
        reconcile(force = true)
    }

    private fun fileFor(record: HardenedRecord): File {
        require(!record.fileName.contains('/') && !record.fileName.contains('\\')) {
            "Invalid recording filename"
        }
        val file = File(root, record.fileName).canonicalFile
        require(file.path.startsWith(root.path + File.separator)) {
            "Recording path escaped application storage"
        }
        return file
    }

    private fun fileForName(fileName: String): File {
        require(fileName.isNotBlank() && !fileName.contains('/') && !fileName.contains('\\')) {
            "Invalid recording filename"
        }
        val file = File(root, fileName).canonicalFile
        require(file.path.startsWith(root.path + File.separator)) {
            "Recording path escaped application storage"
        }
        return file
    }

    fun freeBytes(): Long = StatFs(root.absolutePath).availableBytes
    fun totalBytes(): Long = StatFs(root.absolutePath).totalBytes

    @Synchronized
    private fun reconcile(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastReconcileMs < 5 * 60 * 1000L) return

        var newIndexedBytes = 0L
        var newProtectedBytes = 0L
        var newValidCount = 0
        var newMissingSealedCount = 0
        val missing = ArrayList<String>()
        val indexedNames = HashSet<String>()

        for ((id, record) in records) {
            val file = fileFor(record)
            if (!file.isFile) {
                // Never silently erase the encrypted index of a sealed clip.
                if (record.evidenceSequence == 0L) missing.add(id) else newMissingSealedCount++
                continue
            }
            val size = file.length()
            indexedNames.add(record.fileName)
            newIndexedBytes += size
            if (record.protected) newProtectedBytes += size
            newValidCount++
        }

        for (id in missing) {
            index.delete(id)
            records.remove(id)
        }

        val activeNames = activeFiles.keys.toSet()
        var newOrphanBytes = 0L
        root.listFiles()?.forEach { file ->
            if (!file.isFile || file.name in indexedNames || file.name in activeNames) return@forEach
            if (file.length() == 0L && file.name.endsWith(".partial")) {
                file.delete()
            } else {
                newOrphanBytes += file.length()
            }
        }

        indexedBytes = newIndexedBytes
        protectedBytes = newProtectedBytes
        validCount = newValidCount
        missingSealedCount = newMissingSealedCount
        orphanBytes = newOrphanBytes
        lastReconcileMs = now
    }

    @Synchronized
    fun beginActive(fileName: String) {
        fileForName(fileName)
        check(fileName !in activeFiles) { "Recording segment already active" }
        activeFiles[fileName] = 0L
    }

    @Synchronized
    fun updateActiveBytes(fileName: String, bytes: Long) {
        if (fileName in activeFiles) activeFiles[fileName] = max(0L, bytes)
    }

    @Synchronized
    fun endActive(fileName: String?, preserveAsOrphan: Boolean) {
        if (fileName == null) return
        val tracked = activeFiles.remove(fileName) != null
        if (tracked && preserveAsOrphan) {
            val file = fileForName(fileName)
            if (file.isFile) orphanBytes += file.length()
        }
    }

    @Synchronized
    private fun preserveRaw(raw: File, id: String) {
        val recovery = fileForName("$id.unsealed")
        val renamed = raw.isFile && !recovery.exists() && raw.renameTo(recovery)
        endActive(raw.name, preserveAsOrphan = !renamed)
        if (renamed) noteOrphan(recovery)
    }

    /**
     * Finalize on a bounded, serial evidence worker, not the camera/drain thread.
     * The raw MP4 stays private and accounted for until authenticated encryption
     * and the existing SQLite index have both committed.
     */
    @Synchronized
    fun queueSeal(
        record: HardenedRecord,
        raw: File,
        onFinalized: (HardenedRecord) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val encrypted = fileForName(record.id + ".ncz")
        try {
            check(pendingSeals < 4) { "Evidence sealing is falling behind" }
            check(maintain(raw.length() + raw.length() / 100L + HardenedContract.mib)) {
                "Insufficient space to seal the recording"
            }
            beginActive(encrypted.name)
            pendingSeals++
            pendingRecords[record.id] = record
            sealExecutor.execute {
                try {
                    val clip = evidence.seal(raw, encrypted, record.evidenceMeta())
                    val sealed = record.copy(
                        fileName = encrypted.name,
                        bytes = encrypted.length(),
                        evidenceSequence = clip.sequence,
                        videoSha256 = clip.sha256,
                        plainBytes = clip.plainBytes,
                    )
                    val committed = synchronized(this) {
                        val pinned = if (record.id in pendingProtection) sealed.copy(protected = true) else sealed
                        register(pinned)
                        check(raw.delete()) { "Sealed video retained but plaintext cleanup failed" }
                        endActive(raw.name, preserveAsOrphan = false)
                        endActive(encrypted.name, preserveAsOrphan = false)
                        pinned
                    }
                    onFinalized(committed)
                } catch (exception: Exception) {
                    synchronized(this) {
                        preserveRaw(raw, record.id)
                        endActive(encrypted.name, preserveAsOrphan = record.id !in records)
                    }
                    onFailure("Evidence sealing failed; recovery data retained: " +
                        (exception.message ?: exception.javaClass.simpleName))
                } finally {
                    synchronized(this) {
                        pendingRecords.remove(record.id)
                        pendingProtection.remove(record.id)
                        pendingSeals--
                    }
                }
            }
        } catch (exception: Exception) {
            preserveRaw(raw, record.id)
            endActive(encrypted.name, preserveAsOrphan = true)
            throw exception
        }
    }

    @Synchronized
    fun protectLatestPerCamera(session: String) {
        val ids = records.values.toList().asReversed()
            .filter { it.sessionId == session && fileFor(it).isFile }
            .distinctBy { it.cameraId }.map { it.id }
        ids.forEach { setProtected(it, true) }
        pendingRecords.values.toList().asReversed()
            .filter { it.sessionId == session }.distinctBy { it.cameraId }
            .forEach { pendingProtection.add(it.id) }
    }

    @Synchronized
    fun verifyEvidence(id: String): Map<String, Any> {
        check(pendingSeals == 0) { "Wait for evidence sealing to finish" }
        val record = records[id] ?: error("Recording unavailable")
        if (record.evidenceSequence == 0L) {
            return mapOf("message" to "Legacy recording: no capture-time evidence signature")
        }
        evidence.verify(fileFor(record), record.evidenceMeta(), record.sealedClip())
        return mapOf("message" to "Verified SHA-256, AES-GCM and signed evidence chain",
            "sha256" to record.videoSha256, "fingerprint" to evidence.fingerprint())
    }

    @Synchronized
    fun prepareMedia(id: String, bundle: Boolean): File {
        check(pendingSeals == 0) { "Wait for evidence sealing to finish" }
        val record = records[id] ?: error("Recording unavailable")
        val source = fileFor(record)
        check(source.isFile) { "Recording file is missing" }
        if (bundle) check(record.evidenceSequence > 0) { "Legacy recording has no evidence signature" }
        val cache = File(context.cacheDir, "naza-exports").apply {
            check(isDirectory || mkdirs())
        }
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        cache.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        val required = max(record.bytes, record.plainBytes)
        check(StatFs(cache.absolutePath).availableBytes > required + 64L * HardenedContract.mib) {
            "Not enough space for the export copy"
        }
        val folder = File(cache, randomId()).apply { check(mkdir()) }
        val target = File(folder, "naza-" + record.id + if (bundle) ".zip" else ".mp4")
        try {
            if (bundle) {
                evidence.bundle(source, target, record.evidenceMeta(), record.sealedClip())
            } else if (record.evidenceSequence > 0L) {
                java.io.FileOutputStream(target).buffered().use { output ->
                    evidence.verify(source, record.evidenceMeta(), record.sealedClip(), output)
                }
            } else {
                source.copyTo(target)
            }
            return target
        } catch (exception: Exception) {
            folder.deleteRecursively()
            throw exception
        }
    }

    @Synchronized
    fun noteOrphan(file: File) {
        val safe = fileForName(file.name)
        if (safe.isFile) orphanBytes += safe.length()
    }

    private fun reclaimableOrphanFiles(): List<File> {
        val indexedNames = records.values.mapTo(HashSet()) { it.fileName }
        val activeNames = activeFiles.keys.toSet()
        return root.listFiles()
            ?.asSequence()
            ?.filter { file ->
                file.isFile &&
                    file.name !in activeNames &&
                    file.name !in indexedNames &&
                    (file.name.endsWith(".partial") ||
                        file.name.endsWith(".orphan") ||
                        file.name.endsWith(".mp4"))
            }
            ?.sortedBy(File::lastModified)
            ?.toList()
            ?: emptyList()
    }

    @Synchronized
    fun register(record: HardenedRecord) {
        check(record.id !in records) { "Recording already indexed" }
        val file = fileFor(record)
        check(file.isFile) { "Final recording file is missing" }
        index.save(record)
        records[record.id] = record
        val size = file.length()
        indexedBytes += size
        if (record.protected) protectedBytes += size
        validCount++
    }

    @Synchronized
    fun list(newestFirst: Boolean = true): List<HardenedRecord> {
        val values = records.values.toList()
        return if (newestFirst) values.asReversed() else values
    }

    @Synchronized
    fun latest(): HardenedRecord? = records.values.lastOrNull()

    @Synchronized
    fun maintain(anticipatedBytes: Long = 0L): Boolean {
        require(anticipatedBytes >= 0L)
        reconcile()
        val cutoff = Instant.now().minusSeconds(retentionHours * 3600L)
        var available = freeBytes()

        for (record in records.values.toList()) {
            if (record.protected) continue
            val expired = try {
                Instant.parse(record.ended).isBefore(cutoff)
            } catch (_: Exception) {
                false
            }
            val total = indexedBytes + activeBytes + orphanBytes + anticipatedBytes
            val overBudget = total > maximumBytes
            val belowReserve = available - anticipatedBytes < reserveBytes
            if (!expired && !overBudget && !(adaptiveRetention && belowReserve)) continue
            if (!fileFor(record).isFile) continue

            deleteInternal(record)
            available = freeBytes()
        }

        val cutoffMillis = cutoff.toEpochMilli()
        for (file in reclaimableOrphanFiles()) {
            val total = indexedBytes + activeBytes + orphanBytes + anticipatedBytes
            val expired = file.lastModified() in 1L until cutoffMillis
            val overBudget = total > maximumBytes
            val belowReserve = available - anticipatedBytes < reserveBytes
            if (!expired && !overBudget && !(adaptiveRetention && belowReserve)) continue

            val size = file.length()
            if (file.delete()) {
                orphanBytes = max(0L, orphanBytes - size)
                available = freeBytes()
            }
        }

        val total = indexedBytes + activeBytes + orphanBytes + anticipatedBytes
        return available - anticipatedBytes >= reserveBytes && total <= maximumBytes
    }

    @Synchronized
    fun status(): Map<String, Any> {
        reconcile()
        val free = freeBytes()
        val pressure = when {
            free < 256L * HardenedContract.mib -> "critical"
            free < reserveBytes -> "severe"
            free < reserveBytes + 512L * HardenedContract.mib -> "elevated"
            else -> "normal"
        }
        return mapOf(
            "recordingBytes" to (indexedBytes + activeBytes + orphanBytes),
            "protectedBytes" to protectedBytes,
            "freeBytes" to free,
            "segmentCount" to validCount,
            "pendingSeals" to pendingSeals,
            "missingSealed" to missingSealedCount,
            "pressure" to pressure,
        )
    }

    @Synchronized
    fun setProtected(id: String, value: Boolean) {
        val record = records[id] ?: error("Recording unavailable")
        if (record.protected == value) return
        val updated = record.copy(protected = value)
        index.save(updated)
        records[id] = updated
        val size = fileFor(record).takeIf { it.isFile }?.length() ?: 0L
        protectedBytes = if (value) protectedBytes + size else max(0L, protectedBytes - size)
    }

    @Synchronized
    fun setVerified(id: String) {
        val record = records[id] ?: error("Recording unavailable")
        if (record.verified) return
        val updated = record.copy(verified = true)
        index.save(updated)
        records[id] = updated
    }

    private fun deleteInternal(record: HardenedRecord) {
        val file = fileFor(record)
        check(file.isFile) { "Recording missing; retain its evidence index" }
        if (record.evidenceSequence > 0L) {
            evidence.authorizeDeletion(record.evidenceMeta(), record.sealedClip(), "retention-or-user")
        }
        val size = if (file.isFile) file.length() else 0L
        check(!file.exists() || file.delete()) { "Unable to delete recording" }
        index.delete(record.id)
        records.remove(record.id)
        indexedBytes = max(0L, indexedBytes - size)
        if (record.protected) protectedBytes = max(0L, protectedBytes - size)
        validCount = max(0, validCount - 1)
    }

    @Synchronized
    fun delete(id: String) {
        val record = records[id] ?: return
        check(!record.protected) { "Protected recording" }
        deleteInternal(record)
    }

    @Synchronized
    fun path(id: String): String {
        val record = records[id] ?: error("Recording unavailable")
        val file = fileFor(record)
        check(file.isFile) { "Recording file is missing" }
        return file.absolutePath
    }
}

// A HAL may report a nominal 30 fps as 33,333,334 ns per frame. Integer
// truncation to 29 would drop cameras that offer only a fixed 30 fps range.
private fun frameLimit(durationNs: Long): Int =
    (1_000_000_000.0 / durationNs + 0.1).toInt().coerceAtLeast(1)

private class HardenedCameraDiscovery(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun discover(): List<Map<String, Any?>> {
        val output = ArrayList<Map<String, Any?>>()
        for (cameraId in manager.cameraIdList) {
            try {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                val streamMap = characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
                ) ?: continue
                val aeRanges = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
                ) ?: emptyArray()
                val sizes = streamMap.getOutputSizes(MediaCodec::class.java) ?: emptyArray<Size>()
                val previewSizes = streamMap
                    .getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    ?.toSet()
                    ?: emptySet()
                val formats = LinkedHashMap<String, Map<String, Any>>()
                for (size in sizes
                    .asSequence()
                    .filter { it.width in 160..3840 && it.height in 120..2160 }
                    .sortedBy { it.width.toLong() * it.height.toLong() }
                    .take(96)
                ) {
                    val recordDuration = try {
                        streamMap.getOutputMinFrameDuration(MediaCodec::class.java, size)
                    } catch (_: Exception) {
                        0L
                    }
                    val previewDuration = if (size in previewSizes) {
                        try {
                            streamMap.getOutputMinFrameDuration(
                                android.graphics.SurfaceTexture::class.java,
                                size,
                            )
                        } catch (_: Exception) {
                            0L
                        }
                    } else {
                        0L
                    }
                    val aeMaxFps = aeRanges.maxOfOrNull { it.upper } ?: 30
                    val recordMaxFps = if (recordDuration > 0L) {
                        frameLimit(recordDuration)
                    } else {
                        aeMaxFps
                    }
                    val combinedDuration = max(recordDuration, previewDuration)
                    val combinedMaxFps = if (size in previewSizes && combinedDuration > 0L) {
                        frameLimit(combinedDuration)
                    } else if (size in previewSizes) {
                        aeMaxFps
                    } else {
                        0
                    }
                    val maxFps = min(recordMaxFps, aeMaxFps).coerceAtMost(60)
                    val candidates = listOf(5, 10, 15, 20, 24, 25, 30, 60)
                    for (fps in candidates) {
                        if (fps > maxFps) continue
                        if (aeRanges.isNotEmpty() && aeRanges.none { fps in it.lower..it.upper }) continue
                        val value = mapOf(
                            "width" to size.width,
                            "height" to size.height,
                            "fps" to fps,
                            "previewSupported" to (size in previewSizes && fps <= combinedMaxFps),
                        )
                        formats["${size.width}x${size.height}@$fps"] = value
                    }
                }
                val external = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
                output.add(
                    mapOf(
                        "id" to cameraId,
                        "name" to when (facing) {
                            CameraCharacteristics.LENS_FACING_BACK -> "Rear camera $cameraId"
                            CameraCharacteristics.LENS_FACING_FRONT -> "Front camera $cameraId"
                            CameraCharacteristics.LENS_FACING_EXTERNAL -> "External camera $cameraId"
                            else -> "Camera $cameraId"
                        },
                        "type" to if (external) "externalCamera" else "camera2",
                        "connected" to true,
                        "rearFacing" to (facing == CameraCharacteristics.LENS_FACING_BACK),
                        "frontFacing" to (facing == CameraCharacteristics.LENS_FACING_FRONT),
                        "recordingSupported" to formats.isNotEmpty(),
                        "previewSupported" to formats.values.any {
                            it["previewSupported"] == true
                        },
                        "formats" to formats.values.take(256).toList(),
                    ),
                )
            } catch (exception: Exception) {
                Log.w(HardenedContract.logTag, "Camera discovery failed for $cameraId", exception)
            }
        }
        return output
    }
}

private data class HardenedEncoderChoice(
    val name: String,
    val mime: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
)

private data class HardenedConfiguredEncoder(
    val codec: MediaCodec,
    val surface: Surface,
    val choice: HardenedEncoderChoice,
)

private object HardenedEncoders {
    fun configure(
        requestedCodec: String,
        width: Int,
        height: Int,
        fps: Int,
        hevcBitrate: Int,
        avcBitrate: Int,
        preferAvc: Boolean = false,
    ): HardenedConfiguredEncoder {
        val mimes = when (requestedCodec) {
            "hevc" -> listOf(HardenedContract.mimeHevc)
            "avc" -> listOf(HardenedContract.mimeAvc)
            else -> if (preferAvc) listOf(HardenedContract.mimeAvc, HardenedContract.mimeHevc)
                else listOf(HardenedContract.mimeHevc, HardenedContract.mimeAvc)
        }
        val failures = ArrayList<String>()
        for (mime in mimes) {
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isEncoder || info.supportedTypes.none { it.equals(mime, true) }) continue
                val hardware = if (Build.VERSION.SDK_INT >= 29) {
                    info.isHardwareAccelerated && !info.isSoftwareOnly
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") &&
                        !lower.startsWith("c2.android.") &&
                        !lower.contains("software")
                }
                if (!hardware) continue

                var codec: MediaCodec? = null
                var surface: Surface? = null
                try {
                    val capabilities = info.getCapabilitiesForType(mime)
                    if (!capabilities.colorFormats.contains(
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                        )
                    ) continue
                    val video = capabilities.videoCapabilities
                    if (!video.areSizeAndRateSupported(width, height, fps.toDouble())) continue
                    val requested = if (mime == HardenedContract.mimeHevc) hevcBitrate else avcBitrate
                    val bitrate = requested.coerceIn(
                        video.bitrateRange.lower,
                        video.bitrateRange.upper,
                    )
                    val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                        setInteger(
                            MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                        )
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                        if (capabilities.encoderCapabilities.isBitrateModeSupported(
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                            )
                        ) {
                            setInteger(
                                MediaFormat.KEY_BITRATE_MODE,
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                            )
                        }
                        if (Build.VERSION.SDK_INT >= 29) {
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        }
                    }
                    codec = MediaCodec.createByCodecName(info.name)
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = codec.createInputSurface()
                    codec.start()
                    return HardenedConfiguredEncoder(
                        codec,
                        surface,
                        HardenedEncoderChoice(info.name, mime, bitrate, width, height, fps),
                    )
                } catch (exception: Exception) {
                    failures.add("${info.name}: ${exception.javaClass.simpleName}")
                    try {
                        surface?.release()
                    } catch (_: Exception) {
                    }
                    try {
                        codec?.release()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        error(
            if (failures.isEmpty()) "No compatible hardware encoder" else
                "Hardware encoder configuration failed: ${failures.take(3).joinToString()}"
        )
    }
}

private class HardenedSegmentWriter(
    private val storage: HardenedStorage,
    private val segmentSeconds: Int,
    private val cameraId: String,
    private val cameraRole: String,
    private val sessionId: String,
    private val choice: HardenedEncoderChoice,
    private var orientation: Int,
    private val onFailure: (String) -> Unit,
    private val onFinalized: (HardenedRecord) -> Unit,
) {
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var temporary: File? = null
    private var currentId: String? = null
    private var started: String? = null
    private var firstPts = -1L
    private var lastPts = -1L
    private var samples = 0L
    private var segmentBytes = 0L
    private var rotationRequested = false
    private var nextOrientation = orientation
    private var protectCurrent = false
    private var protectNext = 0

    fun setFormat(value: MediaFormat) {
        if (format == null) format = value
    }

    fun updateOrientation(degrees: Int) {
        nextOrientation = degrees
    }

    fun requestSyncFrameIfDue(): Boolean {
        if (rotationRequested || firstPts < 0L || lastPts < 0L) return false
        if (nextOrientation == orientation && lastPts - firstPts < segmentSeconds * 1_000_000L) return false
        rotationRequested = true
        return true
    }

    fun protectCurrentAndNext() {
        protectCurrent = true
        protectNext = max(protectNext, 1)
    }

    private fun begin(pts: Long) {
        check(storage.maintain()) { "Storage reserve exhausted" }
        val id = randomId()
        val file = File(storage.root, "$id.partial")
        check(!file.exists()) { "Temporary recording already exists" }
        val mediaFormat = format ?: error("Encoder output format unavailable")
        val newMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            // A track has one fixed transform. Keep the old hint and signed
            // metadata together until the next segment's first keyframe.
            orientation = nextOrientation
            newMuxer.setOrientationHint(orientation)
            track = newMuxer.addTrack(mediaFormat)
            newMuxer.start()
        } catch (exception: Exception) {
            try {
                newMuxer.release()
            } finally {
                file.delete()
            }
            throw exception
        }
        storage.beginActive(file.name)
        muxer = newMuxer
        temporary = file
        currentId = id
        started = utcNow()
        firstPts = pts
        lastPts = pts
        samples = 0L
        segmentBytes = 0L
        rotationRequested = false
        if (!protectCurrent && protectNext > 0) {
            protectCurrent = true
            protectNext--
        }
    }

    fun write(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (muxer == null) {
            if (!keyframe) return
            begin(info.presentationTimeUs)
        } else if ((rotationRequested || nextOrientation != orientation) && keyframe) {
            finish()
            begin(info.presentationTimeUs)
        }
        val relativePts = info.presentationTimeUs - firstPts
        if (relativePts < 0L) return
        val adjusted = MediaCodec.BufferInfo().apply {
            set(
                info.offset,
                info.size,
                relativePts,
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
            )
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        muxer?.writeSampleData(track, buffer, adjusted)
        lastPts = info.presentationTimeUs
        samples++
        segmentBytes += info.size.toLong()
        temporary?.let { storage.updateActiveBytes(it.name, segmentBytes) }
    }

    fun finish() {
        val currentMuxer = muxer ?: return
        val partial = temporary
        val segmentId = currentId
        val segmentStarted = started
        val shouldProtect = protectCurrent
        val sampleCount = samples

        muxer = null
        temporary = null
        currentId = null
        started = null
        firstPts = -1L
        lastPts = -1L
        samples = 0L
        segmentBytes = 0L
        rotationRequested = false
        protectCurrent = false

        var stopped = false
        var stopFailure: Exception? = null
        try {
            if (sampleCount > 0) {
                currentMuxer.stop()
                stopped = true
            }
        } catch (exception: Exception) {
            stopFailure = exception
        } finally {
            currentMuxer.release()
        }
        if (stopFailure != null) {
            storage.endActive(partial?.name, preserveAsOrphan = true)
            throw stopFailure
        }
        if (!stopped || partial == null || segmentId == null || segmentStarted == null) {
            val deleted = try {
                partial?.delete() ?: true
            } catch (_: Exception) {
                false
            }
            storage.endActive(partial?.name, preserveAsOrphan = !deleted)
            return
        }

        val record = HardenedRecord(
            id = segmentId,
            fileName = partial.name,
            started = segmentStarted,
            ended = utcNow(),
            bytes = partial.length(),
            protected = shouldProtect,
            cameraId = cameraId,
            cameraRole = cameraRole,
            sessionId = sessionId,
            width = choice.width,
            height = choice.height,
            fps = choice.fps,
            codec = choice.mime,
            orientation = orientation,
        )
        storage.queueSeal(record, partial, onFinalized, onFailure)
    }
}

private data class HardenedCaptureConfig(
    val cameraId: String,
    val mode: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val autoReconnect: Boolean,
    val thermalProtection: Boolean,
    val adaptiveQuality: Boolean,
)

private data class CameraPreview(
    val entry: TextureRegistry.SurfaceTextureEntry,
    val surface: Surface,
)

private fun CameraOrientation.statusFields(display: Int): Map<String, Any> = mapOf(
    "orientation" to videoDegrees(display),
    "previewOrientation" to previewDegrees(display),
    "previewSwapDimensions" to (sensor % 180 != 0),
    "previewMirrored" to front,
)

private class HardenedEngine(private val context: Context) {
    private val workerThread = HandlerThread("NazaCamEngineV2").apply { start() }
    val handler = Handler(workerThread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val keyVault by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HardenedKeyVault(context).also { it.initialize() }
    }
    private val index by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HardenedIndex(context, keyVault)
    }
    private val storage by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HardenedStorage(context, index)
    }
    private val running = AtomicBoolean(false)

    private var eventSink: EventChannel.EventSink? = null
    private var textureRegistry: TextureRegistry? = null
    private val previews = mutableMapOf<String, CameraPreview>()
    private var camera: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encoderChoice: HardenedEncoderChoice? = null
    private var writer: HardenedSegmentWriter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var captureConfig: HardenedCaptureConfig? = null
    @Volatile private var generation = 0L
    private var openAttempt = 0L
    private var reconnectAttempts = 0
    private var reconnectRunnable: Runnable? = null
    private var startupTimeoutRunnable: Runnable? = null
    private var state = "idle"
    private var error: String? = null
    private var started: String? = null
    private var frames = 0L
    private var bytesWritten = 0L
    private var measuredFps = 0.0
    private var previousFrames = 0L
    private var previousFrameTime = 0L
    private var currentBitrate = 0
    private var bitrateReduced = false
    private var captureOrientation = CameraOrientation(0, false, -1)
    private var displayRotation = 0
    private var captureSessionId = ""
    private var mileageOptions: Map<*, *>? = null
    private var dual: DualCapture? = null

    private fun <T> onUiThreadBlocking(operation: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return operation()
        val latch = CountDownLatch(1)
        var value: T? = null
        var failure: Throwable? = null
        main.post {
            try {
                value = operation()
            } catch (throwable: Throwable) {
                failure = throwable
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "Timed out waiting for Android UI thread" }
        failure?.let { throw IllegalStateException("Android UI-thread operation failed", it) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun createPreview(id: String, width: Int, height: Int) {
        val registry = textureRegistry ?: error("Flutter texture registry unavailable")
        previews[id] = onUiThreadBlocking {
            val entry = registry.createSurfaceTexture()
            try {
                val texture = entry.surfaceTexture()
                texture.setDefaultBufferSize(width, height)
                CameraPreview(entry, Surface(texture))
            } catch (exception: Exception) {
                entry.release()
                throw exception
            }
        }
    }

    private fun releasePreviews() {
        for (output in previews.values) {
            try {
                output.surface.release()
                onUiThreadBlocking { output.entry.release() }
            } catch (exception: Exception) {
                Log.w(HardenedContract.logTag, "Flutter texture release failed", exception)
            }
        }
        previews.clear()
    }

    fun displayChanged(degrees: Int) {
        handler.post {
            if (!running.get() || displayRotation == degrees) return@post
            displayRotation = degrees
            writer?.updateOrientation(captureOrientation.videoDegrees(degrees))
            dual?.displayChanged(degrees)
            emit("recorder", status())
        }
    }

    fun setTextureRegistry(value: TextureRegistry?) {
        handler.post { textureRegistry = value }
    }

    fun setEventSink(value: EventChannel.EventSink?) {
        handler.post {
            eventSink = value
            if (value != null) emit("recorder", status())
        }
    }

    fun detachFlutter() {
        handler.post {
            eventSink = null
            textureRegistry = null
            if (running.get() && previews.isNotEmpty()) {
                fail("Flutter preview host detached")
            }
        }
    }

    private fun emit(type: String, data: Map<String, Any?>) {
        main.post {
            eventSink?.success(mapOf("type" to type, "data" to data))
        }
    }

    fun initialize(): Map<String, Any> {
        storage.status()
        return mapOf(
            "protocol" to HardenedContract.protocol,
            "networkInputs" to false,
            "audioSupported" to false,
            "gpsSupported" to true,
        )
    }

    fun cameras(): List<Map<String, Any?>> {
        val cameras = HardenedCameraDiscovery(context).discover()
        val groups = if (Build.VERSION.SDK_INT >= 30) cameraManager.concurrentCameraIds else emptySet()
        return cameras.map { camera ->
            val id = camera["id"].toString()
            val advertised = groups.filter { id in it }.flatten().filter { it != id }.distinct()
            // Only expose public, opposite-facing IDs for an explicit, unverified
            // trial. Never label such a pair as advertised or open it on discovery.
            val trial = if (Build.VERSION.SDK_INT >= 30) cameras.filter { peer ->
                peer["id"] != id && peer["id"].toString() !in advertised &&
                    ((camera["rearFacing"] == true && peer["frontFacing"] == true) ||
                        (camera["frontFacing"] == true && peer["rearFacing"] == true))
            }.map { it["id"].toString() } else emptyList()
            camera + mapOf("concurrentWith" to advertised, "trialWith" to trial)
        }
    }

    private fun role(id: String): String = when (
        cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
    ) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "rear"
        else -> "external"
    }

    private fun orientation(args: Map<*, *>): CameraOrientation {
        val manual = args.intValue("rotation", 0, 0, 270)
        val characteristics = cameraManager.getCameraCharacteristics(args.stringValue("cameraId"))
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val front = characteristics.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
        return CameraOrientation(
            sensor, front,
            if (args.boolValue("autoRotation", manual == 0)) -1 else manual / 90 * 90,
        )
    }

    private fun sealFailure(message: String) {
        handler.post {
            if (running.get()) {
                fail(message)
            } else {
                state = "failed"
                error = message
                emit("recorder", status())
                emit("storage", storage.status())
            }
        }
    }

    private fun segmentFinalized(record: HardenedRecord) {
        handler.post {
            emit("segment", record.map())
            emit("storage", storage.status())
            emit("recorder", status())
        }
    }

    fun status(): Map<String, Any?> = mapOf(
        "state" to state,
        "encoder" to (dual?.encoderLabel() ?: encoderChoice?.name),
        "error" to error,
        "codec" to when (encoderChoice?.mime) {
            HardenedContract.mimeHevc -> "hevc"
            HardenedContract.mimeAvc -> "avc"
            else -> "automatic"
        },
        "bitrate" to (dual?.bitrate() ?: currentBitrate),
        "frames" to (dual?.frames() ?: frames),
        "bytes" to (dual?.bytes() ?: bytesWritten),
        "fps" to (dual?.fps() ?: measuredFps),
        "dual" to (dual != null),
        "streams" to (dual?.status() ?: emptyList<Map<String, Any?>>()),
        "cameraId" to captureConfig?.cameraId,
        "width" to (captureConfig?.width ?: 0),
        "height" to (captureConfig?.height ?: 0),
        "pendingSeals" to storage.pending(),
        "texture" to captureConfig?.let { previews[it.cameraId]?.entry?.id() },
        "hardware" to (encoderChoice != null || dual != null),
        "preview" to previews.isNotEmpty(),
        "started" to started,
    ) + captureOrientation.statusFields(displayRotation)

    fun telemetry(): Map<String, Any?> {
        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        activity.getMemoryInfo(memory)
        val thermal = if (Build.VERSION.SDK_INT >= 29) {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            when (power.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "normal"
                PowerManager.THERMAL_STATUS_LIGHT,
                PowerManager.THERMAL_STATUS_MODERATE -> "warm"
                PowerManager.THERMAL_STATUS_SEVERE -> "hot"
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "critical"
                else -> "unknown"
            }
        } else {
            "unknown"
        }
        return mapOf(
            "freeBytes" to storage.freeBytes(),
            "totalBytes" to storage.totalBytes(),
            "availableRam" to memory.availMem,
            "totalRam" to memory.totalMem,
            "cpu" to null,
            "temperature" to null,
            "thermal" to thermal,
        )
    }

    fun storageStatus(): Map<String, Any> = storage.status()

    private fun configureStorage(args: Map<*, *>) {
        storage.maximumBytes = args.longValue(
            "storageBytes",
            16L * HardenedContract.gib,
            512L * HardenedContract.mib,
            2048L * HardenedContract.gib,
        )
        storage.reserveBytes = args.longValue(
            "reserveBytes",
            2L * HardenedContract.gib,
            256L * HardenedContract.mib,
            128L * HardenedContract.gib,
        )
        storage.retentionHours = args.longValue("retentionHours", 72L, 1L, 720L)
        storage.adaptiveRetention = args.boolValue("adaptiveRetention", true)
    }

    private fun validateCameraFormat(
        cameraId: String,
        width: Int,
        height: Int,
        fps: Int,
        record: Boolean,
        preview: Boolean,
    ) {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("Camera has no stream configuration map")
        if (record) {
            val recordSizes: Set<Size> =
                map.getOutputSizes(MediaCodec::class.java)?.toSet() ?: emptySet()
            check(Size(width, height) in recordSizes) {
                "Camera does not support ${width}x$height recording output"
            }
        }
        val selectedSize = Size(width, height)
        var limitingDuration = 0L
        if (record) {
            limitingDuration = max(
                limitingDuration,
                try {
                    map.getOutputMinFrameDuration(MediaCodec::class.java, selectedSize)
                } catch (_: Exception) {
                    0L
                },
            )
        }
        if (preview) {
            val previewSizes: Set<Size> =
                map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toSet()
                    ?: emptySet()
            check(selectedSize in previewSizes) {
                "Camera does not support ${width}x$height preview output"
            }
            limitingDuration = max(
                limitingDuration,
                try {
                    map.getOutputMinFrameDuration(
                        android.graphics.SurfaceTexture::class.java,
                        selectedSize,
                    )
                } catch (_: Exception) {
                    0L
                },
            )
        }
        if (limitingDuration > 0L) {
            val maximumFps = frameLimit(limitingDuration)
            check(fps <= maximumFps) {
                "Selected camera outputs support at most $maximumFps FPS at ${width}x$height"
            }
        }
        val ranges = characteristics.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        )
        if (!ranges.isNullOrEmpty()) {
            check(ranges.any { fps in it.lower..it.upper }) {
                "Camera does not expose an AE frame-rate range containing $fps FPS"
            }
        }
    }

    private fun acquireWakeLock() {
        val manager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "NazaCam:Recording",
        ).apply {
            setReferenceCounted(false)
            acquire(120_000L)
        }
    }

    private fun renewWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) lock.release()
            lock.acquire(120_000L)
        } catch (exception: Exception) {
            Log.w(HardenedContract.logTag, "Wake lock renewal failed", exception)
        }
    }

    private fun startPairedMileage() {
        val options = mileageOptions ?: return
        mileageOptions = null
        Mileage.begin(context, options.stringValue("platform", "Other"),
            options.stringValue("vehicle"), captureSessionId)
    }

    fun start(args: Map<*, *>) {
        check(!running.get()) { "Recorder already active" }
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "Camera permission missing"
        }
        check(!args.boolValue("audio")) {
            "Audio recording is not implemented in this build; disable Record audio"
        }

        val cameraId = args.stringValue("cameraId")
        check(cameraId.isNotBlank() && cameraManager.cameraIdList.contains(cameraId)) {
            "Selected camera is unavailable"
        }
        val mode = args.stringValue("mode", "recordOnly")
        check(mode in setOf("recordOnly", "recordAndPreview", "previewOnly")) {
            "Unsupported capture mode"
        }
        val format = args.mapValue("format")
        val width = format.intValue("width", 1280, 160, 3840)
        val height = format.intValue("height", 720, 120, 2160)
        val fps = format.intValue("fps", 25, 5, 60)
        val segmentSeconds = args.intValue("segmentSeconds", 60, 30, 300)
        val preview = mode != "recordOnly"
        val record = mode != "previewOnly"
        mileageOptions = args.takeIf { record && args.boolValue("gps") }

        configureStorage(args)
        check(storage.pending() == 0) { "Wait for previous footage to finish sealing" }
        if (record) storage.ensureEvidence()
        val second = args.mapValue("secondary")
        displayRotation = args.intValue("displayRotation", 0, 0, 270)
        captureOrientation = orientation(args)
        if (second.isNotEmpty()) {
            check(record) { "Dual capture requires recording mode" }
            check(Build.VERSION.SDK_INT >= 30) { "Concurrent recording requires Android 11 or newer" }
            startDual(args, second)
            return
        }
        validateCameraFormat(cameraId, width, height, fps, record, preview)

        var configured: HardenedConfiguredEncoder? = null
        if (record) {
            configured = HardenedEncoders.configure(
                requestedCodec = args.stringValue("codec", "automatic"),
                width = width,
                height = height,
                fps = fps,
                hevcBitrate = args.intValue("hevcBitrate", 1_800_000, 200_000, 30_000_000),
                avcBitrate = args.intValue("avcBitrate", 3_000_000, 200_000, 30_000_000),
            )
            val anticipated = configured.choice.bitrate.toLong() * segmentSeconds / 8L
            if (!storage.maintain(anticipated * 2L + HardenedContract.mib)) {
                try {
                    configured.surface.release()
                } catch (_: Exception) {
                }
                try {
                    configured.codec.stop()
                } catch (_: Exception) {
                }
                try {
                    configured.codec.release()
                } catch (_: Exception) {
                }
                error("Insufficient recording storage")
            }
        }

        generation++
        val localGeneration = generation
        state = "starting"
        error = null
        started = utcNow()
        frames = 0L
        bytesWritten = 0L
        measuredFps = 0.0
        previousFrames = 0L
        previousFrameTime = SystemClock.elapsedRealtime()
        currentBitrate = configured?.choice?.bitrate ?: 0
        bitrateReduced = false
        captureSessionId = randomId()
        captureConfig = HardenedCaptureConfig(
            cameraId,
            mode,
            width,
            height,
            fps,
            args.boolValue("reconnect", true),
            args.boolValue("thermalProtection", true),
            args.boolValue("adaptiveQuality", true),
        )
        running.set(true)

        try {
            if (configured != null) {
                encoder = configured.codec
                encoderSurface = configured.surface
                encoderChoice = configured.choice
                writer = HardenedSegmentWriter(
                    storage, segmentSeconds, cameraId, role(cameraId), captureSessionId,
                    configured.choice, captureOrientation.videoDegrees(displayRotation),
                    ::sealFailure, ::segmentFinalized,
                )
                acquireWakeLock()
            }

            if (preview) createPreview(cameraId, width, height)

            val localAttempt = openCamera(localGeneration)
            armStartupTimeout(localGeneration, localAttempt)
            handler.postDelayed(monitorRunnable, HardenedContract.monitorMs)
            emit("recorder", status())
        } catch (exception: Exception) {
            stopInternal(failed = true, failureMessage = exception.message)
            throw exception
        }
    }

    @android.annotation.TargetApi(30)
    private fun startDual(args: Map<*, *>, second: Map<*, *>) {
        val primaryId = args.stringValue("cameraId")
        val secondaryId = second.stringValue("cameraId")
        check(primaryId != secondaryId && secondaryId in cameraManager.cameraIdList) {
            "Select two different, available cameras"
        }
        val advertised = cameraManager.concurrentCameraIds.any { primaryId in it && secondaryId in it }
        val roles = setOf(role(primaryId), role(secondaryId))
        val trial = !advertised && args.boolValue("tryUnlistedPair") && roles == setOf("rear", "front")
        check(advertised || trial) {
            "Android no longer lists this pair. Rescan and select a second camera again."
        }
        val preview = args.stringValue("mode") == "recordAndPreview"
        val secondaryOrientation = orientation(second)
        fun spec(source: Map<*, *>, primary: Boolean, smaller: Boolean): DualSpec {
            val id = source.stringValue("cameraId")
            val format = if (smaller && source.mapValue("fallbackFormat").isNotEmpty()) {
                source.mapValue("fallbackFormat")
            } else source.mapValue("format")
            val width = format.intValue("width", 1280, 160, 3840)
            val height = format.intValue("height", 720, 120, 2160)
            val fps = format.intValue("fps", 20, 5, 30)
            check(max(width, height) <= 1280 && min(width, height) <= 720) {
                "Dual capture currently supports up to 720p per camera"
            }
            return DualSpec(
                id, role(id), width, height, fps,
                source.stringValue("codec", "automatic"),
                source.intValue("hevcBitrate", 1_800_000, 200_000, 8_000_000),
                source.intValue("avcBitrate", 3_000_000, 200_000, 12_000_000),
                if (primary) captureOrientation else secondaryOrientation,
                preview && (primary || format.boolValue("previewSupported")),
            )
        }
        fun pair(smaller: Boolean) = listOf(
            spec(args, primary = true, smaller = smaller),
            spec(second, primary = false, smaller = smaller),
        )
        val compact = pair(smaller = true)
        val plans = buildList {
            if (!trial) add(pair(smaller = false))
            add(compact)
            if (!trial && compact.last().preview) {
                add(listOf(compact.first(), compact.last().copy(preview = false)))
            }
        }.distinct()
        captureSessionId = randomId()
        generation++
        val currentGeneration = generation
        state = "starting"
        error = null
        started = utcNow()
        frames = 0L
        bytesWritten = 0L
        measuredFps = 0.0
        currentBitrate = 0
        running.set(true)
        try {
            acquireWakeLock()
            for ((index, specs) in plans.withIndex()) {
                for (item in specs) {
                    validateCameraFormat(item.id, item.width, item.height, item.fps, true, item.preview)
                    if (item.preview) createPreview(item.id, item.width, item.height)
                }
                val coordinator = DualCapture(
                    context, handler, storage, specs, previews, displayRotation, trial,
                    args.intValue("segmentSeconds", 60, 30, 300), captureSessionId,
                    ::segmentFinalized, ::sealFailure,
                    onReady = {
                        if (running.get() && generation == currentGeneration) {
                            state = "recording"
                            startPairedMileage()
                            emit("recorder", status())
                        }
                    },
                    onError = { message ->
                        handler.post {
                            if (running.get() && generation == currentGeneration) fail(message)
                        }
                    },
                )
                // Retry only before opening a camera or starting a recording.
                try {
                    coordinator.prepare(preferAvc = trial || index > 0)
                } catch (exception: DualSetupException) {
                    releasePreviews()
                    if (index == plans.lastIndex) throw exception
                    continue
                }
                dual = coordinator
                val primary = specs.first()
                captureConfig = HardenedCaptureConfig(
                    primaryId, args.stringValue("mode"), primary.width, primary.height,
                    primary.fps, false, args.boolValue("thermalProtection", true),
                    args.boolValue("adaptiveQuality", true),
                )
                coordinator.start()
                handler.postDelayed(monitorRunnable, HardenedContract.monitorMs)
                emit("recorder", status())
                return
            }
        } catch (exception: Exception) {
            stopInternal(failed = true, failureMessage = exception.message)
            throw exception
        }
    }

    private fun armStartupTimeout(localGeneration: Long, localAttempt: Long) {
        startupTimeoutRunnable?.let(handler::removeCallbacks)
        val timeout = Runnable {
            startupTimeoutRunnable = null
            if (!running.get() ||
                localGeneration != generation ||
                localAttempt != openAttempt
            ) return@Runnable
            if (state == "starting" || state == "reconnecting") {
                scheduleReconnect("Camera start timed out", localGeneration)
            }
        }
        startupTimeoutRunnable = timeout
        handler.postDelayed(timeout, 15_000L)
    }

    private fun cancelStartupTimeout() {
        startupTimeoutRunnable?.let(handler::removeCallbacks)
        startupTimeoutRunnable = null
    }

    private fun scheduleReconnect(message: String, localGeneration: Long) {
        val config = captureConfig
        if (!running.get() || localGeneration != generation || config == null) return
        cancelStartupTimeout()
        // Invalidate callbacks from the previous open request before closing it.
        openAttempt++
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        handler.removeCallbacks(drainRunnable)
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null

        if (!config.autoReconnect || reconnectAttempts >= 5) {
            fail(message)
            return
        }

        val delayMs = min(30_000L, 1_000L shl reconnectAttempts)
        reconnectAttempts++
        state = "reconnecting"
        error = message
        emit("recorder", status())

        reconnectRunnable?.let(handler::removeCallbacks)
        val task = Runnable {
            reconnectRunnable = null
            if (!running.get() || localGeneration != generation) return@Runnable
            try {
                val localAttempt = openCamera(localGeneration)
                armStartupTimeout(localGeneration, localAttempt)
            } catch (exception: Exception) {
                scheduleReconnect(
                    "Camera reconnect failed: ${exception.message ?: exception.javaClass.simpleName}",
                    localGeneration,
                )
            }
        }
        reconnectRunnable = task
        handler.postDelayed(task, delayMs)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(localGeneration: Long): Long {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Camera permission was revoked")
        }
        val config = captureConfig ?: error("Capture configuration unavailable")
        val localAttempt = ++openAttempt
        cameraManager.openCamera(
            config.cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!running.get() ||
                        localGeneration != generation ||
                        localAttempt != openAttempt
                    ) {
                        device.close()
                        return
                    }
                    camera = device
                    try {
                        createSession(device, localGeneration, localAttempt)
                    } catch (exception: Exception) {
                        fail("Camera session setup: " + exception.message)
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (localGeneration == generation && localAttempt == openAttempt) {
                        scheduleReconnect("Camera disconnected", localGeneration)
                    }
                }

                override fun onError(device: CameraDevice, errorCode: Int) {
                    device.close()
                    if (localGeneration == generation && localAttempt == openAttempt) {
                        scheduleReconnect("Camera error $errorCode", localGeneration)
                    }
                }
            },
            handler,
        )
        return localAttempt
    }

    private fun createSession(
        device: CameraDevice,
        localGeneration: Long,
        localAttempt: Long,
    ) {
        val config = captureConfig ?: error("Capture configuration unavailable")
        val surfaces = ArrayList<Surface>()
        encoderSurface?.let(surfaces::add)
        previews[config.cameraId]?.surface?.let(surfaces::add)
        check(surfaces.isNotEmpty()) { "No camera output surfaces" }

        val record = config.mode != "previewOnly"
        val request = device.createCaptureRequest(
            if (record) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,
        )
        surfaces.forEach(request::addTarget)
        val characteristics = cameraManager.getCameraCharacteristics(device.id)
        val ranges = characteristics.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        )
        val selectedRange = ranges
            ?.filter { it.lower <= config.fps && it.upper >= config.fps }
            ?.minByOrNull { (it.upper - it.lower) * 1000 + (it.upper - config.fps) }
        if (selectedRange != null) {
            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
        }
        val focusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (focusModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            request.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            )
        }

        device.createCaptureSession(
            surfaces,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!running.get() ||
                        localGeneration != generation ||
                        localAttempt != openAttempt
                    ) {
                        session.close()
                        return
                    }
                    captureSession = session
                    cancelStartupTimeout()
                    reconnectRunnable?.let(handler::removeCallbacks)
                    reconnectRunnable = null
                    reconnectAttempts = 0
                    error = null
                    try {
                        session.setRepeatingRequest(request.build(), null, handler)
                        state = if (record) "recording" else "previewing"
                        if (record) {
                            startPairedMileage()
                            handler.post(drainRunnable)
                        }
                        emit("recorder", status())
                    } catch (exception: Exception) {
                        fail("Unable to start camera capture: ${exception.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (localGeneration == generation && localAttempt == openAttempt) {
                        fail("Camera does not support the selected output combination")
                    }
                }
            },
            handler,
        )
    }

    private fun drainAvailable(maximumBuffers: Int, timeoutUs: Long): Boolean {
        val codec = encoder ?: return true
        val info = MediaCodec.BufferInfo()
        var processed = 0
        while (processed < maximumBuffers) {
            when (val output = codec.dequeueOutputBuffer(info, timeoutUs)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> writer?.setFormat(codec.outputFormat)
                else -> if (output >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        val buffer = codec.getOutputBuffer(output)
                        if (buffer != null && info.size > 0) {
                            writer?.write(buffer, info)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                frames++
                                bytesWritten += info.size
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(output, false)
                    }
                    if (eos) return true
                }
            }
            processed++
        }
        return false
    }

    private val drainRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            try {
                drainAvailable(64, 0L)
                if (writer?.requestSyncFrameIfDue() == true) {
                    try {
                        encoder?.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    } catch (exception: Exception) {
                        // The normal I-frame interval can still rotate the segment.
                        Log.w(HardenedContract.logTag, "Sync-frame request was rejected", exception)
                    }
                }
                if (running.get()) handler.postDelayed(this, 5L)
            } catch (exception: Exception) {
                fail("Encoder failure: ${exception.message}")
            }
        }
    }

    private fun thermalState(): String = telemetry()["thermal"]?.toString() ?: "unknown"

    private fun reduceBitrateIfNeeded(thermal: String, pressure: String?) {
        val config = captureConfig ?: return
        val codec = encoder ?: return
        if (!config.adaptiveQuality || bitrateReduced || currentBitrate <= 500_000) return
        if (thermal != "hot" && pressure !in setOf("severe", "critical")) return
        val target = max(500_000, (currentBitrate * 0.75).toInt())
        try {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target)
            })
            currentBitrate = target
            bitrateReduced = true
        } catch (exception: Exception) {
            Log.w(HardenedContract.logTag, "Adaptive bitrate change was rejected", exception)
            bitrateReduced = true
        }
    }

    private val monitorRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            try {
                renewWakeLock()
                val current = SystemClock.elapsedRealtime()
                val elapsed = current - previousFrameTime
                if (elapsed > 0L) {
                    measuredFps = (frames - previousFrames) * 1000.0 / elapsed
                }
                previousFrames = frames
                previousFrameTime = current

                if ((encoder != null || dual != null) && !storage.maintain()) {
                    fail("Storage reserve exhausted")
                    return
                }
                val config = captureConfig
                val thermal = thermalState()
                val storageSnapshot = storage.status()
                if (config?.thermalProtection == true && thermal == "critical") {
                    fail("Critical Android thermal condition")
                    return
                }
                reduceBitrateIfNeeded(thermal, storageSnapshot["pressure"]?.toString())
                if (config?.adaptiveQuality == true &&
                    (thermal == "hot" || storageSnapshot["pressure"] in setOf("severe", "critical"))
                ) dual?.reduceBitrates()
                emit("recorder", status())
                emit("storage", storageSnapshot)
                emit("telemetry", telemetry())
                if (running.get()) handler.postDelayed(this, HardenedContract.monitorMs)
            } catch (exception: Exception) {
                fail("Recorder monitor failure: ${exception.message}")
            }
        }
    }

    fun stop() {
        stopInternal(failed = false, failureMessage = null)
    }

    private fun stopInternal(failed: Boolean, failureMessage: String?) {
        val wasRunning = running.getAndSet(false)
        if (wasRunning) Mileage.endCamera(captureSessionId)
        mileageOptions = null
        if (!wasRunning && !failed && state in setOf("failed", "idle")) {
            return
        }
        generation++
        openAttempt++
        handler.removeCallbacks(drainRunnable)
        handler.removeCallbacks(monitorRunnable)
        reconnectRunnable?.let(handler::removeCallbacks)
        reconnectRunnable = null
        cancelStartupTimeout()
        reconnectAttempts = 0
        if (wasRunning) state = "stopping"

        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.abortCaptures()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null

        var finalizationError: String? = null
        dual?.let {
            try {
                it.stop()
            } catch (exception: Exception) {
                finalizationError = "Dual camera finalization: " + exception.message
            }
        }
        dual = null
        val activeEncoder = encoder
        if (activeEncoder != null) {
            var eosSeen = false
            try {
                activeEncoder.signalEndOfInputStream()
                val deadline = SystemClock.elapsedRealtime() + 2000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (drainAvailable(32, 10_000L)) {
                        eosSeen = true
                        break
                    }
                }
                if (!eosSeen && !failed) {
                    finalizationError = "Encoder did not finish before the shutdown deadline"
                }
            } catch (exception: Exception) {
                Log.w(HardenedContract.logTag, "Encoder EOS drain failed", exception)
                if (!failed) {
                    finalizationError = "Encoder shutdown failed"
                }
            }
            try {
                writer?.finish()
            } catch (exception: Exception) {
                Log.e(HardenedContract.logTag, "Final segment could not be finalized", exception)
                if (!failed) finalizationError = "Final segment requires recovery"
            }
            try {
                activeEncoder.stop()
            } catch (_: Exception) {
            }
            try {
                activeEncoder.release()
            } catch (_: Exception) {
            }
        }
        encoder = null
        writer = null
        try {
            encoderSurface?.release()
        } catch (_: Exception) {
        }
        encoderSurface = null
        releasePreviews()
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        captureConfig = null
        encoderChoice = null
        currentBitrate = 0
        started = null
        val completedWithFailure = failed || finalizationError != null
        state = if (completedWithFailure) "failed" else "idle"
        error = if (failed) {
            failureMessage ?: error ?: "Recorder failed"
        } else {
            finalizationError
        }
        emit("recorder", status())
        emit("storage", storage.status())
    }

    fun finishServiceWhenSealed() {
        val epoch = generation
        fun attempt() {
            if (generation != epoch || running.get()) return
            if (storage.pending() > 0) {
                handler.postDelayed({ attempt() }, 250L)
            } else {
                main.post {
                    if (generation == epoch && !running.get()) {
                        context.stopService(Intent(context, DriveRecordingService::class.java))
                    }
                }
            }
        }
        attempt()
    }

    private fun fail(message: String) {
        Log.e(HardenedContract.logTag, message)
        error = message
        stopInternal(failed = true, failureMessage = message)
        finishServiceWhenSealed()
    }

    fun protectIncident() {
        check(state == "recording") { "No active recording" }
        writer?.protectCurrentAndNext()
        dual?.protectIncident()
        storage.protectLatestPerCamera(captureSessionId)
    }

    fun recordings(): List<Map<String, Any>> = storage.list().map(HardenedRecord::map)

    fun protect(id: String, value: Boolean) = storage.setProtected(id, value)
    fun delete(id: String) = storage.delete(id)
    fun path(id: String): String {
        check(!running.get()) { "Stop capture before playback or export" }
        return storage.prepareMedia(id, false).absolutePath
    }

    fun verifyEvidence(id: String): Map<String, Any> {
        check(!running.get()) { "Stop capture before evidence verification" }
        return storage.verifyEvidence(id)
    }

    fun prepareMedia(id: String, bundle: Boolean): File {
        check(!running.get()) { "Stop capture before playback or export" }
        return storage.prepareMedia(id, bundle)
    }

    fun verified(id: String) {
        storage.setVerified(id)
    }

    fun maintenance(args: Map<*, *>) {
        configureStorage(args)
        check(storage.maintain()) { "Storage policy cannot be satisfied" }
    }
}


private class DualSetupException(message: String) : IllegalStateException(message)

private data class DualSpec(
    val id: String,
    val role: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,
    val hevcBitrate: Int,
    val avcBitrate: Int,
    val orientation: CameraOrientation,
    val preview: Boolean,
)

/**
 * One worker serializes Camera2 callbacks, per-camera codec drains and session
 * transitions. The evidence worker handles finalized files independently.
 * Both cameras open before either session is configured.
 */
@android.annotation.TargetApi(30)
private class DualCapture(
    context: Context,
    private val handler: Handler,
    private val storage: HardenedStorage,
    specs: List<DualSpec>,
    private val previews: Map<String, CameraPreview>,
    private var displayRotation: Int,
    private val trial: Boolean,
    private val segmentSeconds: Int,
    private val sessionId: String,
    private val onFinalized: (HardenedRecord) -> Unit,
    private val onSealFailure: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private inner class Pipe(val spec: DualSpec) {
        var configured: HardenedConfiguredEncoder? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var sessionConfig: SessionConfiguration? = null
        var writer: HardenedSegmentWriter? = null
        var frames = 0L
        var bytes = 0L
        var currentBitrate = 0
        var fps = 0.0
        var oldFrames = 0L
        var oldTime = 0L
        var lastFrameAt = 0L
        var eos = false

        fun releaseEncoder() {
            try { configured?.codec?.stop() } catch (_: Exception) {}
            try { configured?.codec?.release() } catch (_: Exception) {}
            try { configured?.surface?.release() } catch (_: Exception) {}
            configured = null
        }
    }

    private val pipes = specs.map { Pipe(it) }
    private var active = false
    private var failed = false
    private var sessionsStarted = false
    private var ready = false
    private var reduced = false

    fun frames(): Long = pipes.sumOf { it.frames }
    fun bytes(): Long = pipes.sumOf { it.bytes }
    fun bitrate(): Int = pipes.sumOf { it.currentBitrate }
    fun fps(): Double = pipes.sumOf { it.fps }
    fun encoderLabel(): String = pipes.mapNotNull { it.configured?.choice?.name }.joinToString(" + ")

    fun status(): List<Map<String, Any?>> = pipes.map {
        mapOf(
            "cameraId" to it.spec.id,
            "role" to it.spec.role,
            "frames" to it.frames,
            "bytes" to it.bytes,
            "fps" to it.fps,
            "bitrate" to it.currentBitrate,
            "codec" to it.configured?.choice?.mime,
            "width" to it.spec.width,
            "height" to it.spec.height,
            "texture" to previews[it.spec.id]?.entry?.id(),
            "preview" to it.spec.preview,
        ) + it.spec.orientation.statusFields(displayRotation)
    }

    fun displayChanged(degrees: Int) {
        displayRotation = degrees
        for (pipe in pipes) {
            pipe.writer?.updateOrientation(pipe.spec.orientation.videoDegrees(degrees))
        }
    }

    private fun fail(message: String) {
        if (!active || failed) return
        failed = true
        onError(if (trial && !ready) "Dual trial failed. $message" else message)
    }

    private val timeout = Runnable {
        if (active && !ready) fail("Both cameras did not deliver video before the startup deadline")
    }

    fun prepare(preferAvc: Boolean) {
        check(pipes.size == 2 && pipes[0].spec.id != pipes[1].spec.id)
        try {
            configureOutputs(preferAvc)
            // For unlisted pairs this query is always false by API contract.
            // Only an explicitly selected front/rear trial can reach openCamera
            // without it. The platform still grants or denies each public ID.
            if (!trial) {
                val configs = pipes.associate {
                    it.spec.id to checkNotNull(it.sessionConfig)
                }.toMutableMap()
                if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    error("Camera permission was revoked. Grant access and try again.")
                }
                val supported = try {
                    manager.isConcurrentSessionConfigurationSupported(configs)
                } catch (_: SecurityException) {
                    error("Android denied camera access while checking the pair. Check camera permission.")
                }
                if (!supported) {
                    throw DualSetupException("Android rejected both camera streams. Try Record only.")
                }
            }
            val anticipated = bitrate().toLong() * segmentSeconds / 8L
            check(storage.maintain(anticipated * 2L + 2L * HardenedContract.mib)) {
                "Insufficient storage for two encrypted recording streams"
            }
        } catch (exception: Exception) {
            pipes.forEach { it.releaseEncoder() }
            throw exception
        }
    }

    private fun configureOutputs(preferAvc: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // Allocate both encoders first; never open one camera and silently
        // downgrade the request if the second encoder cannot be allocated.
        for (pipe in pipes) {
            val spec = pipe.spec
            val configured = try {
                HardenedEncoders.configure(
                    spec.codec, spec.width, spec.height, spec.fps,
                    spec.hevcBitrate, spec.avcBitrate, preferAvc,
                )
            } catch (exception: Exception) {
                throw DualSetupException("Cannot start the ${spec.role} encoder. ${exception.message}")
            }
            pipe.configured = configured
            pipe.currentBitrate = configured.choice.bitrate
            pipe.oldTime = now
            pipe.lastFrameAt = now
            pipe.writer = HardenedSegmentWriter(
                storage, segmentSeconds, spec.id, spec.role, sessionId,
                configured.choice, spec.orientation.videoDegrees(displayRotation), onSealFailure, onFinalized,
            )
            val surfaces = arrayListOf(configured.surface)
            if (spec.preview) surfaces.add(previews.getValue(spec.id).surface)
            pipe.sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                surfaces.map { OutputConfiguration(it) },
                java.util.concurrent.Executor { command -> handler.post(command) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!active || failed) {
                            session.close()
                            return
                        }
                        pipe.session = session
                        if (!sessionsStarted && pipes.all { it.session != null }) {
                            try {
                                sessionsStarted = true
                                for (item in pipes) beginRepeating(item)
                                handler.post(drainTask)
                            } catch (exception: Exception) {
                                fail("Dual capture request: " + exception.message)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                        fail("Concurrent output configuration rejected for " + spec.role)
                    }
                },
            )
        }
    }

    fun start() {
        active = true
        handler.postDelayed(timeout, 20_000L)
        try {
            for (pipe in pipes) open(pipe)
        } catch (exception: CameraAccessException) {
            when (exception.reason) {
                CameraAccessException.MAX_CAMERAS_IN_USE ->
                    error("Android refused a second camera. Close other camera apps or use a single camera.")
                CameraAccessException.CAMERA_IN_USE -> error("Camera busy. Close other camera apps and retry.")
                else -> throw exception
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(pipe: Pipe) {
        check(app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "Camera permission revoked"
        }
        manager.openCamera(pipe.spec.id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!active || failed) {
                    device.close()
                    return
                }
                pipe.device = device
                if (pipes.all { it.device != null }) {
                    try {
                        // The all-open barrier is essential for concurrent Camera2.
                        for (item in pipes) {
                            checkNotNull(item.device).createCaptureSession(checkNotNull(item.sessionConfig))
                        }
                    } catch (exception: Exception) {
                        fail("Dual camera session: " + exception.message)
                    }
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                fail(if (trial && !ready) "Android disconnected the ${pipe.spec.role} camera when opening both."
                    else "Camera disconnected: " + pipe.spec.role)
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                fail(when (error) {
                    CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ->
                        "Android refused a second camera. Close other camera apps or use a single camera."
                    CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ->
                        "Camera busy. Close other camera apps and retry."
                    else -> "Camera " + pipe.spec.role + " failed: " + error
                })
            }
        }, handler)
    }

    private fun beginRepeating(pipe: Pipe) {
        val spec = pipe.spec
        val request = checkNotNull(pipe.device).createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        request.addTarget(checkNotNull(pipe.configured).surface)
        if (spec.preview) request.addTarget(previews.getValue(spec.id).surface)
        val characteristics = manager.getCameraCharacteristics(spec.id)
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val range = ranges?.filter { spec.fps in it.lower..it.upper }
            ?.minByOrNull { (it.upper - it.lower) * 1000 + it.upper - spec.fps }
        if (range != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        val focus = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (focus?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        checkNotNull(pipe.session).setRepeatingRequest(request.build(), null, handler)
    }

    private fun drain(pipe: Pipe, timeoutUs: Long, rotate: Boolean) {
        val codec = pipe.configured?.codec ?: return
        val info = MediaCodec.BufferInfo()
        for (i in 0 until 48) {
            when (val output = codec.dequeueOutputBuffer(info, if (i == 0) timeoutUs else 0L)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> break
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> pipe.writer?.setFormat(codec.outputFormat)
                else -> if (output >= 0) {
                    try {
                        val buffer = codec.getOutputBuffer(output)
                        if (buffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            checkNotNull(pipe.writer).write(buffer, info)
                            pipe.frames++
                            pipe.bytes += info.size.toLong()
                            pipe.lastFrameAt = SystemClock.elapsedRealtime()
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) pipe.eos = true
                    } finally {
                        codec.releaseOutputBuffer(output, false)
                    }
                    if (pipe.eos) break
                }
            }
        }
        if (rotate && pipe.writer?.requestSyncFrameIfDue() == true) {
            try {
                codec.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            } catch (exception: Exception) {
                Log.w(HardenedContract.logTag, "Dual sync-frame request rejected", exception)
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (now - pipe.oldTime >= 1000L) {
            pipe.fps = (pipe.frames - pipe.oldFrames) * 1000.0 / (now - pipe.oldTime)
            pipe.oldFrames = pipe.frames
            pipe.oldTime = now
        }
    }

    private val drainTask = object : Runnable {
        override fun run() {
            if (!active || failed) return
            try {
                for (pipe in pipes) drain(pipe, 0, true)
                if (!ready && pipes.all { it.frames > 0L }) {
                    ready = true
                    handler.removeCallbacks(timeout)
                    onReady()
                }
                if (ready && pipes.any { SystemClock.elapsedRealtime() - it.lastFrameAt > 15_000L }) {
                    fail("A concurrent camera stopped delivering frames")
                    return
                }
                handler.postDelayed(this, 5L)
            } catch (exception: Exception) {
                fail("Dual encoder drain: " + exception.message)
            }
        }
    }

    fun reduceBitrates() {
        if (reduced) return
        reduced = true
        for (pipe in pipes) {
            val target = max(300_000, (pipe.currentBitrate * 0.75).toInt())
            try {
                pipe.configured?.codec?.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target)
                })
                pipe.currentBitrate = target
            } catch (exception: Exception) {
                Log.w(HardenedContract.logTag, "Dual adaptive bitrate rejected", exception)
            }
        }
    }

    fun protectIncident() {
        for (pipe in pipes) pipe.writer?.protectCurrentAndNext()
    }

    fun stop() {
        active = false
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(drainTask)
        // Stop both cameras before draining either encoder.
        for (pipe in pipes) {
            try { pipe.session?.stopRepeating() } catch (_: Exception) {}
            try { pipe.session?.close() } catch (_: Exception) {}
            pipe.session = null
            try { pipe.device?.close() } catch (_: Exception) {}
            pipe.device = null
        }
        val failures = ArrayList<String>()
        for (pipe in pipes) {
            try {
                pipe.configured?.codec?.signalEndOfInputStream()
            } catch (exception: Exception) {
                failures.add(pipe.spec.role + " EOS: " + exception.message)
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 3000L
        while (SystemClock.elapsedRealtime() < deadline &&
            pipes.any { it.configured != null && !it.eos }
        ) {
            for (pipe in pipes) {
                if (pipe.configured == null || pipe.eos) continue
                try {
                    drain(pipe, 2000L, false)
                } catch (exception: Exception) {
                    pipe.eos = true
                    failures.add(pipe.spec.role + " drain: " + exception.message)
                }
            }
        }
        for (pipe in pipes) {
            if (pipe.configured != null && !pipe.eos) failures.add(pipe.spec.role + " EOS timeout")
            try { pipe.writer?.finish() } catch (exception: Exception) {
                failures.add(pipe.spec.role + " finalization: " + exception.message)
            }
            pipe.writer = null
            pipe.releaseEncoder()
        }
        if (failures.isNotEmpty()) error(failures.joinToString("; "))
    }
}

private object HardenedRuntime {
    @Volatile
    private var instance: HardenedEngine? = null

    @Synchronized
    fun engine(context: Context): HardenedEngine {
        val existing = instance
        if (existing != null) return existing
        return HardenedEngine(context.applicationContext).also { instance = it }
    }
}

class DriveRecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    HardenedContract.notificationChannel,
                    "Naza Cam recording",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Active local dashcam recording"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, DriveRecordingService::class.java).apply {
                action = HardenedContract.actionStop
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, HardenedContract.notificationChannel)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Naza Cam")
            .setContentText("Dashcam service active")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == HardenedContract.actionStop) {
            val engine = HardenedRuntime.engine(this)
            engine.handler.post {
                engine.stop()
                engine.finishServiceWhenSealed()
            }
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                HardenedContract.notificationId,
                notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            )
        } else {
            startForeground(HardenedContract.notificationId, notification())
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val engine = HardenedRuntime.engine(this)
        engine.handler.post { engine.stop() }
        super.onDestroy()
    }
}

class MainActivity : FlutterActivity() {
    private lateinit var engine: HardenedEngine
    private val main = Handler(Looper.getMainLooper())
    private var methodChannel: MethodChannel? = null
    private var eventChannel: EventChannel? = null
    private var pendingSave: Pair<File, MethodChannel.Result>? = null

    @Suppress("DEPRECATION")
    private fun displayDegrees() = windowManager.defaultDisplay.rotation * 90

    // A 180 degree landscape flip need not trigger onConfigurationChanged.
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            engine.displayChanged(displayDegrees())
        }
    }

    override fun onStart() {
        super.onStart()
        getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, main)
        engine.displayChanged(displayDegrees())
    }

    override fun onStop() {
        getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        engine = HardenedRuntime.engine(this)
        engine.setTextureRegistry(flutterEngine.renderer)
        eventChannel = EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            HardenedContract.events,
        ).also { channel ->
            channel.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    engine.setEventSink(events)
                }

                override fun onCancel(arguments: Any?) {
                    engine.setEventSink(null)
                }
            })
        }
        methodChannel = MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            HardenedContract.methods,
        ).also { channel ->
            channel.setMethodCallHandler(::handleMethod)
        }
    }

    private fun async(
        operationName: String,
        result: MethodChannel.Result,
        operation: () -> Any?,
        onFailure: (() -> Unit)? = null,
    ) {
        engine.handler.post {
            try {
                val value = operation()
                main.post { result.success(value) }
            } catch (exception: Exception) {
                Log.e(HardenedContract.logTag, "$operationName failed", exception)
                main.post {
                    onFailure?.invoke()
                    result.error(
                        "NAZA_CAM_ERROR",
                        "$operationName: ${exception.message ?: exception.javaClass.simpleName}",
                        null,
                    )
                }
            }
        }
    }

    private fun handleMethod(call: MethodCall, result: MethodChannel.Result) {
        val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any>()
        when (call.method) {
            "initialize" -> async("initialize", result, {
                check(args.intValue("protocol", 0, 0, 100) == HardenedContract.protocol) {
                    "Native protocol mismatch"
                }
                engine.initialize()
            })

            "mileageStatus" -> result.success(Mileage.status())
            "mileageStart" -> {
                Mileage.begin(this, args.stringValue("platform", "Other"), args.stringValue("vehicle"))
                result.success(Mileage.status())
            }
            "mileageAction", "trips" -> {
                Mileage.worker.post {
                    try {
                        val id = args.stringValue("id")
                        val response: Any = if (call.method == "trips") {
                            Mileage.store(this).trips()
                                .filter { it.getString("id") != Mileage.snapshot["id"] }
                                .map { it.fields() }
                        } else {
                            when (val action = args.stringValue("action")) {
                                "pause", "resume", "stop" -> Mileage.live?.command(action)
                                "edit", "delete" -> {
                                    check(id.isNotBlank() && id != Mileage.snapshot["id"]) { "Finish the trip first" }
                                    if (action == "edit") Mileage.store(this).edit(id, args)
                                    else Mileage.store(this).delete(id)
                                }
                                else -> error("Unknown mileage action")
                            }
                            Mileage.status()
                        }
                        main.post { result.success(response) }
                    } catch (e: Exception) {
                        main.post { result.error("MILEAGE", e.message, null) }
                    }
                }
            }
            "cameras" -> async("camera discovery", result, engine::cameras)
            "status" -> async("recorder status", result, engine::status)
            "telemetry" -> async("device telemetry", result, engine::telemetry)
            "storage" -> async("storage status", result, engine::storageStatus)

            "start" -> {
                val startArgs = args.entries.associate { it.key.toString() to it.value }.toMutableMap()
                startArgs["displayRotation"] = displayDegrees()
                val serviceIntent = Intent(this, DriveRecordingService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        startForegroundService(serviceIntent)
                    } else {
                        startService(serviceIntent)
                    }
                    if (args.boolValue("keepAwake")) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    async(
                        "start capture",
                        result,
                        {
                            engine.start(startArgs)
                            engine.status()
                        },
                        onFailure = {
                            engine.handler.post { engine.finishServiceWhenSealed() }
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        },
                    )
                } catch (exception: Exception) {
                    result.error(
                        "NAZA_CAM_ERROR",
                        "start foreground service: ${exception.message ?: exception.javaClass.simpleName}",
                        null,
                    )
                }
            }

            "stop" -> async("stop capture", result, {
                engine.stop()
                engine.finishServiceWhenSealed()
                main.post {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                engine.status()
            })

            "recordings" -> async("list recordings", result, engine::recordings)
            "protect" -> async("protect recording", result, {
                engine.protect(args.stringValue("id"), args.boolValue("value"))
                mapOf("ok" to true)
            })
            "delete" -> async("delete recording", result, {
                engine.delete(args.stringValue("id"))
                mapOf("ok" to true)
            })
            "protectIncident" -> async("protect incident", result, {
                engine.protectIncident()
                mapOf("ok" to true)
            })
            "maintenance" -> async("storage maintenance", result, {
                engine.maintenance(args)
                mapOf("ok" to true)
            })
            "mediaPath" -> async("resolve recording", result, {
                mapOf("path" to engine.path(args.stringValue("id")))
            })
            "verifyEvidence" -> async("verify evidence", result, {
                engine.verifyEvidence(args.stringValue("id"))
            })
            "mediaAction" -> handleMediaAction(args, result)
            "verified" -> async("mark verified", result, {
                engine.verified(args.stringValue("id"))
                mapOf("ok" to true)
            })
            else -> result.notImplemented()
        }
    }


    private fun handleMediaAction(args: Map<*, *>, result: MethodChannel.Result) {
        val action = args.stringValue("action")
        val report = action == "saveReport" || action == "shareReport"
        if (!report && action !in setOf("play", "share", "save", "shareEvidence", "saveEvidence")) {
            result.error("NAZA_CAM_ERROR", "Unknown media action", null)
            return
        }
        if (pendingSave != null) {
            result.error("NAZA_CAM_ERROR", "Another export is pending", null)
            return
        }
        val bundle = action.endsWith("Evidence")
        val type = when {
            report && args["format"] == "pdf" -> "application/pdf"
            report -> "text/csv"
            bundle -> "application/zip"
            else -> "video/mp4"
        }
        val prepare = Runnable {
            try {
                val file = if (report) MileageReports.prepare(this, args)
                    else engine.prepareMedia(args.stringValue("id"), bundle)
                main.post {
                    try {
                        when (action) {
                            "play" -> {
                                startActivity(Intent(this, NazaPlaybackActivity::class.java)
                                    .putExtra("path", file.absolutePath))
                                result.success(mapOf("ok" to true))
                            }
                            "share", "shareEvidence", "shareReport" -> {
                                val uri = FileProvider.getUriForFile(
                                    this, packageName + ".media", file,
                                )
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    setType(type)
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    clipData = android.content.ClipData.newRawUri(file.name, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(send, if (report) "Share Naza Cam report" else "Share Naza Cam recording"))
                                result.success(mapOf("ok" to true))
                            }
                            else -> {
                                pendingSave = Pair(file, result)
                                @Suppress("DEPRECATION")
                                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    setType(type)
                                    putExtra(Intent.EXTRA_TITLE, file.name)
                                }, 7402)
                            }
                        }
                    } catch (exception: Exception) {
                        pendingSave = null
                        file.parentFile?.deleteRecursively()
                        result.error("NAZA_CAM_ERROR", "Open/export: " + exception.message, null)
                    }
                }
            } catch (exception: Exception) {
                main.post { result.error("NAZA_CAM_ERROR", "Prepare media: " + exception.message, null) }
            }
        }
        if (report) MileageReports.io.execute(prepare) else engine.handler.post(prepare)
    }

    @Deprecated("Activity results used by the Android document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7402) return
        val pending = pendingSave ?: return
        pendingSave = null
        val uri = data?.data
        if (resultCode != android.app.Activity.RESULT_OK || uri == null) {
            pending.first.parentFile?.deleteRecursively()
            pending.second.success(mapOf("ok" to false))
            return
        }
        MileageReports.io.execute {
            try {
                val output = contentResolver.openOutputStream(uri, "w")
                    ?: error("Destination provider refused the export")
                output.use { stream -> pending.first.inputStream().use { it.copyTo(stream) } }
                main.post { pending.second.success(mapOf("ok" to true)) }
            } catch (exception: Exception) {
                main.post { pending.second.error("NAZA_CAM_ERROR", "Save failed: " + exception.message, null) }
            } finally {
                pending.first.parentFile?.deleteRecursively()
            }
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        methodChannel?.setMethodCallHandler(null)
        eventChannel?.setStreamHandler(null)
        engine.detachFlutter()
        super.cleanUpFlutterEngine(flutterEngine)
    }
}
