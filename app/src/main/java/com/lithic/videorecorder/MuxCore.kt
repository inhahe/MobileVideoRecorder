package com.lithic.videorecorder

import java.nio.ByteBuffer

/**
 * One MP4 file being written: [Mp4Writer] in the app, a fake in the tests. Called in this order:
 * tracks, start, samples, stop, release.
 *
 * @param F the type a track's format comes in ([Mp4Track] in the app).
 */
interface Mp4Part<F> {
    /** Adds a track of [format]; returns its index. */
    fun addTrack(format: F): Int

    fun start()

    /** Writes [data] (from its position to its limit) as one sample of [track], at [ptsUs] in this file. */
    fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean)

    /**
     * Starts finding out whether this file can grow past what FAT32 holds
     * ([CardFiles.FAT32_MAX_FILE]), in order with what is being written: [growsPastFat32] says,
     * once known. Asked of a file on a card as it nears that size.
     */
    fun startFat32Probe()

    /** What [startFat32Probe] found: null until it has, and for good if it couldn't tell. */
    val growsPastFat32: Boolean?

    /**
     * Ends the file: it is to end with its index, which makes it an ordinary MP4. That may be
     * written in the background, after the samples: [release] waits for it. Throws what is
     * already known to have gone wrong.
     */
    fun stop()

    /**
     * Waits for the file to be written (and, after [stop], ended), and lets go of it; throws what
     * went wrong writing it. Called once, last, whether or not [start] or [stop] were.
     */
    fun release()
}

/** The bytes from this buffer's position to its limit, copied; the buffer itself is left as it was. */
internal fun ByteBuffer.copyRemaining(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }

/**
 * How a take's encoded picture and sound go into its MP4 files, in the take's time (microseconds
 * from the picture's first frame), apart from the files themselves ([Mp4Part]) so it can be
 * tested without them. Not thread-safe: [AvMuxer] calls it under its lock.
 *
 * - The first file starts once the picture's format and first sample are in and the sound's first
 *   sample has come, or the sound has ended without one: a file takes no track once it has
 *   started (its header is written then), and a sound track with no samples has no place in it.
 *   Samples that come before are held, copied.
 * - The sound is written behind the picture: a sound sample waits until the picture has reached
 *   its time. So at the end, sound past the picture's last frame can be left out, and the take
 *   ends with both: the camera stops a moment before the sound does.
 * - On a card ([card]), a file nearing [partLimitBytes] ends at the next keyframe, and the take
 *   goes on in a new file from that keyframe, each file's times counting from its own start;
 *   unless the card holds big files after all (known, or found out as the first file nears the
 *   limit, [Mp4Part.startFat32Probe]): an exFAT card keeps the take in one. The sound before the
 *   keyframe's time goes to the old file, which stays open until the sound has passed it. A file
 *   ended mid-take is finished in the background ([Mp4Part.stop]), on whichever thread ended it
 *   (the sound's, often, which must not wait), and let go of by [finish].
 *
 * @param openPart opens file number `n` of the take, from 0 (a take that never starts leaves
 *   none).
 * @param frameUs one frame's length: how long the last frame lasts.
 * @param card what the take's files know of whether their removable card holds big files,
 *   shared with its WAV; null for storage that isn't one, where a file has no limit.
 * @param partLimitBytes how large one file on [card] may grow until it is known to hold big
 *   files: what FAT32 holds, less in the tests.
 */
