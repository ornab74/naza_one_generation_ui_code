package com.qroadscan.nazacam

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import io.flutter.plugin.common.EventChannel
import io.flutter.view.TextureRegistry
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object SecureDualContract {
    const val protocol = 2
    const val methods = "naza.cam/native"
    const val events = "naza.cam/events"
    const val monitorMs = 5000L
    const val startupTimeoutMs = 20_000L
    const val mimeHevc = "video/hevc"
    const val mimeAvc = "video/avc"
    const val logTag = "NazaCamSecureDual"
}

private fun Map<*, *>.sdString(key: String, fallback: String = ""): String =
    this[key]?.toString() ?: fallback

private fun Map<*, *>.sdBool(key: String, fallback: Boolean = false): Boolean =
    this[key] as? Boolean ?: fallback

private fun Map<*, *>.sdInt(key: String, fallback: Int, minimum: Int, maximum: Int): Int =
    ((this[key] as? Number)?.toInt() ?: fallback).coerceIn(minimum, maximum)

private fun Map<*, *>.sdLong(key: String, fallback: Long, minimum: Long, maximum: Long): Long =
    ((this[key] as? Number)?.toLong() ?: fallback).coerceIn(minimum, maximum)

private fun Map<*, *>.sdMap(key: String): Map<*, *> =
    this[key] as? Map<*, *> ?: emptyMap<String, Any>()

private data class SecureCameraFormat(
    val width: Int,
    val height: Int,
    val fps: Int,
    val previewSupported: Boolean,
)

internal class SecureCameraDiscovery(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun concurrentMap(): Map<String, Set<String>> {
        if (Build.VERSION.SDK_INT < 30) return emptyMap()
        return try {
            val output = LinkedHashMap<String, MutableSet<String>>()
            manager.concurrentCameraIds.forEach { group ->
                group.forEach { id ->
                    output.getOrPut(id) { LinkedHashSet() }.addAll(group - id)
                }
            }
            output
        } catch (exception: Exception) {
            Log.w(SecureDualContract.logTag, "Concurrent camera discovery failed", exception)
            emptyMap()
        }
    }

    fun discover(): List<Map<String, Any?>> {
        val concurrent = concurrentMap()
        val output = ArrayList<Map<String, Any?>>()
        for (cameraId in manager.cameraIdList) {
            try {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                val sensorOrientation = characteristics.get(
                    CameraCharacteristics.SENSOR_ORIENTATION,
                ) ?: 0
                val streamMap = characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
                ) ?: continue
                val aeRanges = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
                ) ?: emptyArray()
                val recordSizes = streamMap.getOutputSizes(MediaCodec::class.java)
                    ?: emptyArray<Size>()
                val previewSizes = streamMap
                    .getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    ?.toSet()
                    ?: emptySet()
                val formats = LinkedHashMap<String, SecureCameraFormat>()
                recordSizes
                    .asSequence()
                    .filter { it.width in 160..3840 && it.height in 120..2160 }
                    .sortedBy { it.width.toLong() * it.height.toLong() }
                    .take(128)
                    .forEach { size ->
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
                        val aeMaximum = aeRanges.maxOfOrNull { it.upper } ?: 30
                        val recordMaximum = if (recordDuration > 0L) {
                            (1_000_000_000L / recordDuration).toInt().coerceAtLeast(1)
                        } else {
                            aeMaximum
                        }
                        val combinedDuration = max(recordDuration, previewDuration)
                        val previewMaximum = if (size in previewSizes && combinedDuration > 0L) {
                            (1_000_000_000L / combinedDuration).toInt().coerceAtLeast(1)
                        } else if (size in previewSizes) {
                            aeMaximum
                        } else {
                            0
                        }
                        val maximum = min(recordMaximum, aeMaximum).coerceAtMost(60)
                        listOf(5, 10, 15, 20, 24, 25, 30, 60).forEach { fps ->
                            if (fps > maximum) return@forEach
                            if (aeRanges.isNotEmpty() && aeRanges.none { fps in it.lower..it.upper }) {
                                return@forEach
                            }
                            val format = SecureCameraFormat(
                                size.width,
                                size.height,
                                fps,
                                size in previewSizes && fps <= previewMaximum,
                            )
                            formats["${size.width}x${size.height}@$fps"] = format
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
                        "sensorOrientation" to sensorOrientation,
                        "recordingSupported" to formats.isNotEmpty(),
                        "previewSupported" to formats.values.any { it.previewSupported },
                        "concurrentWith" to (concurrent[cameraId]?.sorted() ?: emptyList<String>()),
                        "dualCameraCapable" to !concurrent[cameraId].isNullOrEmpty(),
                        "formats" to formats.values.map {
                            mapOf(
                                "width" to it.width,
                                "height" to it.height,
                                "fps" to it.fps,
                                "previewSupported" to it.previewSupported,
                            )
                        },
                    ),
                )
            } catch (exception: Exception) {
                Log.w(SecureDualContract.logTag, "Camera discovery failed for $cameraId", exception)
            }
        }
        return output
    }
}

