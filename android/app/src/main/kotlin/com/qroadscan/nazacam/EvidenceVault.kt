package com.qroadscan.nazacam

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.os.Handler
import android.os.StatFs
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

internal object SecureMediaContract {
    const val databaseName = "naza_cam_recordings.sqlite3"
    const val metadataKeyAlias = "naza_cam_native_metadata_key_v1"
    const val mediaMasterKeyAlias = "naza_cam_media_master_v2"
    const val signingKeyAlias = "naza_cam_evidence_sign_v2"
    const val maxMetadataBytes = 128 * 1024
    const val maxRecords = 200_000
    const val chunkSize = 1024 * 1024
    const val evidenceVersion = 2
    const val ledgerVersion = 1
    const val mib = 1024L * 1024L
    const val gib = 1024L * mib
    const val logTag = "NazaCamEvidence"
    val magic = byteArrayOf(0x4e, 0x5a, 0x45, 0x56, 0x00, 0x02, 0x0d, 0x0a)
}

internal fun secureUtcNow(): String = Instant.now().toString()
internal fun secureId(): String = UUID.randomUUID().toString().replace("-", "")

private fun validEvidenceId(value: String): Boolean =
    value.length in 1..96 && value.all { it.isLetterOrDigit() || it == '_' || it == '-' }

private fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

private fun sha256File(file: File): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    BufferedInputStream(FileInputStream(file), 256 * 1024).use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) digest.update(buffer, 0, count)
        }
    }
    return digest.digest()
}

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun canonicalValue(value: Any?): String = when (value) {
    null -> "null"
    is Boolean, is Number -> value.toString()
    else -> JSONObject.quote(value.toString())
}

private fun canonicalBytes(values: Map<String, Any?>): ByteArray {
    val body = buildString {
        append('{')
        values.toSortedMap().entries.forEachIndexed { index, entry ->
            if (index > 0) append(',')
            append(JSONObject.quote(entry.key))
            append(':')
            append(canonicalValue(entry.value))
        }
        append('}')
    }
    return body.toByteArray(StandardCharsets.UTF_8)
}

internal data class WrappedEvidenceKey(
    val nonce: ByteArray,
    val ciphertext: ByteArray,
)

internal class EvidenceKeyRing(private val context: Context) {
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val random = SecureRandom()

    init {
        metadataKey()
        mediaMasterKey()
        signingKeyPair()
    }

    private fun databaseContainsEncryptedRows(): Boolean {
        val file = context.getDatabasePath(SecureMediaContract.databaseName)
        if (!file.isFile || file.length() == 0L) return false
        var database: SQLiteDatabase? = null
        try {
            database = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            val hasRecords = database.query(
                "sqlite_master",
                arrayOf("name"),
                "type = ? AND name = ?",
                arrayOf("table", "records"),
                null,
                null,
                null,
                "1",
            ).use { it.moveToFirst() }
            if (!hasRecords) return false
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
            throw IllegalStateException("Unable to inspect encrypted recording index", exception)
        } finally {
            database?.close()
        }
    }

    @Synchronized
    private fun metadataKey(): SecretKey {
        val existing = keyStore.getKey(SecureMediaContract.metadataKeyAlias, null)
        if (existing is SecretKey) return existing
        check(!databaseContainsEncryptedRows()) {
            "Encrypted recording index exists but its Android Keystore key is unavailable"
        }
        return generateAesKey(SecureMediaContract.metadataKeyAlias)
    }

    @Synchronized
    private fun mediaMasterKey(): SecretKey {
        val existing = keyStore.getKey(SecureMediaContract.mediaMasterKeyAlias, null)
        if (existing is SecretKey) return existing
        return generateAesKey(SecureMediaContract.mediaMasterKeyAlias)
    }

