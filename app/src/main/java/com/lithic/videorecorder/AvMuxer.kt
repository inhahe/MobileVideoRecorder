package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/**
 * The MP4 a recording writes: the picture and the sound, from two threads (the video encoder's
 * and the capture thread). Every call is synchronized; what goes where, and when, is [MuxCore]'s.
 *
 * Times: the picture's first frame is time 0; video samples are written at their timestamp minus
 * that frame's. [videoStartNanos] is when that frame was captured on `CLOCK_MONOTONIC`, the clock
 * the sound is timed on, whichever clock the camera stamped it on ([AvTiming.frameClockOffset]).
 * Sound samples come already counted from it ([AudioCapture] lays the sound against
 * [videoStartNanos]).
 *
 * @param file where the MP4 goes; created when the first samples are ready to be written.
 * @param orientationHint how far players should turn the picture (`AvTiming.orientationHint`).
 * @param fps the picture's frame rate: the last frame lasts one frame's time.
 */
class AvMuxer(file: File, orientationHint: Int, fps: Int) {

    private val lock = Object()
    private val frameUs = 1_000_000L / fps
    private val core = MuxCore(openPart = { MediaMuxerPart(file, orientationHint) }, frameUs = frameUs)

    /**
     * When the first video frame was captured, on `CLOCK_MONOTONIC` (`System.nanoTime`), in
     * nanoseconds; -1 until it has been written.
     */
    @Volatile
    var videoStartNanos: Long = -1L
        private set

    /**
     * False when the first frame's timestamp was on no clock known here, so [videoStartNanos] is
     * when it came out of the encoder instead: later than its capture by the encoder's delay.
     */
    @Volatile
    var pictureTimedExactly = true
        private set

    /** The first video frame's own timestamp, in microseconds: the file's time 0. */
    private var firstFrameUs = 0L

    /** The last video sample's time in the file, in microseconds: the video's length, about. */
    @Volatile
    var videoEndUs: Long = 0L
        private set

    /** Whether any video sample has been written (or held): whether the file will hold anything. */
    val hasVideo: Boolean get() = videoStartNanos >= 0

    /** Where the picture ends in the file: its last frame's time plus a frame; -1 if it has none. */
    val pictureEndUs: Long get() = synchronized(lock) { if (core.hasVideo) core.videoEndUs + frameUs else -1L }

    /** Whether the sound's first sample came so late that the video went on without sound. */
    val soundAbandoned: Boolean get() = synchronized(lock) { core.soundAbandoned }

    fun setVideoFormat(format: MediaFormat) = synchronized(lock) { core.setVideoFormat(format) }

    fun setAudioFormat(format: MediaFormat) = synchronized(lock) { core.setAudioFormat(format) }

    /** The sound will have no samples after all: start with the picture alone rather than wait. */
    fun noAudio() = synchronized(lock) { core.noAudio() }

    /** Writes an encoded video sample whose `presentationTimeUs` is its camera timestamp. */
    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (!isSample(info)) return
        if (videoStartNanos < 0) {
            val frameNanos = info.presentationTimeUs * 1000L
            val monotonicNow = System.nanoTime()
            val offset = AvTiming.frameClockOffset(frameNanos, monotonicNow, SystemClock.elapsedRealtimeNanos())
            pictureTimedExactly = offset != null
            firstFrameUs = info.presentationTimeUs
            videoStartNanos = if (offset != null) frameNanos - offset else monotonicNow
        }
        val ptsUs = info.presentationTimeUs - firstFrameUs
        videoEndUs = maxOf(videoEndUs, ptsUs)
        core.writeVideo(sample(buffer, info), ptsUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
    }

    /** Writes an encoded sound sample whose `presentationTimeUs` already counts from the video's start. */
    fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (isSample(info)) core.writeAudio(sample(buffer, info), info.presentationTimeUs)
    }

    /**
     * Finishes the file: writes what is held, leaves out the sound past the picture's end, and
     * stops the muxer, which writes the MP4's index (without it nothing in the file would play).
     * Returns whether the file holds any video. Calls after the first do nothing.
     */
    fun finish(): Boolean = synchronized(lock) { core.finish() }

    private fun isSample(info: MediaCodec.BufferInfo) =
        info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0

    /** [buffer] narrowed to the sample [info] describes. */
    private fun sample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): ByteBuffer {
        buffer.clear()
        buffer.limit(info.offset + info.size)
        buffer.position(info.offset)
        return buffer
    }
}

/** One MP4 written by `MediaMuxer`. */
private class MediaMuxerPart(file: File, orientationHint: Int) : Mp4Part<MediaFormat> {
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
        setOrientationHint(orientationHint)
    }
    private val info = MediaCodec.BufferInfo()

    override fun addTrack(format: MediaFormat): Int = muxer.addTrack(format)

    override fun start() = muxer.start()

    override fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
        // MediaMuxer reads the sample at info.offset from the buffer's start, not its position.
        info.set(data.position(), data.remaining(), ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        muxer.writeSampleData(track, data, info)
    }

    override fun stop() = muxer.stop()

    override fun release() = muxer.release()
}
