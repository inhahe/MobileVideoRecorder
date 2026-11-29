package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/**
 * The MP4 a recording writes: the picture and the sound, from two threads (the video encoder's
 * and the capture thread).
 *
 * `MediaMuxer` takes neither concurrent calls nor a track once it has started, and it can start
 * only once both tracks' formats are known; each encoder reports its format with its first output.
 * So every call here is synchronized, and samples that come before the start are held (copied)
 * until it, then written in order.
 *
 * Times: the picture's first frame is time 0; video samples are written at their timestamp minus
 * that frame's. [videoStartNanos] is when that frame was captured on `CLOCK_MONOTONIC`, the clock
 * the sound is timed on, whichever clock the camera stamped it on ([AvTiming.frameClockOffset]).
 * Sound samples come already counted from it ([AudioCapture] lays the sound against
 * [videoStartNanos]).
 *
 * @param file where the MP4 goes.
 * @param orientationHint how far players should turn the picture (`AvTiming.orientationHint`).
 */
class AvMuxer(file: File, orientationHint: Int) {

    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
        setOrientationHint(orientationHint)
    }
    private val lock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var expectAudio = true
    private var started = false
    private var finished = false
    private val held = ArrayList<Held>()

    private class Held(val video: Boolean, val data: ByteArray, val ptsUs: Long, val flags: Int)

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

    fun addVideoTrack(format: MediaFormat) = synchronized(lock) {
        check(videoTrack < 0) { "video track added twice" }
        videoTrack = muxer.addTrack(format)
        startIfReady()
    }

    fun addAudioTrack(format: MediaFormat) = synchronized(lock) {
        check(audioTrack < 0) { "audio track added twice" }
        audioTrack = muxer.addTrack(format)
        startIfReady()
    }

    /**
     * The sound will have no track after all (capture failed before any was encoded): start with
     * the picture alone rather than hold it for ever.
     */
    fun noAudio() = synchronized(lock) {
        expectAudio = false
        startIfReady()
    }

    /** Writes an encoded video sample whose `presentationTimeUs` is its camera timestamp. */
    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (finished) return
        if (videoStartNanos < 0) {
            val frameNanos = info.presentationTimeUs * 1000L
            val monotonicNow = System.nanoTime()
            val offset = AvTiming.frameClockOffset(frameNanos, monotonicNow, SystemClock.elapsedRealtimeNanos())
            pictureTimedExactly = offset != null
            firstFrameUs = info.presentationTimeUs
            videoStartNanos = if (offset != null) frameNanos - offset else monotonicNow
            lock.notifyAll()
        }
        val ptsUs = info.presentationTimeUs - firstFrameUs
        videoEndUs = maxOf(videoEndUs, ptsUs)
        write(video = true, buffer, info, ptsUs)
    }

    /** Writes an encoded sound sample whose `presentationTimeUs` already counts from the video's start. */
    fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (finished) return
        write(video = false, buffer, info, info.presentationTimeUs)
    }

    /**
     * Waits up to [timeoutMs] for the first video frame; returns its timestamp, or -1 if none came.
     */
    fun awaitVideoStart(timeoutMs: Long): Long = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (videoStartNanos < 0 && !finished) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        videoStartNanos
    }

    /**
     * Finishes the file: writes what is held (starting with whatever tracks there are, if both
     * never came), and stops the muxer, which writes the MP4's index; without it nothing in the
     * file would play. Returns whether the file holds any video. Calls after the first do nothing.
     */
    fun finish(): Boolean = synchronized(lock) {
        if (finished) return hasVideo
        finished = true
        lock.notifyAll()
        try {
            if (!started && videoTrack >= 0) {
                expectAudio = false
                startIfReady()
            }
            if (started) muxer.stop()
        } finally {
            try { muxer.release() } catch (_: Throwable) {}
        }
        return started && hasVideo
    }

    private fun write(video: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo, ptsUs: Long) {
        if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        if (ptsUs < 0) return // before time 0 (a stray early frame): nothing to place it at
        if (started) {
            val track = if (video) videoTrack else audioTrack
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val out = MediaCodec.BufferInfo().apply { set(0, info.size, ptsUs, info.flags) }
            muxer.writeSampleData(track, buffer.slice(), out)
        } else {
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val copy = ByteArray(info.size)
            buffer.get(copy)
            held.add(Held(video, copy, ptsUs, info.flags))
        }
    }

    private fun startIfReady() {
        if (started || videoTrack < 0 || (expectAudio && audioTrack < 0)) return
        muxer.start()
        started = true
        val info = MediaCodec.BufferInfo()
        for (sample in held) {
            if (!sample.video && audioTrack < 0) continue
            info.set(0, sample.data.size, sample.ptsUs, sample.flags)
            muxer.writeSampleData(if (sample.video) videoTrack else audioTrack, ByteBuffer.wrap(sample.data), info)
        }
        held.clear()
    }
}
