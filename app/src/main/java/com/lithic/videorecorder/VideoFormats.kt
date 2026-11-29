package com.lithic.videorecorder

import kotlin.math.roundToInt

/** A picture size in pixels, landscape as cameras and encoders count it (width ≥ height). */
data class VideoSize(val width: Int, val height: Int) {
    val pixels: Int get() = width * height

    /** "1080p (1920×1080)", "4K (3840×2160)". */
    val label: String
        get() = when (height) {
            2160 -> "4K"
            1080, 1440, 720, 480 -> "${height}p"
            else -> "${width}×$height"
        }.let { if (it.contains('×')) it else "$it ($width×$height)" }

    /** What [Settings] stores: "1920x1080". */
    val key: String get() = "${width}x$height"

    companion object {
        fun parse(key: String?): VideoSize? {
            val parts = key?.split('x') ?: return null
            if (parts.size != 2) return null
            val w = parts[0].toIntOrNull() ?: return null
            val h = parts[1].toIntOrNull() ?: return null
            return if (w > 0 && h > 0) VideoSize(w, h) else null
        }
    }
}

/**
 * The picture formats offered: which sizes and frame rates, given what a camera and the encoder
 * can each do. Pure, so the choices are unit-tested; [CameraCatalog] supplies the device's answers.
 */
object VideoFormats {

    /** 16:9 sizes offered, largest first: what a video of someone talking needs, and no more. */
    val CANDIDATE_SIZES = listOf(VideoSize(3840, 2160), VideoSize(1920, 1080), VideoSize(1280, 720))

    val DEFAULT_SIZE = VideoSize(1920, 1080)

    /** Frame rates offered, where the camera can hold them exactly. */
    val CANDIDATE_FPS = listOf(24, 25, 30, 60)

    const val DEFAULT_FPS = 30

    /** Video bitrates offered, in Mbit/s. */
    val BITRATES_MBPS = listOf(4, 8, 12, 16, 20, 30, 40, 50, 60, 80, 100)

    /**
     * Of [CANDIDATE_SIZES], those [cameraSizes] includes and [encoderSupports] accepts, largest
     * first. Never empty: if nothing qualifies (a probe failed), the camera's own largest 16:9 size
     * up to 1080p, else 720p, is offered rather than nothing.
     */
    fun sizes(cameraSizes: Collection<VideoSize>, encoderSupports: (VideoSize) -> Boolean): List<VideoSize> {
        val offered = CANDIDATE_SIZES.filter { it in cameraSizes && encoderSupports(it) }
        if (offered.isNotEmpty()) return offered
        val fallback = cameraSizes.filter { it.width * 9 == it.height * 16 && it.height <= 1080 }
            .maxByOrNull { it.pixels }
        return listOf(fallback ?: VideoSize(1280, 720))
    }

    /**
     * Of [CANDIDATE_FPS], the rates the camera can hold exactly at a size ([fixedRanges]: the fixed
     * ranges `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` lists, as their frame rate, and
     * [maxFpsAtSize], what its minimum frame duration for the stream allows) and the encoder
     * accepts ([encoderSupports]). Never empty: 30 if nothing qualifies.
     */
    fun fpsChoices(fixedRanges: Collection<Int>, maxFpsAtSize: Double, encoderSupports: (Int) -> Boolean): List<Int> {
        val offered = CANDIDATE_FPS.filter { it in fixedRanges && it <= maxFpsAtSize + 0.5 && encoderSupports(it) }
        return offered.ifEmpty { listOf(DEFAULT_FPS) }
    }

    /**
     * A bitrate for [size] at [fps] matching what phones' own camera apps use (about 17 Mbit/s for
     * 1080p at 30 fps): 0.28 bits a pixel a frame, rounded to the nearest of [BITRATES_MBPS].
     */
    fun defaultBitrateMbps(size: VideoSize, fps: Int): Int {
        val mbps = size.pixels * fps * 0.28 / 1_000_000
        return BITRATES_MBPS.minBy { kotlin.math.abs(it - mbps) }
    }

    /**
     * The preview's size for a video of [video]: of the camera's preview sizes, the largest of the
     * same shape no wider than 1920 (a preview needs no more, and a smaller one costs less), else
     * the video's own size.
     */
    fun previewSize(previewSizes: Collection<VideoSize>, video: VideoSize): VideoSize =
        previewSizes.filter { it.width * video.height == it.height * video.width && it.width <= 1920 }
            .maxByOrNull { it.pixels } ?: video

    /** "30 fps". */
    fun fpsLabel(fps: Int): String = "$fps fps"

    /** "20 Mbit/s". */
    fun bitrateLabel(mbps: Int): String = "$mbps Mbit/s"

    /** Megabytes a minute a video of [videoMbps] with sound of [audioKbps] takes (and its WAV, [wavBytesPerSecond]). */
    fun megabytesPerMinute(videoMbps: Int, audioKbps: Int, wavBytesPerSecond: Long): Int =
        ((videoMbps * 1_000_000L / 8 + audioKbps * 1000L / 8 + wavBytesPerSecond) * 60 / 1_000_000.0).roundToInt()
}
