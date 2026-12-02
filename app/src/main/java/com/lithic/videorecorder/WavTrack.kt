package com.lithic.videorecorder

import java.io.IOException
import kotlin.math.min

/** One WAV file being written: [WavPcmEncoder] in the app, a fake in the tests. */
interface WavPart {
    /** Appends [length] bytes of [data] from [offset]: whole frames. */
    fun write(data: ByteArray, offset: Int, length: Int)

    /** Cuts what was written to its first [frames] frames, if it is longer. */
    fun truncate(frames: Long)

    /** Whether the file can grow past what FAT32 holds ([WavPcmEncoder.canGrowPastFat32]); null if that can't be told. */
    fun canGrowPastFat32(): Boolean?

    /** Writes the sizes into the header and closes the file. */
    fun finish()

    /** Closes and deletes the file. */
    fun abort()
}

/**
 * A take's WAV: the same sound as its AAC track, from the same frame to the same end.
 *
 * Past 4 GiB (six hours of 48 kHz stereo) a WAV is RF64 ([WavPcmEncoder]), so a part can be as
 * long as the take; but on a card that may be FAT32, which holds no file of 4 GiB, a longer take
 * goes on in a new part ([partBytes]) if the card is FAT32: what the take knows of it ([card]),
 * else what the first part finds as it is about to be full ([WavPart.canGrowPastFat32], told to
 * [card]); an exFAT card keeps the take in one file. A card believed to hold big files that
 * refuses a part past FAT32's size after all is taken back to parts ([CardAnswer.refutedBy]).
 *
 * The writing is done on a thread of its own ([WriteQueue]): the sound handed over is copied and
 * written after what came before, so that the card's stalls (a part finished and the next made,
 * the writeback of a close through Android's storage layer, a busy card) never hold up the
 * capture thread, whose input holds a second. Nor does a stall longer than [maxQueuedBytes]
 * covers: the sound handed over meanwhile is let go, and once the card has caught up, as much
 * silence goes in its place ([silencedFrames]), keeping the WAV in step with the video, whose
 * own sound is whole. And since the WAV is a copy of the sound, not the video's own, a write
 * that fails (the card removed, say) ends the WAV, keeping what it got, and not the take:
 * [error] says why.
 *
 * @param open opens part number `n` of the WAV, from 0, making its file.
 * @param frameBytes the bytes of one frame (all channels).
 * @param card what the take's files know of their removable card, shared with its MP4; null for
 *   storage that isn't one, where the WAV is one file.
 * @param partBytes the most sound one part on [card] may hold, in bytes, until it is known to
 *   hold big files: [FAT32_PART_BYTES], less in the tests.
 * @param maxQueuedBytes how much sound may wait to be written, past which what [write] is handed
 *   is let go, for silence later: some seconds of it, a stall longer than the card's usual, and
 *   no more than memory can spare.
 */