private data class SecureEncoderChoice(
    val name: String,
    val mime: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
)

private data class SecureConfiguredEncoder(
    val codec: MediaCodec,
    val surface: Surface,
    val choice: SecureEncoderChoice,
)

private object SecureEncoders {
    fun configure(
        requestedCodec: String,
        width: Int,
        height: Int,
        fps: Int,
        hevcBitrate: Int,
        avcBitrate: Int,
    ): SecureConfiguredEncoder {
        val requestedMimes = when (requestedCodec) {
            "hevc" -> listOf(SecureDualContract.mimeHevc)
            "avc" -> listOf(SecureDualContract.mimeAvc)
            else -> listOf(SecureDualContract.mimeHevc, SecureDualContract.mimeAvc)
        }
        val failures = ArrayList<String>()
        for (mime in requestedMimes) {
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
                    val requested = if (mime == SecureDualContract.mimeHevc) {
                        hevcBitrate
                    } else {
                        avcBitrate
                    }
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
                    return SecureConfiguredEncoder(
                        codec,
                        surface,
                        SecureEncoderChoice(info.name, mime, bitrate, width, height, fps),
                    )
                } catch (exception: Exception) {
                    failures.add("${info.name}:${exception.javaClass.simpleName}")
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
            if (failures.isEmpty()) {
                "No compatible hardware encoder for ${width}x$height@$fps"
            } else {
                "Hardware encoder configuration failed: ${failures.take(4).joinToString()}"
            },
        )
    }
}

private data class SecureCaptureSpec(
    val cameraId: String,
    val role: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,
    val hevcBitrate: Int,
    val avcBitrate: Int,
    val orientation: Int,
    val preview: Boolean,
    val record: Boolean,
    val autoReconnect: Boolean,
) {
    companion object {
        fun fromMap(
            values: Map<*, *>,
            roleFallback: String,
            preview: Boolean,
            record: Boolean,
        ): SecureCaptureSpec {
            val format = values.sdMap("format")
            val normalizedOrientation = values.sdInt("rotation", 0, 0, 270) / 90 * 90
            return SecureCaptureSpec(
                cameraId = values.sdString("cameraId"),
                role = values.sdString("role", roleFallback),
                width = format.sdInt("width", 1280, 160, 3840),
                height = format.sdInt("height", 720, 120, 2160),
                fps = format.sdInt("fps", 25, 5, 60),
                codec = values.sdString("codec", "automatic"),
                hevcBitrate = values.sdInt(
                    "hevcBitrate",
                    1_800_000,
                    200_000,
                    30_000_000,
                ),
                avcBitrate = values.sdInt(
                    "avcBitrate",
                    3_000_000,
                    200_000,
                    30_000_000,
                ),
                orientation = normalizedOrientation,
                preview = preview,
                record = record,
                autoReconnect = values.sdBool("reconnect", true),
            )
        }
    }
}

