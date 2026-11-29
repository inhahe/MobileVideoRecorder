package com.lithic.videorecorder

import java.nio.ByteBuffer

/**
 * One MP4 file being written: `MediaMuxer` in the app ([AvMuxer]), a fake in the tests. Called in
 * the order `MediaMuxer` takes: tracks, start, samples, stop, release.
 *
 * @param F the type a track's format comes in (`MediaFormat` in the app).
 */
interface Mp4Part<F> {
    /** Adds a track of [format]; returns its index. */
    fun addTrack(format: F): Int

    fun start()

    /** Writes [data] (from its position to its limit) as one sample of [track], at [ptsUs] in the file. */
    fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean)

    /** Ends the file, writing its index (without which nothing in it plays); throws if it can't. */
    fun stop()

    fun release()
}

/**
 * How a take's encoded picture and sound go into the MP4, in file time (microseconds from the
 * picture's first frame), apart from `MediaMuxer` so it can be tested on the JVM. Not thread-safe:
 * [AvMuxer] calls it under its lock.
 *
 * - The file starts once the picture's format and first sample are in and the sound's first
 *   sample has come, or the sound has ended without one: `MediaMuxer` takes no track once it has
 *   started, and before Android 11 it refuses to finish a file with a track that has no samples,
 *   leaving none of it playable. Samples that come before are held, copied.
 * - The sound is written behind the picture: a sound sample waits until the picture has reached
 *   its time. So at the end, sound past the picture's last frame can be left out, and the file
 *   ends with both: the camera stops a moment before the sound does.
 *
 * @param openPart opens the file (`MediaMuxer` creates it then: a take that never starts leaves none).
 * @param frameUs one frame's length: how long the last frame lasts.
 */
class MuxCore<F>(
    private val openPart: () -> Mp4Part<F>,
    private val frameUs: Long,
) {
    private class Sample(val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

    private var videoFormat: F? = null
    private var audioFormat: F? = null
    /** No sound sample will come (none was encoded, or the sound was given up on). */
    private var audioEnded = false
    private var part: Mp4Part<F>? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private val heldVideo = ArrayDeque<Sample>()
    private var heldVideoBytes = 0L
    private val heldAudio = ArrayDeque<Sample>()
    private var finished = false

    /** The latest picture sample's time; -1 before the first. */
    var videoEndUs = -1L
        private set

    /** Whether any picture sample has come: whether the file will hold anything. */
    val hasVideo: Boolean get() = videoEndUs >= 0

    /**
     * True when the sound's first sample was so late that the picture went on without it: the
     * file then has no sound track, and later sound is left out.
     */
    var soundAbandoned = false
        private set

    fun setVideoFormat(format: F) {
        check(videoFormat == null) { "video format given twice" }
        videoFormat = format
        startIfReady()
    }

    fun setAudioFormat(format: F) {
        check(audioFormat == null) { "audio format given twice" }
        audioFormat = format
    }

    /** No (more) sound will come: start with the picture alone rather than wait for it. */
    fun noAudio() {
        audioEnded = true
        startIfReady()
    }

    /** One encoded picture sample, at [ptsUs] in the file. */
    fun writeVideo(data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
        if (finished || ptsUs < 0) return
        videoEndUs = maxOf(videoEndUs, ptsUs)
        val p = part
        if (p == null) {
            val copy = copyOf(data)
            heldVideo.addLast(Sample(copy, ptsUs, keyFrame))
            heldVideoBytes += copy.size
            startIfReady()
        } else {
            p.write(videoTrack, data, ptsUs, keyFrame)
        }
        flushAudio(endUs = null)
    }

    /** One encoded sound sample, at [ptsUs] in the file. */
    fun writeAudio(data: ByteBuffer, ptsUs: Long) {
        if (finished || ptsUs < 0 || soundAbandoned) return
        if (part != null && audioTrack < 0) return // started with the picture alone
        heldAudio.addLast(Sample(copyOf(data), ptsUs, keyFrame = false))
        startIfReady()
        flushAudio(endUs = null)
    }

    /**
     * Writes what is held (starting the file, with whatever tracks there are, if it hadn't
     * started), leaves out the sound past the picture's end, and ends the file. Returns whether
     * the file holds a picture; throws if it couldn't be finished. Calls after the first do nothing.
     */
    fun finish(): Boolean {
        if (finished) return part != null && hasVideo
        try {
            if (part == null && videoFormat != null && heldVideo.isNotEmpty()) {
                audioEnded = true
                startIfReady()
            }
            flushAudio(endUs = videoEndUs + frameUs)
        } finally {
            finished = true
            part?.let { p ->
                try {
                    p.stop()
                } finally {
                    p.release()
                }
            }
        }
        return part != null && hasVideo
    }

    private fun startIfReady() {
        if (part != null || finished) return
        val video = videoFormat ?: return
        if (heldVideo.isEmpty()) return
        val audio = audioFormat
        val withAudio = audio != null && heldAudio.isNotEmpty()
        if (!withAudio && !audioEnded) {
            // Hold the picture for the sound a while, but not for ever.
            val heldUs = heldVideo.last().ptsUs - heldVideo.first().ptsUs
            if (heldVideoBytes <= MAX_HELD_VIDEO_BYTES && heldUs <= MAX_HELD_VIDEO_US) return
            soundAbandoned = true
            audioEnded = true
        }
        if (!withAudio) heldAudio.clear()
        val p = openPart()
        try {
            videoTrack = p.addTrack(video)
            audioTrack = if (withAudio) p.addTrack(audio!!) else -1
            p.start()
        } catch (t: Throwable) {
            try { p.release() } catch (_: Throwable) {}
            throw t
        }
        part = p
        for (s in heldVideo) p.write(videoTrack, ByteBuffer.wrap(s.data), s.ptsUs, s.keyFrame)
        heldVideo.clear()
        heldVideoBytes = 0
    }

    /**
     * Writes the held sound the picture has reached. With [endUs] (finishing), writes all of it
     * before [endUs] and leaves out the rest.
     */
    private fun flushAudio(endUs: Long?) {
        val p = part ?: return
        if (audioTrack < 0) {
            heldAudio.clear()
            return
        }
        while (heldAudio.isNotEmpty()) {
            val s = heldAudio.first()
            if (endUs != null) {
                if (s.ptsUs >= endUs) {
                    heldAudio.clear()
                    return
                }
            } else if (s.ptsUs > videoEndUs && heldAudio.last().ptsUs - videoEndUs <= MAX_AUDIO_LEAD_US) {
                return
            }
            heldAudio.removeFirst()
            p.write(audioTrack, ByteBuffer.wrap(s.data), s.ptsUs, keyFrame = false)
        }
    }

    private fun copyOf(data: ByteBuffer): ByteArray {
        val copy = ByteArray(data.remaining())
        data.duplicate().get(copy)
        return copy
    }

    companion object {
        /** The picture held for the sound's first sample, at most: then it starts without sound. */
        private const val MAX_HELD_VIDEO_US = 10_000_000L
        private const val MAX_HELD_VIDEO_BYTES = 48L shl 20

        /**
         * How far the sound may get ahead of the picture before it is written anyway: the picture
         * has stalled (and the take will end), and memory is better spent elsewhere.
         */
        private const val MAX_AUDIO_LEAD_US = 30_000_000L
    }
}