class WavTrack(
    private val open: (Int) -> WavPart,
    private val frameBytes: Int,
    private val card: CardAnswer?,
    partBytes: Long = FAT32_PART_BYTES,
    maxQueuedBytes: Long,
) {
    /** The most frames a part on a card may hold until the card is known to hold big files. */
    private val cardPartFrames = partBytes / frameBytes
    private var partFrames = if (card != null) cardPartFrames else Long.MAX_VALUE
    private var current: WavPart? = null
    private var framesInPart = 0L

    init {
        // A part that can't hold a frame would never be written to: a new one for ever.
        require(cardPartFrames > 0) { "A part of $partBytes bytes holds no frame of $frameBytes" }
    }

    /** The writing, after [start]: every part's file is written, finished and made there. */
    private val disk = WriteQueue("wav-writer", maxQueuedBytes)

    /** How many parts have been opened. Read once [finish]ed. */
    var parts = 0
        private set

    /** Frames written so far, over all parts. Read once [finish]ed. */
    var frames = 0L
        private set

    /** What ended the WAV before the take's end, if anything did. */
    @Volatile
    var error: Throwable? = null
        private set

    /**
     * Frames of silence written in place of sound let go while the card fell behind ([write]).
     * Read once [finish]ed.
     */
    var silencedFrames = 0L
        private set

    /** Frames let go since the last that were taken, owed as silence. On the thread that [write]s. */
    private var behind = 0L

    /**
     * Opens the first part; throws if it can't be made, which fails the take's start, and then
     * the writing has ended: the track holds nothing to let go of.
     */
    fun start() {
        try {
            current = open(0)
        } catch (t: Throwable) {
            release()
            throw t
        }
        parts = 1
    }

    /**
     * Hands over [length] bytes of [data] from [offset] (whole frames), copied, to be written after
     * what came before, going on in a new part when one is full. Never waits: with [maxQueuedBytes]
     * waiting already, the sound is let go, and made up with as much silence before the next
     * that is taken. Never throws: what goes wrong ends the WAV ([error]).
     */
    fun write(data: ByteArray, offset: Int, length: Int) {
        if (error != null) return
        val sound = data.copyOfRange(offset, offset + length)
        val owed = behind
        try {
            if (disk.offer(length.toLong()) { writeSilence(owed); writeNow(sound, 0, length) }) behind = 0
            else behind += length / frameBytes
        } catch (t: Throwable) {
            if (error == null) error = t
        }
    }

    /** [count] frames of silence, on the writing's thread: what was let go, where it would have gone. */
    private fun writeSilence(count: Long) {
        if (count == 0L) return
        val chunkFrames = minOf(count, SILENCE_CHUNK_BYTES / frameBytes)
        val zeros = ByteArray((chunkFrames * frameBytes).toInt())
        val before = frames
        var left = count
        while (left > 0 && current != null) {
            val n = minOf(left, chunkFrames)
            writeNow(zeros, 0, (n * frameBytes).toInt())
            left -= n
        }
        silencedFrames += frames - before // what got written, should the WAV have ended meanwhile
    }

    /** [write], on the writing's thread. */
    private fun writeNow(data: ByteArray, offset: Int, length: Int) {
        var off = offset
        var left = (length / frameBytes).toLong()
        while (left > 0) {
            val part = current ?: return
            try {
                if (framesInPart >= partFrames) {
                    // Tried, unless the card is known not to hold big files: a yes believed (its
                    // mount, a memory, the MP4's try) is confirmed too, at a few bytes' growth,
                    // since a storage layer that caches writes may refuse them only at their close.
                    // A try that can't tell leaves what was known: a yes stands; else this splits,
                    // as on FAT32, and the next part's end tries again.
                    val onCard = checkNotNull(card) // a part has a limit only on a card
                    if (onCard.bigFiles != false) {
                        val found = part.canGrowPastFat32()
                        if (found != null) onCard.found(found) else onCard.couldNotTell("a full WAV part's try: the card too full for it, or failing")
                    }
                    if (onCard.bigFiles == true) {
                        // Not FAT32 after all: one file, RF64 past 4 GiB.
                        partFrames = Long.MAX_VALUE
                        continue
                    }
                    // Let go of first: a part that fails to finish has closed its file.
                    current = null
                    part.finish()
                    current = open(parts)
                    parts++
                    framesInPart = 0
                    continue
                }
                val n = min(left, partFrames - framesInPart)
                val bytes = (n * frameBytes).toInt()
                part.write(data, off, bytes)
                framesInPart += n
                frames += n
                off += bytes
                left -= n
            } catch (t: Throwable) {
                // A card believed to hold big files, refusing a part past FAT32's size: it
                // doesn't after all. Parts again, from this one's last frame that fitted.
                if (t is IOException && card?.refutedBy(t) == true) {
                    partFrames = cardPartFrames
                    continue
                }
                fail(t)
            }
        }
    }

    /**
     * Ends the WAV [endFrames] frames from its start (negative: wherever it got to). A part
     * opened after that point is deleted; one ended before it isn't cut (a split comes once in
     * hours, so only in the last seconds of such a take). A WAV that got no sound at all is
     * deleted. Waits for what was handed over to be written first, and silence for what was let
     * go at the end, the card still behind. Throws if the last part can't be finished.
     */
    fun finish(endFrames: Long) {
        if (behind > 0 && error == null) {
            val owed = behind
            behind = 0
            // What fails is the writing's, which await() throws.
            runCatching { disk.submit(0L) { writeSilence(owed) } }
        }
        disk.finish()
        try {
            disk.await()
        } catch (t: Throwable) {
            if (error == null) error = t // the writing itself gave out (memory): what it got is kept
        }
        val part = current ?: return
        current = null
        if (frames == 0L) {
            part.abort()
            return
        }
        val partStart = frames - framesInPart
        when {
            endFrames < 0 -> part.finish()
            endFrames <= partStart && parts > 1 -> part.abort()
            else -> {
                try {
                    part.truncate((endFrames - partStart).coerceAtLeast(0))
                } catch (t: Throwable) {
                    // Still finished, a little long: its header true to what it holds, its file closed.
                    runCatching { part.finish() }.exceptionOrNull()?.let(t::addSuppressed)
                    throw t
                }
                part.finish()
            }
        }
    }

    /**
     * Lets go of the WAV unfinished (its [start] failed, or the take ended without [finish]): the
     * writing ends, and the part being written goes. After [finish], it does nothing.
     */
    fun release() {
        disk.finish()
        runCatching { disk.await() }
        val part = current ?: return
        current = null
        runCatching { part.abort() }
    }

    /** Ends the WAV at [t]: the part keeps what it got, or goes if it got nothing. */
    private fun fail(t: Throwable) {
        error = t
        val part = current ?: return
        current = null
        try {
            if (framesInPart == 0L) part.abort() else part.finish()
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** The most sound a part on FAT32 holds: the file, header and all, under 4 GiB. */
        const val FAT32_PART_BYTES = CardFiles.FAT32_MAX_FILE - WavPcmEncoder.HEADER_BYTES

        /** How many seconds of sound may wait to be written ([maxQueuedBytes]). */
        const val QUEUED_SECONDS = 15

        /** The most silence written at once in place of sound let go: a buffer of zeros, reused. */
        private const val SILENCE_CHUNK_BYTES = 64L shl 10
    }
}
