package com.qroadscan.nazacam

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.*
import android.hardware.camera2.*
import android.location.*
import android.media.*
import android.os.*
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Size
import android.view.Surface
import android.view.WindowManager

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
import java.util.concurrent.atomic.AtomicBoolean

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

import kotlin.math.max
import kotlin.math.min

// =============================================================================
// CONSTANTS
// =============================================================================

private object C {
    const val PROTOCOL = 1

    const val METHODS = "naza.cam/native"
    const val EVENTS = "naza.cam/events"

    const val CHANNEL = "naza_cam_recording"
    const val NOTIFICATION = 7401

    const val KEY_ALIAS =
        "naza_cam_native_metadata_key_v1"

    const val DATABASE =
        "naza_cam_recordings.sqlite3"

    const val MIB = 1024L * 1024L
    const val GIB = 1024L * MIB

    const val HEVC = "video/hevc"
    const val AVC = "video/avc"
}

// =============================================================================
// UTILITIES
// =============================================================================

private fun now(): String =
    Instant.now().toString()

private fun id(): String =
    UUID.randomUUID()
        .toString()
        .replace("-", "")

private fun Map<*, *>.string(
    key: String,
    fallback: String = ""
): String =
    this[key]?.toString() ?: fallback

private fun Map<*, *>.bool(
    key: String,
    fallback: Boolean = false
): Boolean =
    this[key] as? Boolean ?: fallback

private fun Map<*, *>.integer(
    key: String,
    fallback: Int,
    min: Int,
    max: Int
): Int =
    ((this[key] as? Number)?.toInt() ?: fallback)
        .coerceIn(min, max)

private fun Map<*, *>.longValue(
    key: String,
    fallback: Long,
    min: Long,
    max: Long
): Long =
    ((this[key] as? Number)?.toLong() ?: fallback)
        .coerceIn(min, max)

private fun Map<*, *>.map(
    key: String
): Map<*, *> =
    this[key] as? Map<*, *>
        ?: emptyMap<String, Any>()

// =============================================================================
// ANDROID KEYSTORE
// =============================================================================

private class KeyVault(
    private val context: Context
) {
    private val store =
        KeyStore.getInstance(
            "AndroidKeyStore"
        ).apply {
            load(null)
        }

    @Synchronized
    private fun key(): SecretKey {
        val existing =
            store.getKey(
                C.KEY_ALIAS,
                null
            )

        if (existing is SecretKey) {
            return existing
        }

        val databaseExists =
            context.getDatabasePath(
                C.DATABASE
            ).exists()

        check(!databaseExists) {
            "Encrypted index exists but key is unavailable"
        }

        val generator =
            KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )

        generator.init(
            KeyGenParameterSpec.Builder(
                C.KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(
                    KeyProperties.BLOCK_MODE_GCM
                )
                .setEncryptionPaddings(
                    KeyProperties
                        .ENCRYPTION_PADDING_NONE
                )
                .setRandomizedEncryptionRequired(true)
                .build()
        )

        return generator.generateKey()
    }

    data class Payload(
        val nonce: ByteArray,
        val encrypted: ByteArray
    )

    private fun aad(
        id: String
    ): ByteArray =
        "naza-cam|recording|$id"
            .toByteArray(
                StandardCharsets.UTF_8
            )

    fun encrypt(
        id: String,
        plaintext: ByteArray
    ): Payload {
        val cipher =
            Cipher.getInstance(
                "AES/GCM/NoPadding"
            )

        cipher.init(
            Cipher.ENCRYPT_MODE,
            key()
        )

        cipher.updateAAD(aad(id))

        return Payload(
            cipher.iv,
            cipher.doFinal(plaintext)
        )
    }

    fun decrypt(
        id: String,
        nonce: ByteArray,
        encrypted: ByteArray
    ): ByteArray {
        val cipher =
            Cipher.getInstance(
                "AES/GCM/NoPadding"
            )

        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(
                128,
                nonce
            )
        )

        cipher.updateAAD(aad(id))

        return cipher.doFinal(encrypted)
    }
}

// =============================================================================
// RECORD
// =============================================================================

