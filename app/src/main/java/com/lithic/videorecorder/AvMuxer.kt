package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaFormat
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
 * The file is written by [Mp4Writer]: fragmented as it goes, so a take cut off by a crash or a
 * dead battery still plays (all but its last seconds: see [Mp4Writer]), and an ordinary MP4 once
 * finished. A take
 * longer than one file can hold here ([fileSizeLimit]: on a card that may be FAT32) goes on in
 * `<name>_part2.mp4`, `_part3`, ..., from a keyframe: [files] lists them.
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
        openPart = { n -> Mp4Writer(partFile(n), orientationHint) },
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

    /** The take's pauses: the frames captured in one are left out, and the gap closed. */
    var pauses = Pauses()

    /** After a pause, frames are left out until a keyframe: the ones before it lean on frames not in the file. */
    private var awaitingKeyframe = false

    /** The last video sample's time in the take, in microseconds: the video's length, about. */
    val videoEndUs: Long get() = synchronized(lock) { maxOf(0L, core.videoEndUs) }

    /** Whether any video sample has been written (or held): whether the file will hold anything. */
    val hasVideo: Boolean get() = videoStartNanos >= 0

    /** Where the picture ends in the file: its last frame's time plus a frame; -1 if it has none. */
    val pictureEndUs: Long get() = synchronized(lock) { if (core.hasVideo) core.videoEndUs + frameUs else -1L }

    /** Whether the sound's first sample came so late that the video went on without sound. */
    val soundAbandoned: Boolean get() = synchronized(lock) { core.soundAbandoned }

    fun setVideoFormat(format: MediaFormat) = synchronized(lock) { core.setVideoFormat(videoTrack(format)) }

    fun setAudioFormat(format: MediaFormat) = synchronized(lock) { core.setAudioFormat(audioTrack(format)) }

    /** The H.264 track [format] (an encoder's output format) describes: its size, parameter sets and colours. */
    private fun videoTrack(format: MediaFormat): Mp4Track.Video {
        fun int(key: String): Int? = if (format.containsKey(key)) format.getInteger(key) else null
        val color = VideoColor.of(int(MediaFormat.KEY_COLOR_STANDARD), int(MediaFormat.KEY_COLOR_TRANSFER), int(MediaFormat.KEY_COLOR_RANGE))
        val nals = listOf("csd-0", "csd-1").flatMap { key -> format.getByteBuffer(key)?.let { AnnexB.nals(it.copyRemaining()) }.orEmpty() }
        val sps = nals.filter { it.isNotEmpty() && AnnexB.type(it) == 7 }
        val pps = nals.filter { it.isNotEmpty() && AnnexB.type(it) == 8 }
        check(sps.isNotEmpty() && pps.isNotEmpty()) { "the H.264 encoder gave no parameter sets" }
        return Mp4Track.Video(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT), sps, pps, frameUs, color)
    }

    /** The AAC track [format] (the encoder's output format) describes. */
    private fun audioTrack(format: MediaFormat): Mp4Track.Audio {
        val config = format.getByteBuffer("csd-0")?.copyRemaining() ?: error("the AAC encoder gave no codec config")
        val bitrate = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) format.getInteger(MediaFormat.KEY_BIT_RATE) else 0
        return Mp4Track.Audio(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), config, bitrate)
    }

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
        val mappedUs = placeOutsidePauses(capturedNanos)
        val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (mappedUs == null) {
            awaitingKeyframe = true // captured while paused
            return
        }
        if (awaitingKeyframe) {
            if (!keyFrame) return
            awaitingKeyframe = false
        }
        // The track's frames are in time order, each lasting until the next (there are no
        // B-frames), and its index holds no negative durations. The sound's timeline moves by
        // under a millisecond as its fit improves, frames are 16 ms or more apart; hold the order
        // regardless, since one step back would garble the picture there.
        val ptsUs = maxOf(mappedUs, lastVideoPtsUs + 1)
        lastVideoPtsUs = ptsUs
        core.writeVideo(sample(buffer, info), ptsUs, keyFrame)
    }

    /**
     * Where a frame captured at [capturedNanos] goes in the file, in microseconds, the pauses before
     * it taken out; null if it was captured in one. By the sound's timeline once it has started,
     * as the sound itself leaves pauses out by its frames; until then (no pause can have begun)
     * and in a take without sound, by the clock.
     */
    private fun placeOutsidePauses(capturedNanos: Long): Long? {
        val clock = soundClock
        val frame = clock?.captureFrameAt(capturedNanos)
        if (clock == null || frame == null) {
            check(pauses.isEmpty) { "a pause before the sound's clock started" }
            return (capturedNanos - videoStartNanos) / 1000L
        }
        val before = pauses.framesBefore(frame) ?: return null
        return clock.fileUsAt(capturedNanos)!! - before * 1_000_000L / clock.sampleRate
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
     * Finishes the files: writes what is held, leaves out the sound past the picture's end, and
     * ends each with its whole index, which makes it an ordinary MP4; waits until they are
     * written. Returns whether the file holds any video. Calls after the first do nothing.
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
     * moment into it, when the first samples are ready ([Mp4Writer] starts it afresh then).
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
        /** The most a FAT32 file holds: 4 GiB less a byte. */
        private const val MAX_FAT32_FILE = (1L shl 32) - 1

        /**
         * How large one MP4 may grow in [dir]. [Mp4Writer] has 64-bit offsets, so only the file
         * system limits it: a removable card may be FAT32, whose files stop short of 4 GiB (and
         * whether it is can't be read through Android's API). Elsewhere there's no limit worth
         * the name.
         */
        fun fileSizeLimit(dir: File): Long = if (SaveFolders.onRemovableStorage(dir)) MAX_FAT32_FILE else Long.MAX_VALUE
    }
}