    private fun generateAesKey(alias: String): SecretKey {
        fun generate(strongBox: Boolean): SecretKey {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore",
            )
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
            if (Build.VERSION.SDK_INT >= 28 && strongBox) {
                builder.setIsStrongBoxBacked(true)
            }
            generator.init(builder.build())
            return generator.generateKey()
        }
        return if (Build.VERSION.SDK_INT >= 28) {
            try {
                generate(true)
            } catch (_: StrongBoxUnavailableException) {
                generate(false)
            } catch (_: Exception) {
                generate(false)
            }
        } else {
            generate(false)
        }
    }

    @Synchronized
    private fun signingKeyPair(): KeyPair {
        val privateKey = keyStore.getKey(SecureMediaContract.signingKeyAlias, null)
        val certificate = keyStore.getCertificate(SecureMediaContract.signingKeyAlias)
        if (privateKey is PrivateKey && certificate != null) {
            return KeyPair(certificate.publicKey, privateKey)
        }

        fun generate(strongBox: Boolean): KeyPair {
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC,
                "AndroidKeyStore",
            )
            val builder = KeyGenParameterSpec.Builder(
                SecureMediaContract.signingKeyAlias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
            if (Build.VERSION.SDK_INT >= 28 && strongBox) {
                builder.setIsStrongBoxBacked(true)
            }
            generator.initialize(builder.build())
            return generator.generateKeyPair()
        }

        return if (Build.VERSION.SDK_INT >= 28) {
            try {
                generate(true)
            } catch (_: StrongBoxUnavailableException) {
                generate(false)
            } catch (_: Exception) {
                generate(false)
            }
        } else {
            generate(false)
        }
    }

    data class MetadataCiphertext(val nonce: ByteArray, val ciphertext: ByteArray)

    fun encryptMetadata(id: String, plaintext: ByteArray): MetadataCiphertext {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, metadataKey())
        cipher.updateAAD("naza-cam|recording|$id".toByteArray(StandardCharsets.UTF_8))
        return MetadataCiphertext(cipher.iv, cipher.doFinal(plaintext))
    }

    fun decryptMetadata(id: String, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        require(nonce.size == 12) { "Invalid metadata nonce" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            metadataKey(),
            GCMParameterSpec(128, nonce),
        )
        cipher.updateAAD("naza-cam|recording|$id".toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    fun wrapDataKey(segmentId: String, dataKey: ByteArray): WrappedEvidenceKey {
        require(dataKey.size == 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, mediaMasterKey())
        cipher.updateAAD("naza-cam|data-key|$segmentId".toByteArray(StandardCharsets.UTF_8))
        return WrappedEvidenceKey(cipher.iv, cipher.doFinal(dataKey))
    }

    fun unwrapDataKey(
        segmentId: String,
        nonce: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        require(nonce.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            mediaMasterKey(),
            GCMParameterSpec(128, nonce),
        )
        cipher.updateAAD("naza-cam|data-key|$segmentId".toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    fun sign(bytes: ByteArray): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(signingKeyPair().private, random)
        signature.update(bytes)
        return signature.sign()
    }

    fun verify(bytes: ByteArray, signatureBytes: ByteArray): Boolean {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initVerify(signingKeyPair().public)
        signature.update(bytes)
        return signature.verify(signatureBytes)
    }

    fun publicKeyDer(): ByteArray = signingKeyPair().public.encoded

    fun publicKeyFingerprint(): String = sha256(publicKeyDer()).hex()

    fun signingKeyHardwareBacked(): Boolean {
        return try {
            val privateKey = signingKeyPair().private
            val keyFactory = KeyFactory.getInstance(privateKey.algorithm, "AndroidKeyStore")
            val keyInfo = keyFactory.getKeySpec(privateKey, KeyInfo::class.java)
            keyInfo.isInsideSecureHardware
        } catch (_: Exception) {
            false
        }
    }
}

internal data class EvidenceRecord(
    val id: String,
    val fileName: String,
    val proofFileName: String = "",
    val started: String,
    val ended: String,
    val bytes: Long,
    val originalBytes: Long = bytes,
    val cameraId: String = "",
    val cameraRole: String = "camera",
    val sessionId: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val orientation: Int = 0,
    val sequence: Long = 0L,
    val previousHash: String = "",
    val plaintextHash: String = "",
    val ciphertextHash: String = "",
    val evidenceHash: String = "",
    val signature: String = "",
    val keyFingerprint: String = "",
    val sealed: Boolean = false,
    val protected: Boolean = false,
    val verified: Boolean = false,
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("fileName", fileName)
        .put("proofFileName", proofFileName)
        .put("started", started)
        .put("ended", ended)
        .put("bytes", bytes)
        .put("originalBytes", originalBytes)
        .put("cameraId", cameraId)
        .put("cameraRole", cameraRole)
        .put("sessionId", sessionId)
        .put("width", width)
        .put("height", height)
        .put("fps", fps)
        .put("orientation", orientation)
        .put("sequence", sequence)
        .put("previousHash", previousHash)
        .put("plaintextHash", plaintextHash)
        .put("ciphertextHash", ciphertextHash)
        .put("evidenceHash", evidenceHash)
        .put("signature", signature)
        .put("keyFingerprint", keyFingerprint)
        .put("sealed", sealed)
        .put("protected", protected)
        .put("verified", verified)

    fun map(): Map<String, Any> = mapOf(
        "id" to id,
        "fileName" to fileName,
        "proofFileName" to proofFileName,
        "started" to started,
        "ended" to ended,
        "bytes" to bytes,
        "originalBytes" to originalBytes,
        "cameraId" to cameraId,
        "cameraRole" to cameraRole,
        "sessionId" to sessionId,
        "width" to width,
        "height" to height,
        "fps" to fps,
        "orientation" to orientation,
        "sequence" to sequence,
        "previousHash" to previousHash,
        "plaintextHash" to plaintextHash,
        "ciphertextHash" to ciphertextHash,
        "evidenceHash" to evidenceHash,
        "signature" to signature,
        "keyFingerprint" to keyFingerprint,
        "sealed" to sealed,
        "protected" to protected,
        "verified" to verified,
        "integrity" to if (sealed && evidenceHash.isNotBlank()) "sealed" else "legacy",
    )

    companion object {
        fun fromJson(json: JSONObject): EvidenceRecord {
            val fileName = json.getString("fileName")
            return EvidenceRecord(
                id = json.getString("id"),
                fileName = fileName,
                proofFileName = json.optString("proofFileName"),
                started = json.getString("started"),
                ended = json.getString("ended"),
                bytes = json.getLong("bytes"),
                originalBytes = json.optLong("originalBytes", json.getLong("bytes")),
                cameraId = json.optString("cameraId"),
                cameraRole = json.optString("cameraRole", "camera"),
                sessionId = json.optString("sessionId"),
                width = json.optInt("width"),
                height = json.optInt("height"),
                fps = json.optInt("fps"),
                orientation = json.optInt("orientation"),
                sequence = json.optLong("sequence"),
                previousHash = json.optString("previousHash"),
                plaintextHash = json.optString("plaintextHash"),
                ciphertextHash = json.optString("ciphertextHash"),
                evidenceHash = json.optString("evidenceHash"),
                signature = json.optString("signature"),
                keyFingerprint = json.optString("keyFingerprint"),
                sealed = json.optBoolean("sealed", fileName.endsWith(".ncev")),
                protected = json.optBoolean("protected"),
                verified = json.optBoolean("verified"),
            )
        }
    }
}

internal class EvidenceIndex(
    context: Context,
    private val keys: EvidenceKeyRing,
) : SQLiteOpenHelper(context, SecureMediaContract.databaseName, null, 1) {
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
    fun save(record: EvidenceRecord) {
        require(validEvidenceId(record.id))
        val plaintext = record.json().toString().toByteArray(StandardCharsets.UTF_8)
        require(plaintext.size <= SecureMediaContract.maxMetadataBytes)
        try {
            val encrypted = keys.encryptMetadata(record.id, plaintext)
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

    private fun decode(id: String, nonce: ByteArray, payload: ByteArray): EvidenceRecord {
        require(nonce.size == 12)
        require(payload.size in 16..(SecureMediaContract.maxMetadataBytes + 16))
        val plaintext = keys.decryptMetadata(id, nonce, payload)
        try {
            val record = EvidenceRecord.fromJson(
                JSONObject(String(plaintext, StandardCharsets.UTF_8)),
            )
            check(record.id == id && validEvidenceId(record.id))
            Instant.parse(record.started)
            Instant.parse(record.ended)
            return record
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun list(newestFirst: Boolean = true): List<EvidenceRecord> {
        val database = readableDatabase
        val count = android.database.DatabaseUtils.queryNumEntries(database, "records")
        check(count <= SecureMediaContract.maxRecords)
        val output = ArrayList<EvidenceRecord>(count.toInt())
        database.query(
            "records",
            arrayOf("id", "nonce", "payload"),
            null,
            null,
            null,
            null,
            "sequence ${if (newestFirst) "DESC" else "ASC"}",
            SecureMediaContract.maxRecords.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                output.add(decode(cursor.getString(0), cursor.getBlob(1), cursor.getBlob(2)))
            }
        }
        return output
    }

    @Synchronized
    fun get(id: String): EvidenceRecord? {
        require(validEvidenceId(id))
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
    fun delete(id: String) {
        require(validEvidenceId(id))
        writableDatabase.delete("records", "id = ?", arrayOf(id))
    }
}

internal data class EvidenceLedgerEntry(
    val sequence: Long,
    val previousHash: String,
    val fields: Map<String, Any?>,
    val evidenceHash: String,
    val signature: String,
    val keyFingerprint: String,
) {
    fun json(publicKeyDer: ByteArray? = null, hardwareBacked: Boolean? = null): JSONObject {
        val json = JSONObject()
        fields.toSortedMap().forEach { (key, value) -> json.put(key, value) }
        json.put("sequence", sequence)
        json.put("previousHash", previousHash)
        json.put("evidenceHash", evidenceHash)
        json.put("signature", signature)
        json.put("keyFingerprint", keyFingerprint)
        if (publicKeyDer != null) {
            json.put("publicKeyDer", Base64.encodeToString(publicKeyDer, Base64.NO_WRAP))
        }
        if (hardwareBacked != null) json.put("hardwareBacked", hardwareBacked)
        return json
    }

    fun canonicalFields(): Map<String, Any?> = LinkedHashMap<String, Any?>().apply {
        putAll(fields)
        put("sequence", sequence)
        put("previousHash", previousHash)
        put("keyFingerprint", keyFingerprint)
    }
}

internal class EvidenceLedger(
    context: Context,
    private val keys: EvidenceKeyRing,
) {
    private val root = File(context.noBackupFilesDir, "evidence").apply {
        check(exists() || mkdirs())
    }
    val file = File(root, "ledger-v1.jsonl")
    private var headHash = ""
    private var nextSequence = 1L
    private val knownHashes = HashSet<String>()

    @Synchronized
    fun initialize() {
        if (!file.exists()) {
            file.createNewFile()
            return
        }
        var expectedPrevious = ""
        var expectedSequence = 1L
        file.forEachLine(StandardCharsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val json = JSONObject(line)
            val sequence = json.getLong("sequence")
            val previous = json.getString("previousHash")
            val hash = json.getString("evidenceHash")
            val signature = json.getString("signature")
            val fingerprint = json.getString("keyFingerprint")
            check(sequence == expectedSequence) { "Evidence ledger sequence gap" }
            check(previous == expectedPrevious) { "Evidence ledger chain mismatch" }
            check(fingerprint == keys.publicKeyFingerprint()) { "Evidence signing key mismatch" }
            val fields = LinkedHashMap<String, Any?>()
            val excluded = setOf(
                "sequence",
                "previousHash",
                "evidenceHash",
                "signature",
                "publicKeyDer",
                "hardwareBacked",
            )
            val iterator = json.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                if (key !in excluded) fields[key] = json.get(key)
            }
            val canonical = canonicalBytes(LinkedHashMap<String, Any?>().apply {
                putAll(fields)
                put("sequence", sequence)
                put("previousHash", previous)
            })
            check(sha256(canonical).hex() == hash) { "Evidence ledger hash mismatch" }
            check(
                keys.verify(canonical, Base64.decode(signature, Base64.DEFAULT)),
            ) { "Evidence ledger signature mismatch" }
            knownHashes.add(hash)
            expectedPrevious = hash
            expectedSequence++
        }
        headHash = expectedPrevious
        nextSequence = expectedSequence
    }

    @Synchronized
    fun append(inputFields: Map<String, Any?>): EvidenceLedgerEntry {
        val fingerprint = keys.publicKeyFingerprint()
        val fields = LinkedHashMap<String, Any?>().apply {
            putAll(inputFields)
            put("ledgerVersion", SecureMediaContract.ledgerVersion)
            put("keyFingerprint", fingerprint)
        }
        val canonicalMap = LinkedHashMap<String, Any?>().apply {
            putAll(fields)
            put("sequence", nextSequence)
            put("previousHash", headHash)
        }
        val canonical = canonicalBytes(canonicalMap)
        val hash = sha256(canonical).hex()
        val signature = Base64.encodeToString(keys.sign(canonical), Base64.NO_WRAP)
        val entry = EvidenceLedgerEntry(
            sequence = nextSequence,
            previousHash = headHash,
            fields = fields,
            evidenceHash = hash,
            signature = signature,
            keyFingerprint = fingerprint,
        )
        val line = entry.json().toString() + "\n"
        FileOutputStream(file, true).use { output ->
            output.write(line.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        headHash = hash
        nextSequence++
        knownHashes.add(hash)
        return entry
    }

    @Synchronized
    fun contains(hash: String): Boolean = hash in knownHashes

    @Synchronized
    fun status(): Map<String, Any> = mapOf(
        "entries" to (nextSequence - 1L),
        "headHash" to headHash,
        "keyFingerprint" to keys.publicKeyFingerprint(),
        "hardwareBacked" to keys.signingKeyHardwareBacked(),
    )
}

internal class SecureRecordingStorage(
    context: Context,
    private val index: EvidenceIndex,
    private val ledger: EvidenceLedger,
) {
    val root = File(context.filesDir, "recordings").apply {
        check(exists() || mkdirs())
    }.canonicalFile
    val exportRoot = File(context.cacheDir, "secure_exports").apply {
        check(exists() || mkdirs())
    }.canonicalFile

    var maximumBytes = 16L * SecureMediaContract.gib
    var reserveBytes = 2L * SecureMediaContract.gib
    var retentionHours = 72L
    var adaptiveRetention = true

    private val records = LinkedHashMap<String, EvidenceRecord>()
    private val pendingBytes = LinkedHashMap<String, Long>()
    private var indexedBytes = 0L
    private var protectedBytes = 0L

    init {
        index.list(newestFirst = false).forEach { records[it.id] = it }
        reconcile()
        cleanupExports()
    }

    private fun safeFile(fileName: String): File {
        require(fileName.isNotBlank() && !fileName.contains('/') && !fileName.contains('\\'))
        val file = File(root, fileName).canonicalFile
        require(file.path.startsWith(root.path + File.separator))
        return file
    }

    private fun proofFile(record: EvidenceRecord): File? =
        record.proofFileName.takeIf { it.isNotBlank() }?.let(::safeFile)

    @Synchronized
    private fun reconcile() {
        indexedBytes = 0L
        protectedBytes = 0L
        records.values.forEach { record ->
            val file = safeFile(record.fileName)
            if (file.isFile) {
                val size = file.length()
                indexedBytes += size
                if (record.protected) protectedBytes += size
            }
        }
        pendingBytes.clear()
        root.listFiles()?.forEach { file ->
            if (file.isFile &&
                (file.name.endsWith(".pending.mp4") ||
                    file.name.endsWith(".recovery.mp4") ||
                    file.name.endsWith(".ncev.tmp"))
            ) {
                pendingBytes[file.name] = file.length()
            }
        }
    }

    fun freeBytes(): Long = StatFs(root.absolutePath).availableBytes
    fun totalBytes(): Long = StatFs(root.absolutePath).totalBytes

    @Synchronized
    fun notePending(file: File) {
        val safe = safeFile(file.name)
        pendingBytes[safe.name] = if (safe.isFile) safe.length() else 0L
    }

    @Synchronized
    fun updatePending(file: File) {
        val safe = safeFile(file.name)
        if (safe.isFile) pendingBytes[safe.name] = safe.length()
    }

    @Synchronized
    fun clearPending(file: File) {
        pendingBytes.remove(file.name)
    }

    @Synchronized
    fun register(record: EvidenceRecord) {
        check(record.id !in records)
        val file = safeFile(record.fileName)
        check(file.isFile)
        index.save(record)
        records[record.id] = record
        indexedBytes += file.length()
        if (record.protected) protectedBytes += file.length()
    }

    @Synchronized
    fun replace(record: EvidenceRecord) {
        val previous = records[record.id]
        if (previous != null) {
            val old = safeFile(previous.fileName)
            val size = if (old.isFile) old.length() else previous.bytes
            indexedBytes = max(0L, indexedBytes - size)
            if (previous.protected) protectedBytes = max(0L, protectedBytes - size)
        }
        val file = safeFile(record.fileName)
        check(file.isFile)
        index.save(record)
        records[record.id] = record
        indexedBytes += file.length()
        if (record.protected) protectedBytes += file.length()
    }

    @Synchronized
    fun get(id: String): EvidenceRecord? = records[id]

    @Synchronized
    fun list(newestFirst: Boolean = true): List<EvidenceRecord> {
        val values = records.values.toList()
        return if (newestFirst) values.asReversed() else values
    }

    @Synchronized
    fun latestByRole(role: String): EvidenceRecord? =
        records.values.lastOrNull { it.cameraRole == role }

    @Synchronized
    fun legacyRecords(): List<EvidenceRecord> = records.values.filter { !it.sealed }

    @Synchronized
    fun setProtected(id: String, value: Boolean) {
        val record = records[id] ?: error("Recording unavailable")
        if (record.protected == value) return
        val changed = record.copy(protected = value)
        index.save(changed)
        records[id] = changed
        val size = safeFile(record.fileName).takeIf { it.isFile }?.length() ?: record.bytes
        protectedBytes = if (value) protectedBytes + size else max(0L, protectedBytes - size)
    }

    @Synchronized
    fun setVerified(id: String) {
        val record = records[id] ?: error("Recording unavailable")
        if (record.verified) return
        val changed = record.copy(verified = true)
        index.save(changed)
        records[id] = changed
    }

    @Synchronized
    fun encryptedFile(record: EvidenceRecord): File {
        val file = safeFile(record.fileName)
        check(file.isFile) { "Recording file is missing" }
        return file
    }

    @Synchronized
    fun proof(record: EvidenceRecord): File? = proofFile(record)?.takeIf { it.isFile }

    @Synchronized
    private fun deleteInternal(record: EvidenceRecord) {
        val file = safeFile(record.fileName)
        val proof = proofFile(record)
        val size = if (file.isFile) file.length() else record.bytes
        check(!file.exists() || file.delete()) { "Unable to delete recording" }
        if (proof != null && proof.exists() && !proof.delete()) {
            Log.w(SecureMediaContract.logTag, "Unable to delete proof ${proof.name}")
        }
        val entry = ledger.append(
            mapOf(
                "event" to "delete",
                "recordId" to record.id,
                "recordEvidenceHash" to record.evidenceHash,
                "cameraRole" to record.cameraRole,
                "deletedAt" to secureUtcNow(),
            ),
        )
        index.delete(record.id)
        records.remove(record.id)
        indexedBytes = max(0L, indexedBytes - size)
        if (record.protected) protectedBytes = max(0L, protectedBytes - size)
        Log.i(SecureMediaContract.logTag, "Signed deletion ${entry.evidenceHash}")
    }

    @Synchronized
    fun delete(id: String) {
        val record = records[id] ?: return
        check(!record.protected) { "Protected recording" }
        deleteInternal(record)
    }

    @Synchronized
    fun maintain(anticipatedBytes: Long = 0L): Boolean {
        require(anticipatedBytes >= 0L)
        val cutoff = Instant.now().minusSeconds(retentionHours * 3600L)
        var available = freeBytes()
        for (record in records.values.toList()) {
            if (record.protected) continue
            val expired = try {
                Instant.parse(record.ended).isBefore(cutoff)
            } catch (_: Exception) {
                false
            }
            val total = indexedBytes + pendingBytes.values.sum() + anticipatedBytes
            val overBudget = total > maximumBytes
            val belowReserve = available - anticipatedBytes < reserveBytes
            if (!expired && !overBudget && !(adaptiveRetention && belowReserve)) continue
            deleteInternal(record)
            available = freeBytes()
        }
        val total = indexedBytes + pendingBytes.values.sum() + anticipatedBytes
        return available - anticipatedBytes >= reserveBytes && total <= maximumBytes
    }

    @Synchronized
    fun status(): Map<String, Any> {
        val free = freeBytes()
        val pressure = when {
            free < 256L * SecureMediaContract.mib -> "critical"
            free < reserveBytes -> "severe"
            free < reserveBytes + 512L * SecureMediaContract.mib -> "elevated"
            else -> "normal"
        }
        return mapOf(
            "recordingBytes" to (indexedBytes + pendingBytes.values.sum()),
            "protectedBytes" to protectedBytes,
            "pendingEncryptionBytes" to pendingBytes.values.sum(),
            "freeBytes" to free,
            "segmentCount" to records.size,
            "pressure" to pressure,
        )
    }

    @Synchronized
    fun cleanupExports() {
        val cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(30)
        exportRoot.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) file.delete()
        }
    }
}

internal data class PlainEvidenceSegment(
    val id: String,
    val file: File,
    val started: String,
    val ended: String,
    val cameraId: String,
    val cameraRole: String,
    val sessionId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val orientation: Int,
    val protected: Boolean,
    val legacyRecord: EvidenceRecord? = null,
)

internal class EvidenceVault(
    private val context: Context,
    private val callbackHandler: Handler,
    private val onRecordSealed: (EvidenceRecord) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private val keys = EvidenceKeyRing(context)
    private val index = EvidenceIndex(context, keys)
    private val ledger = EvidenceLedger(context, keys)
    val storage: SecureRecordingStorage
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NazaCamEvidenceSealer").apply { isDaemon = true }
    }
    private val random = SecureRandom()

    init {
        ledger.initialize()
        storage = SecureRecordingStorage(context, index, ledger)
        executor.execute {
            try {
                migrateLegacyRecordings()
                recoverInterruptedPlaintext()
            } catch (exception: Exception) {
                Log.e(SecureMediaContract.logTag, "Evidence recovery failed", exception)
                callbackHandler.post {
                    onFailure("Evidence recovery failed: ${exception.message ?: exception.javaClass.simpleName}")
                }
            }
        }
    }

    fun capabilities(): Map<String, Any> = mapOf(
        "evidenceEncryption" to "AES-256-GCM chunked",
        "evidenceHash" to "SHA-256",
        "evidenceSignature" to "ECDSA P-256/SHA-256",
        "evidenceChain" to true,
        "evidenceKeyHardwareBacked" to keys.signingKeyHardwareBacked(),
        "evidenceKeyFingerprint" to keys.publicKeyFingerprint(),
        "ledger" to ledger.status(),
    )

    private fun chunkAad(id: String, chunkIndex: Int, plainLength: Int): ByteArray =
        "naza-cam|chunk|$id|$chunkIndex|$plainLength".toByteArray(StandardCharsets.UTF_8)

    fun sealAsync(segment: PlainEvidenceSegment) {
        storage.notePending(segment.file)
        executor.execute {
            try {
                val record = sealNow(segment)
                callbackHandler.post { onRecordSealed(record) }
            } catch (exception: Exception) {
                Log.e(SecureMediaContract.logTag, "Segment sealing failed", exception)
                callbackHandler.post {
                    onFailure("Secure segment sealing failed: ${exception.message ?: exception.javaClass.simpleName}")
                }
            }
        }
    }

    private fun sealNow(segment: PlainEvidenceSegment): EvidenceRecord {
        require(validEvidenceId(segment.id))
        val source = segment.file.canonicalFile
        require(source.parentFile == storage.root && source.isFile)
        val originalBytes = source.length()
        val dataKey = ByteArray(32).also(random::nextBytes)
        val wrapped = keys.wrapDataKey(segment.id, dataKey)
        val temporary = File(storage.root, "${segment.id}.ncev.tmp")
        val encryptedFile = File(storage.root, "${segment.id}.ncev")
        val proofFile = File(storage.root, "${segment.id}.proof.json")
        temporary.delete()
        encryptedFile.delete()
        proofFile.delete()

        val plainDigest = MessageDigest.getInstance("SHA-256")
        try {
            val fileOutput = FileOutputStream(temporary)
            val output = DataOutputStream(BufferedOutputStream(fileOutput, 256 * 1024))
            try {
                output.write(SecureMediaContract.magic)
                output.writeInt(SecureMediaContract.evidenceVersion)
                output.writeInt(SecureMediaContract.chunkSize)
                output.writeLong(originalBytes)
                val idBytes = segment.id.toByteArray(StandardCharsets.UTF_8)
                output.writeInt(idBytes.size)
                output.write(idBytes)
                output.write(wrapped.nonce)
                output.writeInt(wrapped.ciphertext.size)
                output.write(wrapped.ciphertext)
                val chunkCount = ((originalBytes + SecureMediaContract.chunkSize - 1L) /
                    SecureMediaContract.chunkSize).toInt()
                output.writeInt(chunkCount)

                BufferedInputStream(FileInputStream(source), 256 * 1024).use { input ->
                    val buffer = ByteArray(SecureMediaContract.chunkSize)
                    var chunkIndex = 0
                    while (true) {
                        var count = 0
                        while (count < buffer.size) {
                            val read = input.read(buffer, count, buffer.size - count)
                            if (read < 0) break
                            if (read == 0) continue
                            count += read
                        }
                        if (count == 0) break
                        plainDigest.update(buffer, 0, count)
                        val nonce = ByteArray(12).also(random::nextBytes)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(
                            Cipher.ENCRYPT_MODE,
                            SecretKeySpec(dataKey, "AES"),
                            GCMParameterSpec(128, nonce),
                        )
                        cipher.updateAAD(chunkAad(segment.id, chunkIndex, count))
                        val ciphertext = cipher.doFinal(buffer, 0, count)
                        output.writeInt(count)
                        output.write(nonce)
                        output.writeInt(ciphertext.size)
                        output.write(ciphertext)
                        chunkIndex++
                    }
                }
                output.flush()
                fileOutput.fd.sync()
            } finally {
                output.close()
            }
        } finally {
            dataKey.fill(0)
        }

        val plaintextHash = plainDigest.digest().hex()
        val ciphertextHash = sha256File(temporary).hex()
        check(temporary.renameTo(encryptedFile)) { "Unable to finalize encrypted evidence" }

        val fields = mapOf<String, Any?>(
            "event" to "seal",
            "evidenceFormat" to SecureMediaContract.evidenceVersion,
            "recordId" to segment.id,
            "encryptedFileName" to encryptedFile.name,
            "proofFileName" to proofFile.name,
            "started" to segment.started,
            "ended" to segment.ended,
            "cameraId" to segment.cameraId,
            "cameraRole" to segment.cameraRole,
            "sessionId" to segment.sessionId,
            "width" to segment.width,
            "height" to segment.height,
            "fps" to segment.fps,
            "orientation" to segment.orientation,
            "originalBytes" to originalBytes,
            "encryptedBytes" to encryptedFile.length(),
            "plaintextSha256" to plaintextHash,
            "ciphertextSha256" to ciphertextHash,
            "sealedAt" to secureUtcNow(),
        )

        val entry = try {
            ledger.append(fields)
        } catch (exception: Exception) {
            encryptedFile.delete()
            throw exception
        }

        val proofJson = entry.json(
            publicKeyDer = keys.publicKeyDer(),
            hardwareBacked = keys.signingKeyHardwareBacked(),
        )
        writeTextAtomic(proofFile, proofJson.toString(2))

        val record = EvidenceRecord(
            id = segment.id,
            fileName = encryptedFile.name,
            proofFileName = proofFile.name,
            started = segment.started,
            ended = segment.ended,
            bytes = encryptedFile.length(),
            originalBytes = originalBytes,
            cameraId = segment.cameraId,
            cameraRole = segment.cameraRole,
            sessionId = segment.sessionId,
            width = segment.width,
            height = segment.height,
            fps = segment.fps,
            orientation = segment.orientation,
            sequence = entry.sequence,
            previousHash = entry.previousHash,
            plaintextHash = plaintextHash,
            ciphertextHash = ciphertextHash,
            evidenceHash = entry.evidenceHash,
            signature = entry.signature,
            keyFingerprint = entry.keyFingerprint,
            sealed = true,
            protected = segment.protected || segment.legacyRecord?.protected == true,
            verified = segment.legacyRecord?.verified == true,
        )

        if (segment.legacyRecord == null) {
            storage.register(record)
        } else {
            storage.replace(record)
        }
        storage.clearPending(source)
        if (!source.delete()) {
            Log.w(SecureMediaContract.logTag, "Unable to erase plaintext ${source.name}")
        }
        return record
    }

    private fun writeTextAtomic(destination: File, text: String) {
        val temporary = File(destination.parentFile, destination.name + ".tmp")
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        check(temporary.renameTo(destination)) { "Unable to finalize proof manifest" }
    }

    private fun migrateLegacyRecordings() {
        for (legacy in storage.legacyRecords()) {
            val source = storage.encryptedFile(legacy)
            val segment = PlainEvidenceSegment(
                id = legacy.id,
                file = source,
                started = legacy.started,
                ended = legacy.ended,
                cameraId = legacy.cameraId,
                cameraRole = legacy.cameraRole,
                sessionId = legacy.sessionId.ifBlank { "legacy-${legacy.id}" },
                width = legacy.width,
                height = legacy.height,
                fps = legacy.fps,
                orientation = legacy.orientation,
                protected = legacy.protected,
                legacyRecord = legacy,
            )
            sealNow(segment)
        }
    }

    private fun recoverInterruptedPlaintext() {
        val indexedNames = storage.list().mapTo(HashSet()) { it.fileName }
        storage.root.listFiles()?.forEach { file ->
            if (!file.isFile || file.name in indexedNames) return@forEach
            if (!file.name.endsWith(".pending.mp4") && !file.name.endsWith(".recovery.mp4")) {
                return@forEach
            }
            val rawId = file.name.substringBefore('.')
            val id = if (validEvidenceId(rawId)) rawId else secureId()
            val timestamp = Instant.ofEpochMilli(file.lastModified().coerceAtLeast(1L)).toString()
            sealNow(
                PlainEvidenceSegment(
                    id = id,
                    file = file,
                    started = timestamp,
                    ended = timestamp,
                    cameraId = "",
                    cameraRole = "recovered",
                    sessionId = "recovery-$id",
                    width = 0,
                    height = 0,
                    fps = 0,
                    orientation = 0,
                    protected = true,
                ),
            )
        }
    }

    private fun proofEntry(record: EvidenceRecord): EvidenceLedgerEntry {
        val proof = storage.proof(record) ?: error("Evidence proof is missing")
        val json = JSONObject(proof.readText(StandardCharsets.UTF_8))
        val sequence = json.getLong("sequence")
        val previousHash = json.getString("previousHash")
        val evidenceHash = json.getString("evidenceHash")
        val signature = json.getString("signature")
        val fingerprint = json.getString("keyFingerprint")
        val excluded = setOf(
            "sequence",
            "previousHash",
            "evidenceHash",
            "signature",
            "publicKeyDer",
            "hardwareBacked",
        )
        val fields = LinkedHashMap<String, Any?>()
        val iterator = json.keys()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (key !in excluded) fields[key] = json.get(key)
        }
        val entry = EvidenceLedgerEntry(
            sequence,
            previousHash,
            fields,
            evidenceHash,
            signature,
            fingerprint,
        )
        val canonical = canonicalBytes(entry.canonicalFields())
        check(sha256(canonical).hex() == evidenceHash) { "Proof hash mismatch" }
        check(keys.verify(canonical, Base64.decode(signature, Base64.DEFAULT))) {
            "Proof signature mismatch"
        }
        check(fingerprint == keys.publicKeyFingerprint()) { "Proof key mismatch" }
        check(ledger.contains(evidenceHash)) { "Proof is not anchored in the local evidence ledger" }
        return entry
    }

    private fun decryptRecord(record: EvidenceRecord, destination: File): File {
        if (!record.sealed) {
            storage.encryptedFile(record).copyTo(destination, overwrite = true)
            return destination
        }
        proofEntry(record)
        val encrypted = storage.encryptedFile(record)
        check(sha256File(encrypted).hex() == record.ciphertextHash) {
            "Encrypted footage hash mismatch"
        }
        val input = DataInputStream(BufferedInputStream(FileInputStream(encrypted), 256 * 1024))
        val outputStream = FileOutputStream(destination)
        val output = BufferedOutputStream(outputStream, 256 * 1024)
        val plainDigest = MessageDigest.getInstance("SHA-256")
        var dataKey: ByteArray? = null
        try {
            val magic = ByteArray(SecureMediaContract.magic.size)
            input.readFully(magic)
            check(magic.contentEquals(SecureMediaContract.magic)) { "Invalid evidence file magic" }
            check(input.readInt() == SecureMediaContract.evidenceVersion) {
                "Unsupported evidence format"
            }
            val chunkSize = input.readInt()
            check(chunkSize in 64 * 1024..4 * 1024 * 1024)
            val expectedLength = input.readLong()
            val idLength = input.readInt()
            check(idLength in 1..128)
            val idBytes = ByteArray(idLength)
            input.readFully(idBytes)
            val fileId = String(idBytes, StandardCharsets.UTF_8)
            check(fileId == record.id) { "Evidence identity mismatch" }
            val wrappedNonce = ByteArray(12)
            input.readFully(wrappedNonce)
            val wrappedLength = input.readInt()
            check(wrappedLength in 16..256)
            val wrapped = ByteArray(wrappedLength)
            input.readFully(wrapped)
            dataKey = keys.unwrapDataKey(record.id, wrappedNonce, wrapped)
            check(dataKey.size == 32)
            val chunkCount = input.readInt()
            check(chunkCount >= 0)
            var total = 0L
            repeat(chunkCount) { chunkIndex ->
                val plainLength = input.readInt()
                check(plainLength in 1..chunkSize)
                val nonce = ByteArray(12)
                input.readFully(nonce)
                val ciphertextLength = input.readInt()
                check(ciphertextLength in 17..(plainLength + 32))
                val ciphertext = ByteArray(ciphertextLength)
                input.readFully(ciphertext)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(dataKey, "AES"),
                    GCMParameterSpec(128, nonce),
                )
                cipher.updateAAD(chunkAad(record.id, chunkIndex, plainLength))
                val plaintext = cipher.doFinal(ciphertext)
                check(plaintext.size == plainLength)
                output.write(plaintext)
                plainDigest.update(plaintext)
                total += plaintext.size
                plaintext.fill(0)
            }
            output.flush()
            outputStream.fd.sync()
            check(total == expectedLength && total == record.originalBytes) {
                "Decrypted footage length mismatch"
            }
        } finally {
            dataKey?.fill(0)
            try {
                input.close()
            } finally {
                output.close()
            }
        }
        check(plainDigest.digest().hex() == record.plaintextHash) {
            destination.delete()
            "Decrypted footage hash mismatch"
        }
        return destination
    }

    fun preparePlaintext(id: String): File {
        storage.cleanupExports()
        var record = storage.get(id) ?: error("Recording unavailable")
        if (!record.sealed) {
            val source = storage.encryptedFile(record)
            record = sealNow(
                PlainEvidenceSegment(
                    id = record.id,
                    file = source,
                    started = record.started,
                    ended = record.ended,
                    cameraId = record.cameraId,
                    cameraRole = record.cameraRole,
                    sessionId = record.sessionId.ifBlank { "legacy-${record.id}" },
                    width = record.width,
                    height = record.height,
                    fps = record.fps,
                    orientation = record.orientation,
                    protected = record.protected,
                    legacyRecord = record,
                ),
            )
        }
        val role = record.cameraRole.ifBlank { "camera" }.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val destination = File(storage.exportRoot, "naza_${role}_${record.id}.mp4")
        destination.delete()
        return decryptRecord(record, destination)
    }

    fun prepareEvidencePackage(id: String): File {
        val record = storage.get(id) ?: error("Recording unavailable")
        val video = preparePlaintext(id)
        val refreshed = storage.get(id) ?: record
        val proof = storage.proof(refreshed) ?: error("Evidence proof is missing")
        val destination = File(storage.exportRoot, "naza_evidence_${refreshed.id}.zip")
        destination.delete()
        val fileOutput = FileOutputStream(destination)
        ZipOutputStream(BufferedOutputStream(fileOutput, 256 * 1024)).use { zip ->
            fun addFile(name: String, file: File) {
                zip.putNextEntry(ZipEntry(name))
                FileInputStream(file).use { it.copyTo(zip, 256 * 1024) }
                zip.closeEntry()
            }
            addFile("video/${video.name}", video)
            addFile("proof/${proof.name}", proof)
            addFile("proof/evidence-ledger.jsonl", ledger.file)
            zip.putNextEntry(ZipEntry("proof/public-key.der"))
            zip.write(keys.publicKeyDer())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("README.txt"))
            zip.write(
                (
                    "Naza Cam tamper-evident evidence package\n" +
                        "Record: ${refreshed.id}\n" +
                        "Evidence hash: ${refreshed.evidenceHash}\n" +
                        "Key fingerprint: ${keys.publicKeyFingerprint()}\n" +
                        "The MP4 SHA-256 must match plaintextSha256 in the proof manifest.\n"
                    ).toByteArray(StandardCharsets.UTF_8),
            )
            zip.closeEntry()
        }
        FileOutputStream(destination, true).use { it.fd.sync() }
        return destination
    }

    fun verifyRecord(id: String): Map<String, Any> {
        val record = storage.get(id) ?: error("Recording unavailable")
        val plaintext = preparePlaintext(id)
        val refreshed = storage.get(id) ?: record
        storage.setVerified(refreshed.id)
        return mapOf(
            "valid" to true,
            "recordId" to refreshed.id,
            "evidenceHash" to refreshed.evidenceHash,
            "plaintextSha256" to sha256File(plaintext).hex(),
            "ciphertextSha256" to refreshed.ciphertextHash,
            "keyFingerprint" to refreshed.keyFingerprint,
            "hardwareBacked" to keys.signingKeyHardwareBacked(),
        )
    }

    fun awaitIdle(timeoutSeconds: Long = 30L) {
        executor.submit {}.get(timeoutSeconds, TimeUnit.SECONDS)
    }
}
