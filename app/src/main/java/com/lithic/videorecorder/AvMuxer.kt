package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * The MP4 a recording writes: the picture and the sound, from two threads (the video encoder's
 * and the capture thread). Every call is synchronized; what goes where, and when, is [MuxCore]'s.
 *
 * Times: the picture's first frame is time 0. [videoStartNanos] is when that frame was captured
 * on `CLOCK_MONOTONIC`, the clock the sound is timed on, whichever clock the camera stamped it on
 * ([AvTiming.frameClockOffset]). Sound samples come already counted from it ([AudioCapture] lays
 * the sound against [videoStartNanos]). Video samples go where the sound captured at the same
 * moment is ([soundClock]); until the sound is laid down, and in a take without one, at their
 * timestamp minus the first frame's.
 *
 * A take longer than one file can hold here ([fileSizeLimit]) goes on in `<name>_part2.mp4`,
 * `_part3`, ..., from a keyframe: [files] lists them.
 *
 * @param file where the MP4 goes: made by [checkWritable], written once the first samples are ready.
 * @param orientationHint how far players should turn the picture (`AvTiming.orientationHint`).
 * @param fps the picture's frame rate: the last frame lasts one frame's time.
 */
class AvMuxer(private val file: File, orientationHint: Int, fps: Int) {

    private val lock = Object()
    private val frameUs = 1_000_000L / fps
    /** The file chosen for each part number, from 0: made, or about to be. */
    private val partFiles = ArrayList<File>()
    private val core = MuxCore(
        openPart = { n -> MediaMuxerPart(partFile(n), orientationHint) },
        frameUs = frameUs,
        partLimitBytes = fileSizeLimit(file.absoluteFile.parentFile ?: file),
    )

    /** The files the take has been written to, in order: [file], then any parts after it. */
    val files: List<File> get() = synchronized(lock) { partFiles.take(core.parts) }

    /** Every file this take has made, written to or not: what a take that came to nothing leaves. */
    val madeFiles: List<File> get() = synchronized(lock) { (listOf(file) + partFiles).distinct() }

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

    /** What to subtract from a frame's timestamp, in nanoseconds, to put it on `CLOCK_MONOTONIC`. */
    private var frameOffsetNanos = 0L

    /** The last video sample's time in the file; -1 before the first. */
    private var lastVideoPtsUs = -1L

    /** The sound's timeline, which the picture is placed on; set by [AudioCapture]. */
    @Volatile
    var soundClock: SoundClock? = null

    /** The last video sample's time in the take, in microseconds: the video's length, about. */
    val videoEndUs: Long get() = synchronized(lock) { maxOf(0L, core.videoEndUs) }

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

    /**
     * Writes an encoded video sample whose `presentationTimeUs` is its camera timestamp. An encoder's
     * codec config and empty buffers aren't samples, and are passed over.
     */
    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (!isSample(info)) return
        val frameNanos = info.presentationTimeUs * 1000L
        if (videoStartNanos < 0) {
            val monotonicNow = System.nanoTime()
            val offset = AvTiming.frameClockOffset(frameNanos, monotonicNow, SystemClock.elapsedRealtimeNanos())
            pictureTimedExactly = offset != null
            // A frame on no known clock is taken as captured now.
            frameOffsetNanos = offset ?: (frameNanos - monotonicNow)
            videoStartNanos = frameNanos - frameOffsetNanos
        }
        val capturedNanos = frameNanos - frameOffsetNanos
        val mappedUs = soundClock?.fileUsAt(capturedNanos) ?: ((capturedNanos - videoStartNanos) / 1000L)
        // MediaMuxer takes a frame's time as its decoding time too, and its writer ends the track
        // as malformed at the first that goes back ("out of order frames"). The sound's timeline
        // moves by under a millisecond as its fit improves, frames are 16 ms or more apart; hold
        // the order regardless, since one step back would end the picture.
        val ptsUs = maxOf(mappedUs, lastVideoPtsUs + 1)
        lastVideoPtsUs = ptsUs
        core.writeVideo(sample(buffer, info), ptsUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
    }

    /**
     * Writes an encoded sound sample whose `presentationTimeUs` already counts from the video's
     * start. Returns whether it was a sample (an encoder's codec config and empty buffers aren't).
     */
    fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Boolean = synchronized(lock) {
        if (!isSample(info)) return false
        core.writeAudio(sample(buffer, info), info.presentationTimeUs)
        true
    }

    /**
     * Finishes the file: writes what is held, leaves out the sound past the picture's end, and
     * stops the muxer, which writes the MP4's index (without it nothing in the file would play).
     * Returns whether the file holds any video. Calls after the first do nothing.
     */
    fun finish(): Boolean = synchronized(lock) {
        try {
            core.finish()
        } finally {
            // A part that was made but couldn't be started holds nothing.
            partFiles.drop(core.parts).forEach { it.delete() }
        }
    }

    /**
     * Makes [file] now, so a folder the MP4 can't be made in fails the start of the take, not a
     * moment into it, when the first samples are ready ([MediaMuxer] makes it again then).
     */
    fun checkWritable() {
        file.absoluteFile.parentFile?.mkdirs()
        if (!file.exists() && !file.createNewFile()) throw IOException("Can't make ${file.name}")
    }

    private fun isSample(info: MediaCodec.BufferInfo) =
        info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0

    /** [buffer] narrowed to the sample [info] describes. */
    private fun sample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): ByteBuffer {
        buffer.clear()
        buffer.limit(info.offset + info.size)
        buffer.position(info.offset)
        return buffer
    }

    /**
     * File number [n] of the take (from 0): [file], then `<name>_part<n+1>.mp4`, never one that
     * exists; the same file each time [n] is asked for.
     */
    private fun partFile(n: Int): File {
        while (partFiles.size <= n) {
            val k = partFiles.size
            partFiles.add(
                if (k == 0) file
                else StorageUtil.uniqueFile(file.absoluteFile.parentFile ?: file, "${file.nameWithoutExtension}_part${k + 1}", "mp4")
            )
        }
        return partFiles[n]
    }

    companion object {
        /**
         * How large a file may grow where 4 GiB (less a byte) is the most it can hold: 90 % of it.
         * Before Android 11, MediaMuxer's writer gives a file with 32-bit offsets that limit
         * implicitly and then stops taking samples at 95 % of it (it counts such a file as
         * "streamable"), 4.08 GB; 90 % keeps the split, with its margin, before that.
         */
        private const val MAX_32BIT_FILE = ((1L shl 32) - 1) / 100 * 90

        /**
         * How large one MP4 may grow in [dir]. Before Android 11 MediaMuxer's writer used 32-bit
         * offsets, which stop a file short of 4 GiB. A removable card may be FAT32, which can't
         * hold more either; whether it is can't be read through Android's API, so files there are
         * kept under it too. Elsewhere there's no limit worth the name.
         */
        fun fileSizeLimit(dir: File): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return MAX_32BIT_FILE
            val removable = try {
                Environment.isExternalStorageRemovable(dir)
            } catch (_: IllegalArgumentException) {
                false // not on shared storage at all
            }
            return if (removable) MAX_32BIT_FILE else Long.MAX_VALUE
        }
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