private data class Record(
    val id: String,
    val fileName: String,
    val started: String,
    val ended: String,
    val bytes: Long,
    val protected: Boolean = false,
    val verified: Boolean = false
) {
    fun json(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("fileName", fileName)
            .put("started", started)
            .put("ended", ended)
            .put("bytes", bytes)
            .put("protected", protected)
            .put("verified", verified)

    fun map(): Map<String, Any> =
        mapOf(
            "id" to id,
            "fileName" to fileName,
            "started" to started,
            "ended" to ended,
            "bytes" to bytes,
            "protected" to protected,
            "verified" to verified
        )

    companion object {
        fun fromJson(
            json: JSONObject
        ): Record =
            Record(
                id =
                    json.getString("id"),
                fileName =
                    json.getString("fileName"),
                started =
                    json.getString("started"),
                ended =
                    json.getString("ended"),
                bytes =
                    json.getLong("bytes"),
                protected =
                    json.optBoolean("protected"),
                verified =
                    json.optBoolean("verified")
            )
    }
}

// =============================================================================
// ENCRYPTED SQLITE INDEX
// =============================================================================

private class Index(
    context: Context,
    private val vault: KeyVault
) : SQLiteOpenHelper(
    context,
    C.DATABASE,
    null,
    1
) {
    override fun onConfigure(
        db: SQLiteDatabase
    ) {
        super.onConfigure(db)

        // Use Android SQLite APIs instead of executing PRAGMA queries
        // through execSQL(). Android rejects query-returning statements
        // passed to execSQL() on some SQLite versions.
        db.setForeignKeyConstraintsEnabled(false)

        // WAL is enabled through SQLiteOpenHelper below, outside this
        // callback. Do not execute PRAGMA journal_mode here.
    }

    override fun onCreate(
        db: SQLiteDatabase
    ) {
        db.execSQL(
            """
            CREATE TABLE records(
              sequence INTEGER PRIMARY KEY AUTOINCREMENT,
              id TEXT NOT NULL UNIQUE,
              nonce BLOB NOT NULL,
              payload BLOB NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int
    ) {
        error(
            "Explicit database migration required"
        )
    }

    @Synchronized
    fun save(record: Record) {
        val plaintext =
            record.json()
                .toString()
                .toByteArray(
                    StandardCharsets.UTF_8
                )

        try {
            val encrypted =
                vault.encrypt(
                    record.id,
                    plaintext
                )

            val values =
                ContentValues().apply {
                    put("id", record.id)
                    put(
                        "nonce",
                        encrypted.nonce
                    )
                    put(
                        "payload",
                        encrypted.encrypted
                    )
                }

            val updated =
                writableDatabase.update(
                    "records",
                    values,
                    "id=?",
                    arrayOf(record.id)
                )

            if (updated == 0) {
                writableDatabase.insertOrThrow(
                    "records",
                    null,
                    values
                )
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun decode(
        id: String,
        nonce: ByteArray,
        payload: ByteArray
    ): Record {
        val plaintext =
            vault.decrypt(
                id,
                nonce,
                payload
            )

        try {
            val record =
                Record.fromJson(
                    JSONObject(
                        String(
                            plaintext,
                            StandardCharsets.UTF_8
                        )
                    )
                )

            check(record.id == id)

            return record
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun get(id: String): Record? {
        readableDatabase.rawQuery(
            """
            SELECT id,nonce,payload
            FROM records
            WHERE id=?
            LIMIT 1
            """.trimIndent(),
            arrayOf(id)
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                return null
            }

            return decode(
                cursor.getString(0),
                cursor.getBlob(1),
                cursor.getBlob(2)
            )
        }
    }

    @Synchronized
    fun list(): List<Record> {
        val result =
            ArrayList<Record>()

        readableDatabase.rawQuery(
            """
            SELECT id,nonce,payload
            FROM records
            ORDER BY sequence DESC
            LIMIT 1000
            """.trimIndent(),
            null
        ).use { cursor ->
            while (
                cursor.moveToNext()
            ) {
                result.add(
                    decode(
                        cursor.getString(0),
                        cursor.getBlob(1),
                        cursor.getBlob(2)
                    )
                )
            }
        }

        return result
    }

    @Synchronized
    fun delete(id: String) {
        writableDatabase.delete(
            "records",
            "id=?",
            arrayOf(id)
        )
    }
}

// =============================================================================
// STORAGE MANAGER
// =============================================================================

private class Storage(
    context: Context,
    private val index: Index
) {
    val root =
        File(
            context.filesDir,
            "recordings"
        ).apply {
            mkdirs()
        }

    var maximum =
        16L * C.GIB

    var reserve =
        2L * C.GIB

    var retentionHours =
        72L

    fun free(): Long =
        android.os.StatFs(
            root.absolutePath
        ).availableBytes

    fun total(): Long =
        android.os.StatFs(
            root.absolutePath
        ).totalBytes

    fun recordingBytes(): Long =
        index.list()
            .sumOf { record ->
                File(
                    root,
                    record.fileName
                )
                    .takeIf {
                        it.isFile
                    }
                    ?.length()
                    ?: 0L
            }

    fun protectedBytes(): Long =
        index.list()
            .filter {
                it.protected
            }
            .sumOf {
                File(
                    root,
                    it.fileName
                )
                    .takeIf {
                        file ->
                        file.isFile
                    }
                    ?.length()
                    ?: 0L
            }

    @Synchronized
    fun maintain(
        anticipated: Long = 0
    ): Boolean {
        val cutoff =
            Instant.now()
                .minusSeconds(
                    retentionHours * 3600L
                )

        val oldest =
            index.list()
                .sortedBy {
                    it.ended
                }

        for (record in oldest) {
            if (record.protected) {
                continue
            }

            val expired =
                try {
                    Instant.parse(
                        record.ended
                    ).isBefore(cutoff)
                } catch (_: Exception) {
                    false
                }

            val over =
                recordingBytes() +
                    anticipated >
                    maximum

            val low =
                free() - anticipated <
                    reserve

            if (
                expired ||
                over ||
                low
            ) {
                val file =
                    File(
                        root,
                        record.fileName
                    )

                if (
                    !file.exists() ||
                    file.delete()
                ) {
                    index.delete(
                        record.id
                    )
                }
            }
        }

        return (
            free() - anticipated >=
                reserve &&
                recordingBytes() +
                    anticipated <=
                maximum
            )
    }

    fun status(): Map<String, Any> {
        val free = free()

        val pressure =
            when {
                free < 256L * C.MIB ->
                    "critical"

                free < reserve ->
                    "severe"

                free <
                    reserve +
                    512L * C.MIB ->
                    "elevated"

                else -> "normal"
            }

        return mapOf(
            "recordingBytes" to
                recordingBytes(),

            "protectedBytes" to
                protectedBytes(),

            "freeBytes" to free,

            "segmentCount" to
                index.list().size,

            "pressure" to pressure
        )
    }
}

// =============================================================================
// CAMERA DISCOVERY
// =============================================================================

private class Cameras(
    context: Context
) {
    private val manager =
        context.getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager

    fun discover():
        List<Map<String, Any?>> {
        val output =
            ArrayList<Map<String, Any?>>()

        for (cameraId in
            manager.cameraIdList) {
            try {
                val c =
                    manager
                        .getCameraCharacteristics(
                            cameraId
                        )

                val facing =
                    c.get(
                        CameraCharacteristics
                            .LENS_FACING
                    )

                val map =
                    c.get(
                        CameraCharacteristics
                            .SCALER_STREAM_CONFIGURATION_MAP
                    )

                val sizes =
                    map?.getOutputSizes(
                        MediaCodec::class.java
                    ) ?: emptyArray<Size>()

                val formats =
                    ArrayList<Map<String, Int>>()

                for (
                    size in sizes
                        .filter {
                            it.width <= 3840 &&
                                it.height <= 2160
                        }
                        .take(64)
                ) {
                    for (
                        fps in listOf(
                            15,
                            20,
                            25,
                            30
                        )
                    ) {
                        formats.add(
                            mapOf(
                                "width" to
                                    size.width,
                                "height" to
                                    size.height,
                                "fps" to fps
                            )
                        )
                    }
                }

                val external =
                    facing ==
                        CameraCharacteristics
                            .LENS_FACING_EXTERNAL

                output.add(
                    mapOf(
                        "id" to cameraId,

                        "name" to when (
                            facing
                        ) {
                            CameraCharacteristics
                                .LENS_FACING_BACK ->
                                "Rear camera $cameraId"

                            CameraCharacteristics
                                .LENS_FACING_FRONT ->
                                "Front camera $cameraId"

                            CameraCharacteristics
                                .LENS_FACING_EXTERNAL ->
                                "External camera $cameraId"

                            else ->
                                "Camera $cameraId"
                        },

                        "type" to
                            if (external) {
                                "externalCamera"
                            } else {
                                "camera2"
                            },

                        "connected" to true,

                        "rearFacing" to (
                            facing ==
                                CameraCharacteristics
                                    .LENS_FACING_BACK
                            ),

                        "recordingSupported" to
                            formats.isNotEmpty(),

                        "previewSupported" to true,

                        "formats" to formats
                    )
                )
            } catch (_: Exception) {
            }
        }

        return output
    }
}

// =============================================================================
// ENCODER
// =============================================================================

private data class EncoderChoice(
    val name: String,
    val mime: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val fps: Int
)

private object Encoders {
    fun select(
        codec: String,
        width: Int,
        height: Int,
        fps: Int,
        hevcBitrate: Int,
        avcBitrate: Int
    ): EncoderChoice {
        val mimes =
            when (codec) {
                "hevc" ->
                    listOf(C.HEVC)

                "avc" ->
                    listOf(C.AVC)

                else ->
                    listOf(
                        C.HEVC,
                        C.AVC
                    )
            }

        val infos =
            MediaCodecList(
                MediaCodecList
                    .REGULAR_CODECS
            ).codecInfos

        for (mime in mimes) {
            for (info in infos) {
                if (!info.isEncoder) {
                    continue
                }

                if (
                    !info.supportedTypes.any {
                        it.equals(
                            mime,
                            true
                        )
                    }
                ) {
                    continue
                }

                val hardware =
                    if (
                        Build.VERSION.SDK_INT >=
                        29
                    ) {
                        info.isHardwareAccelerated &&
                            !info.isSoftwareOnly
                    } else {
                        val n =
                            info.name
                                .lowercase()

                        !n.startsWith(
                            "omx.google"
                        ) &&
                            !n.startsWith(
                                "c2.android"
                            )
                    }

                if (!hardware) {
                    continue
                }

                try {
                    val caps =
                        info.getCapabilitiesForType(
                            mime
                        )

                    if (
                        !caps.colorFormats
                            .contains(
                                MediaCodecInfo
                                    .CodecCapabilities
                                    .COLOR_FormatSurface
                            )
                    ) {
                        continue
                    }

                    val video =
                        caps.videoCapabilities

                    if (
                        !video
                            .areSizeAndRateSupported(
                                width,
                                height,
                                fps.toDouble()
                            )
                    ) {
                        continue
                    }

                    val target =
                        if (
                            mime == C.HEVC
                        ) {
                            hevcBitrate
                        } else {
                            avcBitrate
                        }

                    return EncoderChoice(
                        name =
                            info.name,

                        mime =
                            mime,

                        bitrate =
                            target.coerceIn(
                                video.bitrateRange
                                    .lower,
                                video.bitrateRange
                                    .upper
                            ),

                        width =
                            width,

                        height =
                            height,

                        fps =
                            fps
                    )
                } catch (_: Exception) {
                }
            }
        }

        error(
            "No compatible hardware encoder"
        )
    }

    fun create(
        choice: EncoderChoice
    ): MediaCodec {
        val format =
            MediaFormat
                .createVideoFormat(
                    choice.mime,
                    choice.width,
                    choice.height
                )

        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo
                .CodecCapabilities
                .COLOR_FormatSurface
        )

        format.setInteger(
            MediaFormat.KEY_BIT_RATE,
            choice.bitrate
        )

        format.setInteger(
            MediaFormat.KEY_FRAME_RATE,
            choice.fps
        )

        format.setInteger(
            MediaFormat.KEY_I_FRAME_INTERVAL,
            2
        )

        val codec =
            MediaCodec
                .createByCodecName(
                    choice.name
                )

        codec.configure(
            format,
            null,
            null,
            MediaCodec
                .CONFIGURE_FLAG_ENCODE
        )

        return codec
    }
}

// =============================================================================
// SEGMENT WRITER
// =============================================================================

private class SegmentWriter(
    private val storage: Storage,
    private val index: Index,
    private val segmentSeconds: Int
) {
    private var format:
        MediaFormat? = null

    private var muxer:
        MediaMuxer? = null

    private var track =
        -1

    private var temp:
        File? = null

    private var currentId:
        String? = null

    private var started:
        String? = null

    private var firstPts =
        -1L

    private var lastPts =
        -1L

    private var protect =
        false

    fun setFormat(
        value: MediaFormat
    ) {
        if (format == null) {
            format = value
        }
    }

    fun shouldRotate(): Boolean =
        firstPts >= 0 &&
            lastPts >= 0 &&
            lastPts - firstPts >=
            segmentSeconds *
                1_000_000L

    private fun begin(
        pts: Long
    ) {
        check(
            storage.maintain()
        ) {
            "Storage reserve exhausted"
        }

        val id = id()

        val file =
            File(
                storage.root,
                "$id.partial"
            )

        val writer =
            MediaMuxer(
                file.absolutePath,
                MediaMuxer
                    .OutputFormat
                    .MUXER_OUTPUT_MPEG_4
            )

        track =
            writer.addTrack(
                format
                    ?: error(
                        "Encoder format unavailable"
                    )
            )

        writer.start()

        muxer =
            writer

        temp =
            file

        currentId =
            id

        started =
            now()

        firstPts =
            pts

        lastPts =
            pts
    }

    fun protectCurrent() {
        protect = true
    }

    fun write(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        if (info.size <= 0) {
            return
        }

        val keyframe =
            info.flags and
                MediaCodec
                    .BUFFER_FLAG_KEY_FRAME !=
                0

        if (muxer == null) {
            if (!keyframe) {
                return
            }

            begin(
                info.presentationTimeUs
            )
        } else if (
            shouldRotate() &&
            keyframe
        ) {
            finish()
            begin(
                info.presentationTimeUs
            )
        }

        val adjusted =
            MediaCodec.BufferInfo()

        adjusted.set(
            info.offset,
            info.size,
            info.presentationTimeUs -
                firstPts,
            info.flags
        )

        buffer.position(
            info.offset
        )

        buffer.limit(
            info.offset +
                info.size
        )

        muxer?.writeSampleData(
            track,
            buffer,
            adjusted
        )

        lastPts =
            info.presentationTimeUs
    }

    fun finish() {
        val writer =
            muxer ?: return

        val partial =
            temp

        val segmentId =
            currentId

        val start =
            started

        muxer =
            null

        try {
            writer.stop()
        } finally {
            writer.release()
        }

        if (
            partial != null &&
            segmentId != null &&
            start != null
        ) {
            val destination =
                File(
                    storage.root,
                    "$segmentId.mp4"
                )

            check(
                partial.renameTo(
                    destination
                )
            )

            index.save(
                Record(
                    id =
                        segmentId,

                    fileName =
                        destination.name,

                    started =
                        start,

                    ended =
                        now(),

                    bytes =
                        destination.length(),

                    protected =
                        protect
                )
            )
        }

        temp =
            null

        currentId =
            null

        started =
            null

        firstPts =
            -1

        lastPts =
            -1

        protect =
            false
    }
}

// =============================================================================
// ENGINE
// =============================================================================

private class Engine(
    private val context: Context
) {
    private val thread =
        HandlerThread(
            "NazaCamEngine"
        ).apply {
            start()
        }

    val handler =
        Handler(thread.looper)

    private val main =
        Handler(
            Looper.getMainLooper()
        )

    /**
     * Flutter TextureRegistry methods are @UiThread.
     *
     * Camera2 / MediaCodec stay on NazaCamEngine, but creation and release
     * of Flutter texture entries must occur on Android's main thread.
     */
    private fun <T> onUiThreadBlocking(
        operation: () -> T
    ): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return operation()
        }

        val latch = java.util.concurrent.CountDownLatch(1)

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

        check(
            latch.await(
                10,
                java.util.concurrent.TimeUnit.SECONDS
            )
        ) {
            "Timed out waiting for Android UI thread"
        }

        failure?.let {
            throw IllegalStateException(
                "Android UI-thread operation failed",
                it
            )
        }

        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private val cameraManager =
        context.getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager

    private val vault =
        KeyVault(context)

    private val index =
        Index(
            context,
            vault
        )

    private val storage =
        Storage(
            context,
            index
        )

    private val running =
        AtomicBoolean(false)

    private var sink:
        EventChannel.EventSink? = null

    private var textures:
        TextureRegistry? = null

    private var texture:
        TextureRegistry
            .SurfaceTextureEntry? = null

    private var previewSurface:
        Surface? = null

    private var camera:
        CameraDevice? = null

    private var session:
        CameraCaptureSession? = null

    private var encoder:
        MediaCodec? = null

    private var encoderSurface:
        Surface? = null

    private var writer:
        SegmentWriter? = null

    private var encoderChoice:
        EncoderChoice? = null

    private var state =
        "idle"

    private var error:
        String? = null

    private var started:
        String? = null

    private var frames =
        0L

    private var bytes =
        0L

    private var fps =
        0.0

    private var preview =
        false

    private var previousFrames =
        0L

    private var previousTime =
        0L

    fun setTextureRegistry(
        value: TextureRegistry?
    ) {
        handler.post {
            textures = value
        }
    }

    fun setSink(
        value: EventChannel.EventSink?
    ) {
        handler.post {
            sink = value

            if (value != null) {
                emit(
                    "recorder",
                    status()
                )
            }
        }
    }

    private fun emit(
        type: String,
        data: Map<String, Any?>
    ) {
        main.post {
            sink?.success(
                mapOf(
                    "type" to type,
                    "data" to data
                )
            )
        }
    }

    fun cameras():
        List<Map<String, Any?>> =
        Cameras(context)
            .discover()

    fun status():
        Map<String, Any?> =
        mapOf(
            "state" to state,

            "encoder" to
                encoderChoice?.name,

            "error" to error,

            "codec" to
                when (
                    encoderChoice?.mime
                ) {
                    C.HEVC ->
                        "hevc"

                    C.AVC ->
                        "avc"

                    else ->
                        "automatic"
                },

            "bitrate" to
                (
                    encoderChoice
                        ?.bitrate
                        ?: 0
                    ),

            "frames" to frames,

            "bytes" to bytes,

            "fps" to fps,

            "texture" to
                texture?.id(),

            "hardware" to
                (encoderChoice != null),

            "preview" to preview,

            "started" to started
        )

    fun telemetry():
        Map<String, Any?> {
        val activity =
            context.getSystemService(
                Context.ACTIVITY_SERVICE
            ) as ActivityManager

        val memory =
            ActivityManager.MemoryInfo()

        activity.getMemoryInfo(
            memory
        )

        val thermal =
            if (
                Build.VERSION.SDK_INT >=
                29
            ) {
                val power =
                    context.getSystemService(
                        Context.POWER_SERVICE
                    ) as PowerManager

                when (
                    power.currentThermalStatus
                ) {
                    PowerManager
                        .THERMAL_STATUS_NONE ->
                        "normal"

                    PowerManager
                        .THERMAL_STATUS_LIGHT,
                    PowerManager
                        .THERMAL_STATUS_MODERATE ->
                        "warm"

                    PowerManager
                        .THERMAL_STATUS_SEVERE ->
                        "hot"

                    PowerManager
                        .THERMAL_STATUS_CRITICAL,
                    PowerManager
                        .THERMAL_STATUS_EMERGENCY,
                    PowerManager
                        .THERMAL_STATUS_SHUTDOWN ->
                        "critical"

                    else ->
                        "unknown"
                }
            } else {
                "unknown"
            }

        return mapOf(
            "freeBytes" to
                storage.free(),

            "totalBytes" to
                storage.total(),

            "availableRam" to
                memory.availMem,

            "totalRam" to
                memory.totalMem,

            "cpu" to null,

            "temperature" to null,

            "thermal" to thermal
        )
    }

    fun storageStatus():
        Map<String, Any> =
        storage.status()

    fun configureStorage(
        args: Map<*, *>
    ) {
        storage.maximum =
            args.longValue(
                "storageBytes",
                16L * C.GIB,
                512L * C.MIB,
                2048L * C.GIB
            )

        storage.reserve =
            args.longValue(
                "reserveBytes",
                2L * C.GIB,
                256L * C.MIB,
                128L * C.GIB
            )

        storage.retentionHours =
            args.longValue(
                "retentionHours",
                72,
                1,
                720
            )
    }

    fun start(
        args: Map<*, *>
    ) {
        check(
            !running.get()
        ) {
            "Recorder already active"
        }

        check(
            context.checkSelfPermission(
                Manifest.permission.CAMERA
            ) ==
                PackageManager
                    .PERMISSION_GRANTED
        ) {
            "Camera permission missing"
        }

        val cameraId =
            args.string(
                "cameraId"
            )

        check(
            cameraManager.cameraIdList
                .contains(cameraId)
        ) {
            "Camera unavailable"
        }

        configureStorage(args)

        val mode =
            args.string(
                "mode",
                "recordOnly"
            )

        preview =
            mode ==
                "recordAndPreview" ||
                mode ==
                "previewOnly"

        val format =
            args.map("format")

        val width =
            format.integer(
                "width",
                1280,
                160,
                3840
            )

        val height =
            format.integer(
                "height",
                720,
                120,
                2160
            )

        val requestedFps =
            format.integer(
                "fps",
                25,
                5,
                60
            )

        val record =
            mode !=
                "previewOnly"

        val choice =
            if (record) {
                Encoders.select(
                    codec =
                        args.string(
                            "codec",
                            "automatic"
                        ),

                    width =
                        width,

                    height =
                        height,

                    fps =
                        requestedFps,

                    hevcBitrate =
                        args.integer(
                            "hevcBitrate",
                            1800000,
                            200000,
                            30000000
                        ),

                    avcBitrate =
                        args.integer(
                            "avcBitrate",
                            3000000,
                            200000,
                            30000000
                        )
                )
            } else {
                null
            }

        if (choice != null) {
            val anticipated =
                choice.bitrate.toLong() *
                    args.integer(
                        "segmentSeconds",
                        60,
                        30,
                        300
                    ) /
                    8

            check(
                storage.maintain(
                    anticipated
                )
            ) {
                "Insufficient recording storage"
            }
        }

        state =
            "starting"

        error =
            null

        started =
            now()

        frames =
            0

        bytes =
            0

        fps =
            0.0

        previousFrames =
            0

        previousTime =
            SystemClock
                .elapsedRealtime()

        encoderChoice =
            choice

        running.set(true)

        try {
            if (choice != null) {
                val codec =
                    Encoders.create(
                        choice
                    )

                encoder =
                    codec

                encoderSurface =
                    codec.createInputSurface()

                writer =
                    SegmentWriter(
                        storage =
                            storage,

                        index =
                            index,

                        segmentSeconds =
                            args.integer(
                                "segmentSeconds",
                                60,
                                30,
                                300
                            )
                    )

                codec.start()
            }

            if (preview) {
                val registry =
                    textures
                        ?: error(
                            "Flutter texture unavailable"
                        )

                val createdTexture =
                    onUiThreadBlocking {
                        registry.createSurfaceTexture()
                    }

                texture =
                    createdTexture

                onUiThreadBlocking {
                    createdTexture
                        .surfaceTexture()
                        .setDefaultBufferSize(
                            width,
                            height
                        )
                }

                previewSurface =
                    Surface(
                        createdTexture.surfaceTexture()
                    )
            }

            openCamera(
                cameraId,
                requestedFps,
                record
            )

            handler.postDelayed(
                monitor,
                5000
            )
        } catch (
            exception: Exception
        ) {
            stopInternal(
                failed = true
            )

            throw exception
        }
    }

    private fun openCamera(
        cameraId: String,
        requestedFps: Int,
        record: Boolean
    ) {
        cameraManager.openCamera(
            cameraId,

            object :
                CameraDevice
                    .StateCallback() {
                override fun onOpened(
                    device: CameraDevice
                ) {
                    if (
                        !running.get()
                    ) {
                        device.close()
                        return
                    }

                    camera =
                        device

                    createSession(
                        device,
                        requestedFps,
                        record
                    )
                }

                override fun onDisconnected(
                    device: CameraDevice
                ) {
                    device.close()

                    fail(
                        "Camera disconnected"
                    )
                }

                override fun onError(
                    device: CameraDevice,
                    error: Int
                ) {
                    device.close()

                    fail(
                        "Camera error $error"
                    )
                }
            },

            handler
        )
    }

    private fun createSession(
        device: CameraDevice,
        requestedFps: Int,
        record: Boolean
    ) {
        val surfaces =
            ArrayList<Surface>()

        encoderSurface?.let {
            surfaces.add(it)
        }

        previewSurface?.let {
            surfaces.add(it)
        }

        check(
            surfaces.isNotEmpty()
        )

        val request =
            device.createCaptureRequest(
                if (record) {
                    CameraDevice
                        .TEMPLATE_RECORD
                } else {
                    CameraDevice
                        .TEMPLATE_PREVIEW
                }
            )

        for (
            surface in surfaces
        ) {
            request.addTarget(
                surface
            )
        }

        val characteristics =
            cameraManager
                .getCameraCharacteristics(
                    device.id
                )

        val ranges =
            characteristics.get(
                CameraCharacteristics
                    .CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
            )

        val selected =
            ranges
                ?.filter {
                    it.lower <=
                        requestedFps &&
                        it.upper >=
                        requestedFps
                }
                ?.minByOrNull {
                    (
                        it.upper -
                            it.lower
                        )
                }

        if (selected != null) {
            request.set(
                CaptureRequest
                    .CONTROL_AE_TARGET_FPS_RANGE,
                selected
            )
        }

        val focus =
            characteristics.get(
                CameraCharacteristics
                    .CONTROL_AF_AVAILABLE_MODES
            )

        if (
            focus?.contains(
                CaptureRequest
                    .CONTROL_AF_MODE_CONTINUOUS_VIDEO
            ) == true
        ) {
            request.set(
                CaptureRequest
                    .CONTROL_AF_MODE,
                CaptureRequest
                    .CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }

        device.createCaptureSession(
            surfaces,

            object :
                CameraCaptureSession
                    .StateCallback() {
                override fun onConfigured(
                    capture:
                        CameraCaptureSession
                ) {
                    if (
                        !running.get()
                    ) {
                        capture.close()
                        return
                    }

                    session =
                        capture

                    capture.setRepeatingRequest(
                        request.build(),
                        null,
                        handler
                    )

                    state =
                        if (record) {
                            "recording"
                        } else {
                            "previewing"
                        }

                    if (record) {
                        handler.post(
                            drain
                        )
                    }

                    emit(
                        "recorder",
                        status()
                    )
                }

                override fun onConfigureFailed(
                    session:
                        CameraCaptureSession
                ) {
                    fail(
                        "Camera configuration unsupported"
                    )
                }
            },

            handler
        )
    }

    private val drain =
        object : Runnable {
            override fun run() {
                if (
                    !running.get()
                ) {
                    return
                }

                try {
                    val codec =
                        encoder
                            ?: return

                    val info =
                        MediaCodec
                            .BufferInfo()

                    repeat(32) {
                        when (
                            val output =
                                codec
                                    .dequeueOutputBuffer(
                                        info,
                                        0
                                    )
                        ) {
                            MediaCodec
                                .INFO_TRY_AGAIN_LATER ->
                                return@repeat

                            MediaCodec
                                .INFO_OUTPUT_FORMAT_CHANGED ->
                                writer?.setFormat(
                                    codec.outputFormat
                                )

                            else -> {
                                if (
                                    output >= 0
                                ) {
                                    val buffer =
                                        codec
                                            .getOutputBuffer(
                                                output
                                            )

                                    if (
                                        buffer !=
                                        null &&
                                        info.size >
                                        0
                                    ) {
                                        writer?.write(
                                            buffer,
                                            info
                                        )

                                        frames++

                                        bytes +=
                                            info.size
                                    }

                                    codec
                                        .releaseOutputBuffer(
                                            output,
                                            false
                                        )
                                }
                            }
                        }
                    }

                    if (
                        writer
                            ?.shouldRotate() ==
                        true
                    ) {
                        codec.setParameters(
                            Bundle().apply {
                                putInt(
                                    MediaCodec
                                        .PARAMETER_KEY_REQUEST_SYNC_FRAME,
                                    0
                                )
                            }
                        )
                    }

                    handler.postDelayed(
                        this,
                        5
                    )
                } catch (
                    exception: Exception
                ) {
                    fail(
                        "Encoder failure"
                    )
                }
            }
        }

    private val monitor =
        object : Runnable {
            override fun run() {
                if (
                    !running.get()
                ) {
                    return
                }

                val current =
                    SystemClock
                        .elapsedRealtime()

                val elapsed =
                    current -
                        previousTime

                if (elapsed > 0) {
                    fps =
                        (
                            frames -
                                previousFrames
                            ) *
                            1000.0 /
                            elapsed
                }

                previousFrames =
                    frames

                previousTime =
                    current

                if (
                    !storage.maintain()
                ) {
                    fail(
                        "Storage reserve exhausted"
                    )

                    return
                }

                emit(
                    "recorder",
                    status()
                )

                emit(
                    "storage",
                    storage.status()
                )

                emit(
                    "telemetry",
                    telemetry()
                )

                handler.postDelayed(
                    this,
                    5000
                )
            }
        }

    fun stop() {
        stopInternal(
            failed = false
        )
    }

    private fun stopInternal(
        failed: Boolean
    ) {
        running.set(false)

        handler.removeCallbacks(
            drain
        )

        handler.removeCallbacks(
            monitor
        )

        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }

        try {
            session?.close()
        } catch (_: Exception) {
        }

        session =
            null

        try {
            camera?.close()
        } catch (_: Exception) {
        }

        camera =
            null

        try {
            encoder
                ?.signalEndOfInputStream()
        } catch (_: Exception) {
        }

        try {
            writer?.finish()
        } catch (_: Exception) {
        }

        try {
            encoder?.stop()
        } catch (_: Exception) {
        }

        try {
            encoder?.release()
        } catch (_: Exception) {
        }

        encoder =
            null

        writer =
            null

        encoderSurface
            ?.release()

        encoderSurface =
            null

        previewSurface
            ?.release()

        previewSurface =
            null

        val textureToRelease =
            texture

        texture =
            null

        if (textureToRelease != null) {
            try {
                onUiThreadBlocking {
                    textureToRelease.release()
                }
            } catch (_: Exception) {
                // Continue releasing recorder resources even if Flutter
                // has already detached its renderer.
            }
        }

        preview =
            false

        state =
            if (failed) {
                "failed"
            } else {
                "idle"
            }

        started =
            null

        emit(
            "recorder",
            status()
        )
    }

    private fun fail(
        message: String
    ) {
        error =
            message

        stopInternal(
            failed = true
        )

        emit(
            "recorder",
            status()
        )
    }

    fun protectIncident() {
        check(
            state == "recording"
        )

        writer
            ?.protectCurrent()

        index.list()
            .firstOrNull()
            ?.let {
                index.save(
                    it.copy(
                        protected = true
                    )
                )
            }
    }

    fun recordings():
        List<Map<String, Any>> =
        index.list()
            .map {
                it.map()
            }

    fun protect(
        id: String,
        value: Boolean
    ) {
        val record =
            index.get(id)
                ?: error(
                    "Recording unavailable"
                )

        index.save(
            record.copy(
                protected = value
            )
        )
    }

    fun delete(
        id: String
    ) {
        val record =
            index.get(id)
                ?: return

        check(
            !record.protected
        ) {
            "Protected recording"
        }

        val file =
            File(
                storage.root,
                record.fileName
            )

        if (
            file.exists() &&
            !file.delete()
        ) {
            error(
                "Unable to delete recording"
            )
        }

        index.delete(id)
    }

    fun path(
        id: String
    ): String {
        val record =
            index.get(id)
                ?: error(
                    "Recording unavailable"
                )

        val root =
            storage.root
                .canonicalFile

        val file =
            File(
                root,
                record.fileName
            ).canonicalFile

        check(
            file.path.startsWith(
                root.path +
                    File.separator
            )
        )

        check(
            file.isFile
        )

        return file.absolutePath
    }

    fun verified(
        id: String
    ) {
        val record =
            index.get(id)
                ?: error(
                    "Recording unavailable"
                )

        index.save(
            record.copy(
                verified = true
            )
        )
    }

    fun maintenance(
        args: Map<*, *>
    ) {
        configureStorage(args)

        storage.maintain()
    }
}

// =============================================================================
// RUNTIME
// =============================================================================

private object Runtime {
    @Volatile
    private var instance:
        Engine? = null

    @Synchronized
    fun engine(
        context: Context
    ): Engine {
        val existing =
            instance

        if (existing != null) {
            return existing
        }

        val created =
            Engine(
                context.applicationContext
            )

        instance =
            created

        return created
    }
}

// =============================================================================
// FOREGROUND SERVICE
// =============================================================================

class DriveRecordingService :
    Service() {
    override fun onBind(
        intent: Intent?
    ): IBinder? =
        null

    override fun onCreate() {
        super.onCreate()

        if (
            Build.VERSION.SDK_INT >=
            26
        ) {
            val manager =
                getSystemService(
                    Context
                        .NOTIFICATION_SERVICE
                ) as NotificationManager

            manager.createNotificationChannel(
                NotificationChannel(
                    C.CHANNEL,
                    "Naza Cam recording",
                    NotificationManager
                        .IMPORTANCE_LOW
                )
            )
        }
    }

    private fun notification():
        Notification {
        val open =
            PendingIntent
                .getActivity(
                    this,
                    1,
                    Intent(
                        this,
                        MainActivity::class.java
                    ),
                    PendingIntent
                        .FLAG_IMMUTABLE or
                        PendingIntent
                            .FLAG_UPDATE_CURRENT
                )

        val builder =
            if (
                Build.VERSION.SDK_INT >=
                26
            ) {
                Notification
                    .Builder(
                        this,
                        C.CHANNEL
                    )
            } else {
                Notification
                    .Builder(this)
            }

        return builder
            .setSmallIcon(
                android.R.drawable
                    .presence_video_online
            )
            .setContentTitle(
                "Naza Cam"
            )
            .setContentText(
                "Dashcam service active"
            )
            .setContentIntent(
                open
            )
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (
            Build.VERSION.SDK_INT >=
            30
        ) {
            startForeground(
                C.NOTIFICATION,
                notification(),
                ServiceInfo
                    .FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(
                C.NOTIFICATION,
                notification()
            )
        }

        return START_NOT_STICKY
    }
}

// =============================================================================
// FLUTTER ACTIVITY
// =============================================================================

class MainActivity :
    FlutterActivity() {
    private lateinit var engine:
        Engine

    private val main =
        Handler(
            Looper.getMainLooper()
        )

    override fun configureFlutterEngine(
        flutterEngine:
            FlutterEngine
    ) {
        super.configureFlutterEngine(
            flutterEngine
        )

        engine =
            Runtime.engine(this)

        engine.setTextureRegistry(
            flutterEngine.renderer
        )

        EventChannel(
            flutterEngine
                .dartExecutor
                .binaryMessenger,
            C.EVENTS
        ).setStreamHandler(
            object :
                EventChannel
                    .StreamHandler {
                override fun onListen(
                    arguments: Any?,
                    events:
                        EventChannel
                            .EventSink?
                ) {
                    engine.setSink(
                        events
                    )
                }

                override fun onCancel(
                    arguments: Any?
                ) {
                    engine.setSink(
                        null
                    )
                }
            }
        )

        MethodChannel(
            flutterEngine
                .dartExecutor
                .binaryMessenger,
            C.METHODS
        ).setMethodCallHandler {
                call,
                result ->
            handle(
                call,
                result
            )
        }
    }

    private fun async(
        result:
            MethodChannel.Result,
        operation:
            () -> Any?
    ) {
        engine.handler.post {
            try {
                val value =
                    operation()

                main.post {
                    result.success(
                        value
                    )
                }
            } catch (
                exception: Exception
            ) {
                main.post {
                    result.error(
                        "NAZA_CAM_ERROR",
                        exception.message
                            ?: "Operation failed",
                        null
                    )
                }
            }
        }
    }

    private fun handle(
        call: MethodCall,
        result:
            MethodChannel.Result
    ) {
        val args =
            call.arguments
                as? Map<*, *>
                ?: emptyMap<String, Any>()

        when (
            call.method
        ) {
            "initialize" ->
                async(result) {
                    check(
                        args.integer(
                            "protocol",
                            0,
                            0,
                            100
                        ) ==
                            C.PROTOCOL
                    )

                    mapOf(
                        "protocol" to
                            C.PROTOCOL,

                        "networkInputs" to
                            false
                    )
                }

            "cameras" ->
                async(result) {
                    engine.cameras()
                }

            "status" ->
                async(result) {
                    engine.status()
                }

            "telemetry" ->
                async(result) {
                    engine.telemetry()
                }

            "storage" ->
                async(result) {
                    engine
                        .storageStatus()
                }

            "start" -> {
                val service =
                    Intent(
                        this,
                        DriveRecordingService::
                            class.java
                    )

                if (
                    Build.VERSION.SDK_INT >=
                    26
                ) {
                    startForegroundService(
                        service
                    )
                } else {
                    startService(
                        service
                    )
                }

                if (
                    args.bool(
                        "keepAwake"
                    )
                ) {
                    window.addFlags(
                        WindowManager
                            .LayoutParams
                            .FLAG_KEEP_SCREEN_ON
                    )
                }

                async(result) {
                    engine.start(
                        args
                    )

                    engine.status()
                }
            }

            "stop" ->
                async(result) {
                    engine.stop()

                    main.post {
                        stopService(
                            Intent(
                                this,
                                DriveRecordingService::
                                    class.java
                            )
                        )

                        window.clearFlags(
                            WindowManager
                                .LayoutParams
                                .FLAG_KEEP_SCREEN_ON
                        )
                    }

                    engine.status()
                }

            "recordings" ->
                async(result) {
                    engine.recordings()
                }

            "protect" ->
                async(result) {
                    engine.protect(
                        args.string("id"),
                        args.bool("value")
                    )

                    mapOf(
                        "ok" to true
                    )
                }

            "delete" ->
                async(result) {
                    engine.delete(
                        args.string("id")
                    )

                    mapOf(
                        "ok" to true
                    )
                }

            "protectIncident" ->
                async(result) {
                    engine
                        .protectIncident()

                    mapOf(
                        "ok" to true
                    )
                }

            "maintenance" ->
                async(result) {
                    engine.maintenance(
                        args
                    )

                    mapOf(
                        "ok" to true
                    )
                }

            "mediaPath" ->
                async(result) {
                    mapOf(
                        "path" to
                            engine.path(
                                args.string(
                                    "id"
                                )
                            )
                    )
                }

            "verified" ->
                async(result) {
                    engine.verified(
                        args.string(
                            "id"
                        )
                    )

                    mapOf(
                        "ok" to true
                    )
                }

            else ->
                result.notImplemented()
        }
    }
}
