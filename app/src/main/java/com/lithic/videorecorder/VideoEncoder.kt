package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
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
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // A keyframe every second: cuts and seeks in an editor land near where they are asked to.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
        } catch (t: Throwable) {
            codec.release()
            throw t
        }
    }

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
                    if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeVideo(buffer, info)
                    }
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
