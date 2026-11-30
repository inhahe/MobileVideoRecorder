package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface
import kotlin.concurrent.thread

/**
 * The picture's H.264 encoder. The camera draws straight into [inputSurface]; each frame keeps
 * the camera's own timestamp, which comes out as the encoded frame's `presentationTimeUs`, and a
 * thread of its own moves the encoded frames into [muxer].
 *
 * @param bitrateMbps the target bitrate, in Mbit/s.
 */
class VideoEncoder(size: VideoSize, fps: Int, bitrateMbps: Int, private val muxer: AvMuxer) {

    private val codec: MediaCodec
    val inputSurface: Surface

    /** What stopped the encoding, if it failed: the frames before it are kept. */
    @Volatile
    var failure: Throwable? = null
        private set

    /** Called on the encoder's thread when it fails, once what it encoded is in the muxer. */
    @Volatile
    var onFailed: (() -> Unit)? = null

    private var worker: Thread? = null
    @Volatile private var ending = false

    init {
        val format = AvcEncoder.format(size, fps).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000)
            // A keyframe every second: cuts and seeks in an editor land near where they are asked to.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        // The encoder whose abilities decided what Settings offers (CameraCatalog), not merely the
        // first H.264 encoder listed, which may not take this size or frame rate.
        val name = try {
            AvcEncoder.pick(size, fps)
        } catch (_: Throwable) {
            null
        }
        codec = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
        } catch (t: Throwable) {
            codec.release()
            throw t
        }
    }

    /** Asks for the next frame to be a keyframe: after a pause, nothing must lean on the frames left out. */
    fun requestKeyframe() {
        try {
            codec.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Throwable) {
            // An encoder that won't: the muxer waits for its next keyframe in any case.
        }
    }

    /** Whether [t] is the encoder's own thread, which moves its frames into the muxer. */
    fun runsOn(t: Thread): Boolean = t === worker

    fun start() {
        codec.start()
        worker = thread(name = "video-encoder") {
            try {
                drain()
            } catch (t: Throwable) {
                failure = t
                onFailed?.invoke()
            }
        }
    }

    /**
     * Ends the stream (the camera must have stopped drawing into [inputSurface]) and waits for
     * the last frames to reach the muxer. Throws what stopped the encoding, if it failed.
     */
    fun finish() {
        ending = true
        try {
            codec.signalEndOfInputStream()
        } catch (_: Throwable) {
            // Already stopped by a failure, or never started: the drain thread is ending anyway.
        }
        worker?.join(FINISH_TIMEOUT_MS)
        worker = null
        try { codec.stop() } catch (_: Throwable) {}
        try { codec.release() } catch (_: Throwable) {}
        try { inputSurface.release() } catch (_: Throwable) {}
        failure?.let { throw it }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var quietSince = 0L
        while (true) {
            val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // After the end was signalled, an encoder that never says "end of stream" (some
                    // do not, when no frame came after the signal) must not hold the stop for ever.
                    if (ending) {
                        if (quietSince == 0L) quietSince = System.currentTimeMillis()
                        else if (System.currentTimeMillis() - quietSince > EOS_GRACE_MS) return
                    }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> muxer.setVideoFormat(codec.outputFormat)
                index >= 0 -> {
                    quietSince = 0L
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) muxer.writeVideo(buffer, info)
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val EOS_GRACE_MS = 2_000L
        private const val FINISH_TIMEOUT_MS = 10_000L
    }
}

/** Which H.264 encoder records the picture: the one Android picks for its size and frame rate. */
object AvcEncoder {

    /** What the encoder is asked to take: [size] at [fps] (null: any rate), drawn on a surface. */
    fun format(size: VideoSize, fps: Int?): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (fps != null) setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        }

    /** The name of the encoder that records [size] at [fps]; null if none does. Throws if the list can't be read. */
    fun pick(size: VideoSize, fps: Int?): String? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format(size, fps))
}
