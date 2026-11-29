package com.lithic.videorecorder

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * One camera and what it can record, from its characteristics: the sizes and frame rates offered
 * (those the H.264 encoder takes too), its preview size, and the clock its frame timestamps are on.
 */
class CameraInfo(
    val id: String,
    /** `CameraCharacteristics.LENS_FACING_*`. */
    val facing: Int,
    /** How far the sensor's picture is turned from the phone's natural orientation. */
    val sensorOrientation: Int,
    /**
     * Whether its frame timestamps count `SystemClock.elapsedRealtimeNanos` (`CLOCK_BOOTTIME`).
     * Otherwise they are on the monotonic clock (`System.nanoTime`), as cameras that say
     * "unknown" use in practice; [AudioCapture] times the sound on the same one.
     */
    val realtimeTimestamps: Boolean,
    /** Sizes offered, largest first: those the camera streams and the encoder takes. */
    val videoSizes: List<VideoSize>,
    val stabilizationAvailable: Boolean,
    /** Whether it focuses continuously for video (else focus is left to the camera's default). */
    val continuousVideoFocus: Boolean,
    private val fixedFps: Set<Int>,
    private val maxFpsAt: (VideoSize) -> Double,
    private val previewSizes: List<VideoSize>,
) {
    val frontFacing: Boolean get() = facing == CameraCharacteristics.LENS_FACING_FRONT

    /** Frame rates offered at [size]. */
    fun fpsChoices(size: VideoSize): List<Int> =
        VideoFormats.fpsChoices(fixedFps, maxFpsAt(size)) { CameraCatalog.encoderSupports(size, it) }

    fun previewSize(video: VideoSize): VideoSize = VideoFormats.previewSize(previewSizes, video)

    /** [wanted] if offered, else the offered size nearest it in pixels. */
    fun snapSize(wanted: VideoSize): VideoSize =
        videoSizes.firstOrNull { it == wanted } ?: videoSizes.minBy { kotlin.math.abs(it.pixels - wanted.pixels) }

    /** [wanted] if offered at [size], else the offered rate nearest it. */
    fun snapFps(size: VideoSize, wanted: Int): Int {
        val choices = fpsChoices(size)
        return choices.firstOrNull { it == wanted } ?: choices.minBy { kotlin.math.abs(it - wanted) }
    }
}

object CameraCatalog {

    private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    /** The H.264 encoders' capabilities, read once. */
    private val avcCapabilities: List<MediaCodecInfo.VideoCapabilities> by lazy {
        try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(AVC, ignoreCase = true) } }
                .mapNotNull { info -> runCatching { info.getCapabilitiesForType(AVC).videoCapabilities }.getOrNull() }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Whether some H.264 encoder records [size] (at [fps], when given). Permissive if the probe fails. */
    fun encoderSupports(size: VideoSize, fps: Int? = null): Boolean {
        val caps = avcCapabilities
        if (caps.isEmpty()) return true
        return caps.any {
            try {
                if (fps == null) it.isSizeSupported(size.width, size.height)
                else it.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
            } catch (_: Throwable) {
                true
            }
        }
    }

    /** The first camera facing [facing] (`LENS_FACING_*`), else the first camera there is; null if none. */
    fun forFacing(context: Context, facing: Int): CameraInfo? {
        val all = cameras(context)
        return all.firstOrNull { it.facing == facing } ?: all.firstOrNull()
    }

    /** Whether there is a camera facing the other way from [facing]. */
    fun hasOther(context: Context, facing: Int): Boolean = cameras(context).any { it.facing != facing }

    private var cached: List<CameraInfo>? = null

    /** The cameras that can record video, in the platform's order (the main back one first, usually). */
    @Synchronized
    fun cameras(context: Context): List<CameraInfo> {
        cached?.let { return it }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val result = manager.cameraIdList.mapNotNull { id ->
            try {
                describe(id, manager.getCameraCharacteristics(id))
            } catch (_: Throwable) {
                null
            }
        }
        cached = result
        return result
    }

    private fun describe(id: String, chars: CameraCharacteristics): CameraInfo? {
        val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return null
        val facing = chars[CameraCharacteristics.LENS_FACING] ?: return null
        if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return null
        val codecSizes = map.getOutputSizes(MediaCodec::class.java)?.map { VideoSize(it.width, it.height) } ?: return null
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.map { VideoSize(it.width, it.height) }.orEmpty()
        val fixed = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
            ?.filter { it.lower == it.upper }?.map { it.upper }?.toSet().orEmpty()
        val stabilization = chars[CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]
            ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
        val afModes = chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
        return CameraInfo(
            id = id,
            facing = facing,
            sensorOrientation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
            realtimeTimestamps = chars[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            videoSizes = VideoFormats.sizes(codecSizes) { encoderSupports(it) },
            stabilizationAvailable = stabilization,
            continuousVideoFocus = afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true,
            fixedFps = fixed,
            maxFpsAt = { size ->
                val nanos = try {
                    map.getOutputMinFrameDuration(MediaCodec::class.java, android.util.Size(size.width, size.height))
                } catch (_: Throwable) {
                    0L
                }
                if (nanos <= 0) Double.MAX_VALUE else 1e9 / nanos
            },
            previewSizes = previewSizes,
        )
    }
}

/** What a recording's picture will be: a camera, its size, frame rate and bitrate. */
data class PictureFormat(val camera: CameraInfo, val size: VideoSize, val fps: Int, val bitrateMbps: Int) {
    companion object {
        /** The format [settings] ask for, snapped to what the camera facing their way can record. */
        fun resolve(context: Context, settings: Settings): PictureFormat? {
            val camera = CameraCatalog.forFacing(context, settings.lensFacing) ?: return null
            val size = camera.snapSize(settings.videoSize)
            val fps = camera.snapFps(size, settings.fps)
            return PictureFormat(camera, size, fps, settings.effectiveVideoBitrateMbps(size, fps))
        }
    }
}