private class SecureSegmentWriter(
    private val evidenceVault: EvidenceVault,
    private val storage: SecureRecordingStorage,
    private val spec: SecureCaptureSpec,
    private val sessionId: String,
    private val segmentSeconds: Int,
) {
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var temporary: File? = null
    private var currentId: String? = null
    private var started: String? = null
    private var firstPts = -1L
    private var lastPts = -1L
    private var sampleCount = 0L
    private var segmentBytes = 0L
    private var rotationRequested = false
    private var protectCurrent = false
    private var protectNext = 0

    fun setFormat(value: MediaFormat) {
        if (format == null) format = value
    }

    fun requestSyncFrameIfDue(): Boolean {
        if (rotationRequested || firstPts < 0L || lastPts < 0L) return false
        if (lastPts - firstPts < segmentSeconds * 1_000_000L) return false
        rotationRequested = true
        return true
    }

    fun protectCurrentAndNext() {
        protectCurrent = true
        protectNext = max(protectNext, 1)
    }

    private fun begin(presentationTimeUs: Long) {
        check(storage.maintain()) { "Storage reserve exhausted" }
        val id = secureId()
        val file = File(storage.root, "$id.pending.mp4")
        check(!file.exists())
        val mediaFormat = format ?: error("Encoder output format unavailable")
        val output = MediaMuxer(
            file.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        )
        try {
            if (spec.orientation in setOf(0, 90, 180, 270)) {
                output.setOrientationHint(spec.orientation)
            }
            track = output.addTrack(mediaFormat)
            output.start()
        } catch (exception: Exception) {
            try {
                output.release()
            } finally {
                file.delete()
            }
            throw exception
        }
        storage.notePending(file)
        muxer = output
        temporary = file
        currentId = id
        started = secureUtcNow()
        firstPts = presentationTimeUs
        lastPts = presentationTimeUs
        sampleCount = 0L
        segmentBytes = 0L
        rotationRequested = false
        if (!protectCurrent && protectNext > 0) {
            protectCurrent = true
            protectNext--
        }
    }

    fun write(buffer: ByteBuffer, information: MediaCodec.BufferInfo) {
        if (information.size <= 0) return
        if (information.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        val keyframe = information.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (muxer == null) {
            if (!keyframe) return
            begin(information.presentationTimeUs)
        } else if (rotationRequested && keyframe) {
            finish()
            begin(information.presentationTimeUs)
        }
        val relativeTime = information.presentationTimeUs - firstPts
        if (relativeTime < 0L) return
        val adjusted = MediaCodec.BufferInfo().apply {
            set(
                information.offset,
                information.size,
                relativeTime,
                information.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
            )
        }
        buffer.position(information.offset)
        buffer.limit(information.offset + information.size)
        muxer?.writeSampleData(track, buffer, adjusted)
        lastPts = information.presentationTimeUs
        sampleCount++
        segmentBytes += information.size.toLong()
        temporary?.let(storage::updatePending)
    }

    fun finish() {
        val activeMuxer = muxer ?: return
        val file = temporary
        val id = currentId
        val segmentStarted = started
        val shouldProtect = protectCurrent
        val samples = sampleCount

        muxer = null
        temporary = null
        currentId = null
        started = null
        firstPts = -1L
        lastPts = -1L
        sampleCount = 0L
        segmentBytes = 0L
        rotationRequested = false
        protectCurrent = false

        var stopFailure: Exception? = null
        try {
            if (samples > 0) activeMuxer.stop()
        } catch (exception: Exception) {
            stopFailure = exception
        } finally {
            activeMuxer.release()
        }

        if (file == null || id == null || segmentStarted == null || samples == 0L) {
            file?.let {
                storage.clearPending(it)
                it.delete()
            }
            stopFailure?.let { throw it }
            return
        }

        if (stopFailure != null) {
            val recovery = File(storage.root, "$id.recovery.mp4")
            if (file.renameTo(recovery)) storage.notePending(recovery)
            throw stopFailure
        }

        evidenceVault.sealAsync(
            PlainEvidenceSegment(
                id = id,
                file = file,
                started = segmentStarted,
                ended = secureUtcNow(),
                cameraId = spec.cameraId,
                cameraRole = spec.role,
                sessionId = sessionId,
                width = spec.width,
                height = spec.height,
                fps = spec.fps,
                orientation = spec.orientation,
                protected = shouldProtect,
            ),
        )
    }
}

private class SecureCameraPipeline(
    val spec: SecureCaptureSpec,
    evidenceVault: EvidenceVault,
    storage: SecureRecordingStorage,
    sessionId: String,
    segmentSeconds: Int,
    private val callbackHandler: Handler,
) {
    var camera: CameraDevice? = null
    var session: CameraCaptureSession? = null
    var previewSurface: Surface? = null

    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var writer: SecureSegmentWriter? = null
    private var encoderChoice: SecureEncoderChoice? = null

    var frames = 0L
        private set
    var bytesWritten = 0L
        private set
    var currentBitrate = 0
        private set
    var measuredFps = 0.0
        private set
    private var previousFrames = 0L
    private var previousTime = SystemClock.elapsedRealtime()
    private var bitrateReduced = false

    init {
        if (spec.record) {
            val configured = SecureEncoders.configure(
                spec.codec,
                spec.width,
                spec.height,
                spec.fps,
                spec.hevcBitrate,
                spec.avcBitrate,
            )
            encoder = configured.codec
            encoderSurface = configured.surface
            encoderChoice = configured.choice
            currentBitrate = configured.choice.bitrate
            writer = SecureSegmentWriter(
                evidenceVault,
                storage,
                spec,
                sessionId,
                segmentSeconds,
            )
        }
    }

    fun outputSurfaces(): List<Surface> = buildList {
        encoderSurface?.let(::add)
        previewSurface?.let(::add)
    }

    fun outputConfigurations(): List<OutputConfiguration> =
        outputSurfaces().map(::OutputConfiguration)

    fun encoderName(): String? = encoderChoice?.name
    fun codecName(): String = when (encoderChoice?.mime) {
        SecureDualContract.mimeHevc -> "hevc"
        SecureDualContract.mimeAvc -> "avc"
        else -> "automatic"
    }

    fun createRequest(): CaptureRequest {
        val device = camera ?: error("Camera ${spec.cameraId} is not open")
        val request = device.createCaptureRequest(
            if (spec.record) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,
        )
        outputSurfaces().forEach(request::addTarget)
        val characteristics = (device.contextCameraManager()).getCameraCharacteristics(device.id)
        val ranges = characteristics.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        )
        ranges
            ?.filter { it.lower <= spec.fps && it.upper >= spec.fps }
            ?.minByOrNull { (it.upper - it.lower) * 1000 + abs(it.upper - spec.fps) }
            ?.let { request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        val focusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (focusModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            request.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            )
        }
        return request.build()
    }

    private fun CameraDevice.contextCameraManager(): CameraManager {
        return callbackHandler.looper.thread.contextClassLoader
            ?.let { null }
            ?: throw IllegalStateException("Camera manager unavailable")
    }

    fun startRepeating(cameraManager: CameraManager) {
        val captureSession = session ?: error("Camera session is unavailable")
        val device = camera ?: error("Camera is unavailable")
        val request = device.createCaptureRequest(
            if (spec.record) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,
        )
        outputSurfaces().forEach(request::addTarget)
        val characteristics = cameraManager.getCameraCharacteristics(device.id)
        val ranges = characteristics.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        )
        ranges
            ?.filter { it.lower <= spec.fps && it.upper >= spec.fps }
            ?.minByOrNull { (it.upper - it.lower) * 1000 + abs(it.upper - spec.fps) }
            ?.let { request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        val focusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (focusModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            request.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            )
        }
        captureSession.setRepeatingRequest(request.build(), null, callbackHandler)
    }

    fun drain(maximumBuffers: Int, timeoutUs: Long): Boolean {
        val codec = encoder ?: return true
        val information = MediaCodec.BufferInfo()
        var processed = 0
        while (processed < maximumBuffers) {
            when (val output = codec.dequeueOutputBuffer(information, timeoutUs)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> writer?.setFormat(codec.outputFormat)
                else -> if (output >= 0) {
                    val eos = information.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        val buffer = codec.getOutputBuffer(output)
                        if (buffer != null && information.size > 0) {
                            writer?.write(buffer, information)
                            if (information.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                frames++
                                bytesWritten += information.size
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

    fun requestSyncFrameIfDue() {
        if (writer?.requestSyncFrameIfDue() != true) return
        try {
            encoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (exception: Exception) {
            Log.w(SecureDualContract.logTag, "Sync request rejected for ${spec.role}", exception)
        }
    }

    fun protectIncident() {
        writer?.protectCurrentAndNext()
    }

    fun updateMeasuredFps() {
        val current = SystemClock.elapsedRealtime()
        val elapsed = current - previousTime
        if (elapsed > 0L) measuredFps = (frames - previousFrames) * 1000.0 / elapsed
        previousFrames = frames
        previousTime = current
    }

    fun reduceBitrateIfNeeded(thermal: String, pressure: String) {
        val codec = encoder ?: return
        if (bitrateReduced || currentBitrate <= 500_000) return
        if (thermal != "hot" && pressure !in setOf("severe", "critical")) return
        val target = max(500_000, (currentBitrate * 0.75).toInt())
        try {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target)
            })
            currentBitrate = target
        } catch (exception: Exception) {
            Log.w(SecureDualContract.logTag, "Bitrate adjustment rejected", exception)
        }
        bitrateReduced = true
    }

    fun closeSessionAndCamera() {
        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            session?.abortCaptures()
        } catch (_: Exception) {
        }
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null
    }

    fun stopEncoder(): String? {
        val codec = encoder ?: return null
        var failure: String? = null
        try {
            codec.signalEndOfInputStream()
            val deadline = SystemClock.elapsedRealtime() + 2500L
            var eos = false
            while (SystemClock.elapsedRealtime() < deadline) {
                if (drain(64, 10_000L)) {
                    eos = true
                    break
                }
            }
            if (!eos) failure = "${spec.role} encoder did not reach EOS"
        } catch (exception: Exception) {
            failure = "${spec.role} encoder shutdown failed"
            Log.w(SecureDualContract.logTag, failure, exception)
        }
        try {
            writer?.finish()
        } catch (exception: Exception) {
            failure = "${spec.role} final segment requires recovery"
            Log.e(SecureDualContract.logTag, failure, exception)
        }
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
        encoder = null
        writer = null
        try {
            encoderSurface?.release()
        } catch (_: Exception) {
        }
        encoderSurface = null
        return failure
    }
}

private fun validateCameraFormat(
    manager: CameraManager,
    spec: SecureCaptureSpec,
) {
    val characteristics = manager.getCameraCharacteristics(spec.cameraId)
    val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?: error("Camera ${spec.cameraId} has no stream configuration map")
    val selected = Size(spec.width, spec.height)
    var limitingDuration = 0L
    if (spec.record) {
        val recordSizes = map.getOutputSizes(MediaCodec::class.java)?.toSet() ?: emptySet()
        check(selected in recordSizes) {
            "Camera ${spec.cameraId} does not support ${spec.width}x${spec.height} recording"
        }
        limitingDuration = max(
            limitingDuration,
            try {
                map.getOutputMinFrameDuration(MediaCodec::class.java, selected)
            } catch (_: Exception) {
                0L
            },
        )
    }
    if (spec.preview) {
        val previewSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            ?.toSet()
            ?: emptySet()
        check(selected in previewSizes) {
            "Camera ${spec.cameraId} does not support ${spec.width}x${spec.height} preview"
        }
        limitingDuration = max(
            limitingDuration,
            try {
                map.getOutputMinFrameDuration(
                    android.graphics.SurfaceTexture::class.java,
                    selected,
                )
            } catch (_: Exception) {
                0L
            },
        )
    }
    if (limitingDuration > 0L) {
        val maximumFps = (1_000_000_000L / limitingDuration).toInt().coerceAtLeast(1)
        check(spec.fps <= maximumFps) {
            "Camera ${spec.cameraId} supports at most $maximumFps FPS for this output"
        }
    }
    val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
    if (!ranges.isNullOrEmpty()) {
        check(ranges.any { spec.fps in it.lower..it.upper }) {
            "Camera ${spec.cameraId} has no AE range containing ${spec.fps} FPS"
        }
    }
}

internal class SecureDualEngine(private val context: Context) {
    private val thread = HandlerThread("NazaCamSecureDual").apply { start() }
    val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val running = AtomicBoolean(false)
    private var eventSink: EventChannel.EventSink? = null
    private var textureRegistry: TextureRegistry? = null
    private var textureEntry: TextureRegistry.SurfaceTextureEntry? = null
    private var previewSurface: Surface? = null
    private val pipelines = ArrayList<SecureCameraPipeline>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var state = "idle"
    private var error: String? = null
    private var started: String? = null
    private var sessionId = ""
    private var generation = 0L
    private var openAttempt = 0L
    private var pendingOpen = 0
    private var pendingSessions = 0
    private var reconnectAttempts = 0
    private var reconnectTask: Runnable? = null
    private var startupTimeout: Runnable? = null
    private var keepAdaptiveQuality = true
    private var keepThermalProtection = true

    private val evidence by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        EvidenceVault(
            context,
            handler,
            onRecordSealed = { record ->
                emit("segment", record.map())
                emit("storage", evidence.storage.status())
            },
            onFailure = { message ->
                if (running.get()) {
                    fail(message)
                } else {
                    state = "failed"
                    error = message
                    emit("recorder", status())
                }
            },
        )
    }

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
            if (running.get() && textureEntry != null) {
                fail("Flutter preview host detached")
            }
        }
    }

    private fun emit(type: String, data: Map<String, Any?>) {
        main.post { eventSink?.success(mapOf("type" to type, "data" to data)) }
    }

    fun initialize(): Map<String, Any> {
        val capabilities = LinkedHashMap<String, Any>()
        capabilities["protocol"] = SecureDualContract.protocol
        capabilities["networkInputs"] = false
        capabilities["audioSupported"] = false
        capabilities["gpsSupported"] = false
        capabilities["concurrentCameraApi"] = (Build.VERSION.SDK_INT >= 30)
        capabilities["concurrentCameraGroups"] = if (Build.VERSION.SDK_INT >= 30) {
            try {
                cameraManager.concurrentCameraIds.map { it.sorted() }
            } catch (_: Exception) {
                emptyList<List<String>>()
            }
        } else {
            emptyList<List<String>>()
        }
        capabilities.putAll(evidence.capabilities())
        return capabilities
    }

    fun cameras(): List<Map<String, Any?>> = SecureCameraDiscovery(context).discover()

    fun status(): Map<String, Any?> {
        val active = pipelines.map { pipeline ->
            mapOf(
                "cameraId" to pipeline.spec.cameraId,
                "role" to pipeline.spec.role,
                "width" to pipeline.spec.width,
                "height" to pipeline.spec.height,
                "fps" to pipeline.spec.fps,
                "orientation" to pipeline.spec.orientation,
                "encoder" to pipeline.encoderName(),
                "codec" to pipeline.codecName(),
                "bitrate" to pipeline.currentBitrate,
                "frames" to pipeline.frames,
                "bytes" to pipeline.bytesWritten,
                "measuredFps" to pipeline.measuredFps,
            )
        }
        val previewPipeline = pipelines.firstOrNull { it.spec.preview }
        return mapOf(
            "state" to state,
            "encoder" to pipelines.mapNotNull { it.encoderName() }.joinToString(" + ")
                .ifBlank { null },
            "error" to error,
            "codec" to if (pipelines.size == 1) pipelines.firstOrNull()?.codecName() else "multi",
            "bitrate" to pipelines.sumOf { it.currentBitrate },
            "frames" to pipelines.sumOf { it.frames },
            "bytes" to pipelines.sumOf { it.bytesWritten },
            "fps" to if (pipelines.isEmpty()) 0.0 else pipelines.map { it.measuredFps }.average(),
            "texture" to textureEntry?.id(),
            "hardware" to pipelines.any { it.encoderName() != null },
            "preview" to (textureEntry != null),
            "previewWidth" to (previewPipeline?.spec?.width ?: 0),
            "previewHeight" to (previewPipeline?.spec?.height ?: 0),
            "previewRotation" to (previewPipeline?.spec?.orientation ?: 0),
            "dualActive" to (pipelines.size == 2),
            "activeCameras" to active,
            "started" to started,
            "sessionId" to sessionId,
        )
    }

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
            "freeBytes" to evidence.storage.freeBytes(),
            "totalBytes" to evidence.storage.totalBytes(),
            "availableRam" to memory.availMem,
            "totalRam" to memory.totalMem,
            "cpu" to null,
            "temperature" to null,
            "thermal" to thermal,
        )
    }

    fun storageStatus(): Map<String, Any> = LinkedHashMap<String, Any>().apply {
        putAll(evidence.storage.status())
        putAll(evidence.capabilities())
    }

    private fun configureStorage(args: Map<*, *>) {
        evidence.storage.maximumBytes = args.sdLong(
            "storageBytes",
            16L * SecureMediaContract.gib,
            512L * SecureMediaContract.mib,
            2048L * SecureMediaContract.gib,
        )
        evidence.storage.reserveBytes = args.sdLong(
            "reserveBytes",
            2L * SecureMediaContract.gib,
            256L * SecureMediaContract.mib,
            128L * SecureMediaContract.gib,
        )
        evidence.storage.retentionHours = args.sdLong("retentionHours", 72L, 1L, 720L)
        evidence.storage.adaptiveRetention = args.sdBool("adaptiveRetention", true)
    }

    private fun validateConcurrentPair(ids: Set<String>) {
        check(ids.size == 2)
        check(Build.VERSION.SDK_INT >= 30) {
            "Concurrent front/rear recording requires Android 11 or newer"
        }
        val groups = cameraManager.concurrentCameraIds
        check(groups.any { group -> ids.all(group::contains) }) {
            "This head unit does not advertise the selected cameras as a concurrent pair"
        }
    }

    private fun acquireWakeLock() {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "NazaCam:SecureDualRecording",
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
            Log.w(SecureDualContract.logTag, "Wake lock renewal failed", exception)
        }
    }

    fun start(args: Map<*, *>) {
        check(!running.get()) { "Recorder already active" }
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "Camera permission missing"
        }
        check(!args.sdBool("audio")) { "Audio recording is not implemented in this build" }
        check(!args.sdBool("gps")) { "GPS recording is not implemented in this build" }

        val mode = args.sdString("mode", "recordOnly")
        check(mode in setOf("recordOnly", "recordAndPreview", "previewOnly"))
        val cameraMaps = (args["cameras"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(args)
        check(cameraMaps.size in 1..2) { "One or two local cameras are supported" }
        check(cameraMaps.map { it.sdString("cameraId") }.distinct().size == cameraMaps.size) {
            "Each concurrent camera must be unique"
        }
        if (cameraMaps.size == 2) {
            check(mode != "previewOnly") { "Dual mode requires recording" }
            validateConcurrentPair(cameraMaps.map { it.sdString("cameraId") }.toSet())
        }

        val previewCameraId = args.sdString(
            "previewCameraId",
            cameraMaps.first().sdString("cameraId"),
        )
        val specs = cameraMaps.mapIndexed { index, values ->
            val roleFallback = if (index == 0) "primary" else "secondary"
            SecureCaptureSpec.fromMap(
                values,
                roleFallback,
                preview = mode != "recordOnly" && values.sdString("cameraId") == previewCameraId,
                record = mode != "previewOnly",
            )
        }
        specs.forEach { spec ->
            check(spec.cameraId.isNotBlank() && cameraManager.cameraIdList.contains(spec.cameraId)) {
                "Camera ${spec.cameraId} is unavailable"
            }
            validateCameraFormat(cameraManager, spec)
        }

        configureStorage(args)
        val segmentSeconds = args.sdInt("segmentSeconds", 60, 15, 300)
        keepAdaptiveQuality = args.sdBool("adaptiveQuality", true)
        keepThermalProtection = args.sdBool("thermalProtection", true)
        val anticipated = specs.filter { it.record }.sumOf { spec ->
            val bitrate = if (spec.codec == "avc") spec.avcBitrate else spec.hevcBitrate
            bitrate.toLong() * segmentSeconds / 8L
        }
        check(evidence.storage.maintain(anticipated + SecureMediaContract.mib)) {
            "Insufficient storage for the selected cameras"
        }

        generation++
        val localGeneration = generation
        sessionId = secureId()
        state = "starting"
        error = null
        started = secureUtcNow()
        reconnectAttempts = 0
        running.set(true)

        try {
            val previewSpec = specs.firstOrNull { it.preview }
            if (previewSpec != null) {
                val registry = textureRegistry ?: error("Flutter texture registry unavailable")
                val entry = onUiThreadBlocking { registry.createSurfaceTexture() }
                textureEntry = entry
                previewSurface = onUiThreadBlocking {
                    val surfaceTexture = entry.surfaceTexture()
                    surfaceTexture.setDefaultBufferSize(previewSpec.width, previewSpec.height)
                    Surface(surfaceTexture)
                }
            }

            specs.forEach { spec ->
                val pipeline = SecureCameraPipeline(
                    spec,
                    evidence,
                    evidence.storage,
                    sessionId,
                    segmentSeconds,
                    handler,
                )
                if (spec.preview) pipeline.previewSurface = previewSurface
                pipelines.add(pipeline)
            }

            if (pipelines.size == 2 && Build.VERSION.SDK_INT >= 30) {
                val executor = Executor { command -> handler.post(command) }
                val configurations = pipelines.associate { pipeline ->
                    pipeline.spec.cameraId to SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        pipeline.outputConfigurations(),
                        executor,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) = Unit
                            override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                        },
                    )
                }
                check(cameraManager.isConcurrentSessionConfigurationSupported(configurations)) {
                    "The selected front/rear formats are not concurrently supported; choose 720p or lower"
                }
            }

            acquireWakeLock()
            openAll(localGeneration)
            armStartupTimeout(localGeneration)
            handler.postDelayed(monitorRunnable, SecureDualContract.monitorMs)
            emit("recorder", status())
        } catch (exception: Exception) {
            stopInternal(true, exception.message)
            throw exception
        }
    }

    private fun armStartupTimeout(localGeneration: Long) {
        startupTimeout?.let(handler::removeCallbacks)
        val task = Runnable {
            startupTimeout = null
            if (!running.get() || localGeneration != generation) return@Runnable
            if (state in setOf("starting", "reconnecting")) {
                scheduleRestart("Camera startup timed out", localGeneration)
            }
        }
        startupTimeout = task
        handler.postDelayed(task, SecureDualContract.startupTimeoutMs)
    }

    private fun cancelStartupTimeout() {
        startupTimeout?.let(handler::removeCallbacks)
        startupTimeout = null
    }

    @SuppressLint("MissingPermission")
    private fun openAll(localGeneration: Long) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Camera permission was revoked")
        }
        val attempt = ++openAttempt
        pendingOpen = pipelines.size
        pipelines.forEach { pipeline ->
            cameraManager.openCamera(
                pipeline.spec.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (!running.get() || localGeneration != generation || attempt != openAttempt) {
                            device.close()
                            return
                        }
                        pipeline.camera = device
                        pendingOpen--
                        if (pendingOpen == 0) configureAll(localGeneration, attempt)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (localGeneration == generation && attempt == openAttempt) {
                            scheduleRestart(
                                "${pipeline.spec.role} camera disconnected",
                                localGeneration,
                            )
                        }
                    }

                    override fun onError(device: CameraDevice, errorCode: Int) {
                        device.close()
                        if (localGeneration == generation && attempt == openAttempt) {
                            scheduleRestart(
                                "${pipeline.spec.role} camera error $errorCode",
                                localGeneration,
                            )
                        }
                    }
                },
                handler,
            )
        }
    }

    private fun configureAll(localGeneration: Long, attempt: Long) {
        check(pipelines.all { it.camera != null }) {
            "All concurrent cameras must be opened before session configuration"
        }
        pendingSessions = pipelines.size
        val executor = Executor { command -> handler.post(command) }
        pipelines.forEach { pipeline ->
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!running.get() || localGeneration != generation || attempt != openAttempt) {
                        session.close()
                        return
                    }
                    pipeline.session = session
                    try {
                        pipeline.startRepeating(cameraManager)
                        pendingSessions--
                        if (pendingSessions == 0) {
                            cancelStartupTimeout()
                            reconnectTask?.let(handler::removeCallbacks)
                            reconnectTask = null
                            reconnectAttempts = 0
                            error = null
                            state = if (pipelines.any { it.spec.record }) {
                                "recording"
                            } else {
                                "previewing"
                            }
                            if (pipelines.any { it.spec.record }) handler.post(drainRunnable)
                            emit("recorder", status())
                        }
                    } catch (exception: Exception) {
                        fail("Unable to start ${pipeline.spec.role} capture: ${exception.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (localGeneration == generation && attempt == openAttempt) {
                        fail("${pipeline.spec.role} camera rejected the selected output combination")
                    }
                }
            }
            val device = pipeline.camera ?: error("Camera is not open")
            if (Build.VERSION.SDK_INT >= 28) {
                device.createCaptureSession(
                    SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        pipeline.outputConfigurations(),
                        executor,
                        callback,
                    ),
                )
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(pipeline.outputSurfaces(), callback, handler)
            }
        }
    }

    private fun scheduleRestart(message: String, localGeneration: Long) {
        if (!running.get() || localGeneration != generation) return
        cancelStartupTimeout()
        openAttempt++
        handler.removeCallbacks(drainRunnable)
        pipelines.forEach(SecureCameraPipeline::closeSessionAndCamera)
        if (pipelines.any { !it.spec.autoReconnect } || reconnectAttempts >= 3) {
            fail(message)
            return
        }
        val delay = min(15_000L, 1_000L shl reconnectAttempts)
        reconnectAttempts++
        state = "reconnecting"
        error = message
        emit("recorder", status())
        reconnectTask?.let(handler::removeCallbacks)
        val task = Runnable {
            reconnectTask = null
            if (!running.get() || localGeneration != generation) return@Runnable
            try {
                openAll(localGeneration)
                armStartupTimeout(localGeneration)
            } catch (exception: Exception) {
                scheduleRestart(
                    "Concurrent camera reconnect failed: ${exception.message}",
                    localGeneration,
                )
            }
        }
        reconnectTask = task
        handler.postDelayed(task, delay)
    }

    private val drainRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            try {
                pipelines.forEach { pipeline ->
                    pipeline.drain(48, 0L)
                    pipeline.requestSyncFrameIfDue()
                }
                if (running.get()) handler.postDelayed(this, 5L)
            } catch (exception: Exception) {
                fail("Encoder failure: ${exception.message ?: exception.javaClass.simpleName}")
            }
        }
    }

    private fun thermalState(): String = telemetry()["thermal"]?.toString() ?: "unknown"

    private val monitorRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            try {
                renewWakeLock()
                pipelines.forEach(SecureCameraPipeline::updateMeasuredFps)
                if (pipelines.any { it.spec.record } && !evidence.storage.maintain()) {
                    fail("Storage reserve exhausted")
                    return
                }
                val thermal = thermalState()
                val storageStatus = evidence.storage.status()
                val pressure = storageStatus["pressure"]?.toString() ?: "unknown"
                if (keepThermalProtection && thermal == "critical") {
                    fail("Critical Android thermal condition")
                    return
                }
                if (keepAdaptiveQuality) {
                    pipelines.forEach { it.reduceBitrateIfNeeded(thermal, pressure) }
                }
                emit("recorder", status())
                emit("storage", storageStatus)
                emit("telemetry", telemetry())
                if (running.get()) handler.postDelayed(this, SecureDualContract.monitorMs)
            } catch (exception: Exception) {
                fail("Recorder monitor failure: ${exception.message}")
            }
        }
    }

    fun stop() {
        stopInternal(false, null)
    }

    private fun stopInternal(failed: Boolean, failureMessage: String?) {
        val wasRunning = running.getAndSet(false)
        generation++
        openAttempt++
        handler.removeCallbacks(drainRunnable)
        handler.removeCallbacks(monitorRunnable)
        reconnectTask?.let(handler::removeCallbacks)
        reconnectTask = null
        cancelStartupTimeout()
        if (wasRunning) state = "stopping"

        pipelines.forEach(SecureCameraPipeline::closeSessionAndCamera)
        val finalizationErrors = pipelines.mapNotNull(SecureCameraPipeline::stopEncoder)
        try {
            evidence.awaitIdle(45L)
        } catch (exception: Exception) {
            Log.e(SecureDualContract.logTag, "Evidence sealing did not finish", exception)
            if (!failed) finalizationErrors.plus("Evidence sealing timeout")
        }
        pipelines.clear()

        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        val entry = textureEntry
        textureEntry = null
        if (entry != null) {
            try {
                onUiThreadBlocking { entry.release() }
            } catch (exception: Exception) {
                Log.w(SecureDualContract.logTag, "Preview texture release failed", exception)
            }
        }
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        started = null
        sessionId = ""

        val finalError = when {
            failed -> failureMessage ?: error ?: "Recorder failed"
            finalizationErrors.isNotEmpty() -> finalizationErrors.joinToString("; ")
            else -> null
        }
        state = if (finalError == null) "idle" else "failed"
        error = finalError
        emit("recorder", status())
        emit("storage", evidence.storage.status())
    }

    private fun fail(message: String) {
        Log.e(SecureDualContract.logTag, message)
        error = message
        stopInternal(true, message)
        context.stopService(Intent(context, DriveRecordingService::class.java))
    }

    fun protectIncident() {
        check(state == "recording") { "No active recording" }
        pipelines.forEach(SecureCameraPipeline::protectIncident)
        pipelines.map { it.spec.role }.forEach { role ->
            evidence.storage.latestByRole(role)?.let { record ->
                evidence.storage.setProtected(record.id, true)
            }
        }
    }

    fun recordings(): List<Map<String, Any>> = evidence.storage.list().map(EvidenceRecord::map)
    fun protect(id: String, value: Boolean) = evidence.storage.setProtected(id, value)
    fun delete(id: String) = evidence.storage.delete(id)
    fun path(id: String): String = evidence.preparePlaintext(id).absolutePath
    fun evidencePackage(id: String): String = evidence.prepareEvidencePackage(id).absolutePath
    fun verifyEvidence(id: String): Map<String, Any> = evidence.verifyRecord(id)
    fun verified(id: String) = evidence.storage.setVerified(id)

    fun maintenance(args: Map<*, *>) {
        configureStorage(args)
        check(evidence.storage.maintain()) { "Storage policy cannot be satisfied" }
    }
}

internal object SecureDualRuntime {
    @Volatile
    private var instance: SecureDualEngine? = null

    @Synchronized
    fun engine(context: Context): SecureDualEngine {
        val existing = instance
        if (existing != null) return existing
        return SecureDualEngine(context.applicationContext).also { instance = it }
    }
}