class MuxCore<F>(
    private val openPart: (Int) -> Mp4Part<F>,
    private val frameUs: Long,
    private val card: CardAnswer?,
    partLimitBytes: Long = CardFiles.FAT32_MAX_FILE,
) {
    private class Sample(val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

    /** One file of the take, holding the take from [startUs] on. */
    private class Part<F>(val file: Mp4Part<F>, val startUs: Long, val videoTrack: Int, val audioTrack: Int) {
        /** Bytes written so far, with an allowance for each sample's share of the index. */
        var bytes = 0L

        fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
            val size = data.remaining()
            file.write(track, data, ptsUs - startUs, keyFrame)
            bytes += size + INDEX_BYTES_PER_SAMPLE
        }
    }

    private var videoFormat: F? = null
    private var audioFormat: F? = null
    /** No (more) sound sample will come: none was encoded, or the sound was given up on. */
    private var audioEnded = false
    /** Whether the files have a sound track: decided when the first one starts. */
    private var withAudio = false
    private var current: Part<F>? = null
    /** The file before the latest split, open until the sound has passed the split. */
    private var closing: Part<F>? = null
    private var splitPending = false
    /** How large one file may grow: [partLimitBytes] on a card, until it is known to hold big files ([heedCard]). */
    private var limit = if (card != null) partLimitBytes else Long.MAX_VALUE
    /** Whether the first file has been asked if the card holds big files: once a take. */
    private var probed = false
    /** The file asked, until its answer has been told to [card]: a late one is honoured too. */
    private var asked: Part<F>? = null
    private val heldVideo = ArrayDeque<Sample>()
    private var heldVideoBytes = 0L
    private val heldAudio = ArrayDeque<Sample>()
    private var finished = false
    /** What went wrong ending a file mid-take; thrown by [finish]. */
    private var partError: Throwable? = null
    /** Files ended, still to be let go of: by [finish], which waits for them to be written. */
    private val ended = ArrayList<Part<F>>()

    /**
     * Why the first file couldn't be opened: thrown again by whatever would open it, rather than
     * making a new attempt (and a new file) for every sample after.
     */
    private var openFailure: Throwable? = null

    /** The latest picture sample's time; -1 before the first. */
    var videoEndUs = -1L
        private set

    /** Whether any picture sample has come: whether the take will hold anything. */
    val hasVideo: Boolean get() = videoEndUs >= 0

    /** How many files the take has opened. */
    var parts = 0
        private set

    /**
     * True when the sound's first sample was so late that the picture went on without it: the
     * files then have no sound track, and later sound is left out.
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

    /** One encoded picture sample, at [ptsUs] in the take. */
    fun writeVideo(data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
        if (finished || ptsUs < 0) return
        videoEndUs = maxOf(videoEndUs, ptsUs)
        val p = current
        if (p == null) {
            val copy = data.copyRemaining()
            heldVideo.addLast(Sample(copy, ptsUs, keyFrame))
            heldVideoBytes += copy.size
            startIfReady()
        } else {
            // First: a yes that came since the last picture calls off a split it made due.
            if (limit != Long.MAX_VALUE) heedCard()
            if (splitPending && keyFrame && ptsUs > p.startUs) split(ptsUs)
            val c = current!!
            c.write(c.videoTrack, data, ptsUs, keyFrame)
            if (limit != Long.MAX_VALUE) nearLimit(c)
        }
        flushAudio(endUs = null)
    }

    /**
     * As [c] nears the limit. If the card isn't known ([card]), asks the first file, a little
     * before the split would be due ([PROBE_MARGIN_BYTES]), whether it holds big files. Until a
     * yes comes ([heedCard]), or with a no, splits at the next keyframe once within
     * [PART_MARGIN_BYTES]: a FAT32 card can't be risked.
     */
    private fun nearLimit(c: Part<F>) {
        if (card?.bigFiles == null && !probed && c.bytes >= limit - PROBE_MARGIN_BYTES) {
            probed = true
            asked = c
            c.file.startFat32Probe()
        }
        if (c.bytes >= limit - PART_MARGIN_BYTES) splitPending = true
    }

    /**
     * Tells [card] the asked file's answer, if it has come. Then, if the card holds big files (as
     * that file or the take's WAV found), lifts the limit and calls off a split pending, whenever
     * the yes comes: before the split, none is made; after it, the later files don't split.
     */
    private fun heedCard() {
        learnAsked()
        if (card?.bigFiles != true) return
        limit = Long.MAX_VALUE
        splitPending = false
    }

    /** Tells [card] what the asked file found, once it has. */
    private fun learnAsked() {
        val answer = asked?.file?.growsPastFat32 ?: return
        card?.learnt(answer)
        asked = null
    }

    /** One encoded sound sample, at [ptsUs] in the take. */
    fun writeAudio(data: ByteBuffer, ptsUs: Long) {
        if (finished || ptsUs < 0 || soundAbandoned) return
        if (current != null && !withAudio) return // started with the picture alone
        heldAudio.addLast(Sample(data.copyRemaining(), ptsUs, keyFrame = false))
        startIfReady()
        flushAudio(endUs = null)
    }

    /**
     * Writes what is held (starting the first file, with whatever tracks there are, if it hadn't
     * started), leaves out the sound past the picture's end, ends the files and waits for them to
     * be written. Returns whether they hold a picture; throws if one couldn't be finished. Calls
     * after the first do nothing.
     */
    fun finish(): Boolean {
        if (finished) return current != null && hasVideo
        try {
            if (current == null && videoFormat != null && heldVideo.isNotEmpty()) {
                audioEnded = true
                startIfReady()
            }
            flushAudio(endUs = videoEndUs + frameUs)
        } finally {
            finished = true
            closing?.let { endPart(it) }
            closing = null
            current?.let { endPart(it) }
            for (p in ended) {
                try { p.file.release() } catch (t: Throwable) { if (partError == null) partError = t }
            }
            ended.clear()
            // Written now, the try among it: an answer that came after the last picture is kept too.
            learnAsked()
        }
        partError?.let { throw it }
        return current != null && hasVideo
    }

    private fun startIfReady() {
        if (current != null || finished) return
        val video = videoFormat ?: return
        if (heldVideo.isEmpty()) return
        val audio = audioFormat
        withAudio = audio != null && heldAudio.isNotEmpty()
        if (!withAudio && !audioEnded) {
            // Hold the picture for the sound a while, but not for ever.
            val heldUs = heldVideo.last().ptsUs - heldVideo.first().ptsUs
            if (heldVideoBytes <= MAX_HELD_VIDEO_BYTES && heldUs <= MAX_HELD_VIDEO_US) return
            soundAbandoned = true
            audioEnded = true
        }
        if (!withAudio) heldAudio.clear()
        openFailure?.let { throw it }
        val p = try {
            open(startUs = 0L, video)
        } catch (t: Throwable) {
            openFailure = t
            throw t
        }
        current = p
        for (s in heldVideo) p.write(p.videoTrack, ByteBuffer.wrap(s.data), s.ptsUs, s.keyFrame)
        heldVideo.clear()
        heldVideoBytes = 0
    }

    /** Opens the take's next file, from [startUs] in the take. */
    private fun open(startUs: Long, video: F = videoFormat!!): Part<F> {
        val file = openPart(parts)
        try {
            val videoTrack = file.addTrack(video)
            val audioTrack = if (withAudio) file.addTrack(audioFormat!!) else -1
            file.start()
            parts++
            return Part(file, startUs, videoTrack, audioTrack)
        } catch (t: Throwable) {
            try { file.release() } catch (_: Throwable) {}
            throw t
        }
    }

    /**
     * Goes on in a new file from the keyframe at [atUs]. If the new file can't be opened, this
     * throws and the take stays in the old one (which ends it: the encoder fails).
     */
    private fun split(atUs: Long) {
        // Still waiting for the sound to pass the last split: it never will now.
        closing?.let { endPart(it) }
        closing = null
        val next = open(atUs)
        val old = current!!
        current = next
        splitPending = false
        if (withAudio) closing = old else endPart(old)
    }

    /**
     * Ends [part]'s file, without waiting for it to be written: [finish] waits, and lets go of it.
     * A failure is kept for [finish] to throw, and the take goes on.
     */
    private fun endPart(part: Part<F>) {
        try {
            part.file.stop()
        } catch (t: Throwable) {
            if (partError == null) partError = t
        }
        ended.add(part)
    }

    /**
     * Writes the held sound the picture has reached, each sample to the file holding its time.
     * With [endUs] (finishing), writes all of it before [endUs] and leaves out the rest.
     */
    private fun flushAudio(endUs: Long?) {
        val cur = current ?: return
        if (!withAudio) {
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
            val old = closing
            if (old != null && s.ptsUs < cur.startUs) {
                old.write(old.audioTrack, ByteBuffer.wrap(s.data), s.ptsUs, keyFrame = false)
                continue
            }
            if (old != null) {
                endPart(old) // the sound has passed the split
                closing = null
            }
            // Before this file's start, with the file it belonged to already ended: nowhere to go.
            if (s.ptsUs < cur.startUs) continue
            cur.write(cur.audioTrack, ByteBuffer.wrap(s.data), s.ptsUs, keyFrame = false)
        }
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

        /**
         * Room kept below a file's limit: for the index written at the end (a few MB for an
         * hour), and for the picture until the next keyframe (a second, 8 MB at 60 Mbit/s).
         */
        const val PART_MARGIN_BYTES = 64L shl 20

        /**
         * How far below a file's limit it is asked whether the card holds big files: a little
         * before [PART_MARGIN_BYTES], since asking makes the file longer for a moment, by this
         * and what is yet to be written (on exFAT, clusters taken and, on older drivers, zeros
         * written; [Mp4Writer] caps it). The answer comes after what was queued to be written
         * before it, a fragment or so as a rule; one that comes after the split is still heeded
         * by the files after it.
         */
        const val PROBE_MARGIN_BYTES = PART_MARGIN_BYTES + (16L shl 20)

        /** Each sample's share of the index, at most: its size, offset, time and sync entries. */
        private const val INDEX_BYTES_PER_SAMPLE = 32L
    }
}
