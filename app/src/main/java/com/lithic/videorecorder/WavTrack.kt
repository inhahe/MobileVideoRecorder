package com.lithic.videorecorder

import kotlin.concurrent.thread
import kotlin.math.min

/** One WAV file being written: [WavPcmEncoder] in the app, a fake in the tests. */
interface WavPart {
    /** Appends [length] bytes of [data] from [offset]: whole frames. */
    fun write(data: ByteArray, offset: Int, length: Int)

    /** Cuts what was written to its first [frames] frames, if it is longer. */
    fun truncate(frames: Long)

    /** Whether the file can grow past what FAT32 holds ([WavPcmEncoder.canGrowPastFat32]). */
    fun canGrowPastFat32(): Boolean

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
 * goes on in a new part ([partBytes]) if the card turns out to be FAT32: it is tried as the first
 * part is about to be full ([WavPart.canGrowPastFat32]), and an exFAT card keeps the take in one
 * file. A full part is finished on a thread of its own: its header and its closing can wait on
 * the card, which the capture thread must not. And since the WAV is a copy of the sound, not the
 * video's own, a write that fails (the card removed, say) ends the WAV, keeping what it got, and
 * not the take: [error] says why.
 *
 * @param open opens part number `n` of the WAV, from 0, making its file.
 * @param frameBytes the bytes of one frame (all channels).
 * @param partBytes the most sound one part may hold, in bytes: [FAT32_PART_BYTES] on a card that
 *   may be FAT32, else no limit.
 */
class WavTrack(
    private val open: (Int) -> WavPart,
    private val frameBytes: Int,
    partBytes: Long = Long.MAX_VALUE,
) {
    private var partFrames = partBytes / frameBytes
    private var current: WavPart? = null
    private var framesInPart = 0L

    /** Whether the card has been tried ([WavPart.canGrowPastFat32]): once a take. */
    private var tried = false

    /** The full part being finished, on a thread of its own; what went wrong finishing one. */
    private var finishing: Thread? = null
    @Volatile private var finishError: Throwable? = null

    /** How many parts have been opened. */
    var parts = 0
        private set

    /** Frames written so far, over all parts. */
    var frames = 0L
        private set

    /** What ended the WAV before the take's end, if anything did. */
    var error: Throwable? = null
        private set

    /** Opens the first part; throws if it can't be made, which fails the take's start. */
    fun start() {
        current = open(0)
        parts = 1
    }

    /** Appends [length] bytes of [data] from [offset] (whole frames), going on in a new part when one is full. */
    fun write(data: ByteArray, offset: Int, length: Int) {
        var off = offset
        var left = (length / frameBytes).toLong()
        while (left > 0) {
            val part = current ?: return
            try {
                finishError?.let { throw it }
                if (framesInPart >= partFrames) {
                    if (!tried) {
                        tried = true
                        if (part.canGrowPastFat32()) {
                            // Not FAT32 after all: one file, RF64 past 4 GiB.
                            partFrames = Long.MAX_VALUE
                            continue
                        }
                    }
                    awaitFinishing() // the one before: hours ago
                    // Started before the part is let go of: if no thread can be had, fail()
                    // still has it to finish.
                    finishing = thread(name = "wav-part-finish", isDaemon = true) {
                        try {
                            part.finish()
                        } catch (t: Throwable) {
                            finishError = t
                        }
                    }
                    current = null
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
                fail(t)
            }
        }
    }

    /**
     * Ends the WAV [endFrames] frames from its start (negative: wherever it got to). A part
     * opened after that point is deleted; one ended before it isn't cut (a split comes once in
     * hours, so only in the last seconds of such a take). A WAV that got no sound at all is
     * deleted. Throws if the last part can't be finished.
     */
    fun finish(endFrames: Long) {
        val part = current ?: return awaitFinishingQuietly()
        current = null
        try {
            if (frames == 0L) {
                part.abort()
                return
            }
            val partStart = frames - framesInPart
            when {
                endFrames < 0 -> part.finish()
                endFrames <= partStart && parts > 1 -> part.abort()
                else -> {
                    part.truncate((endFrames - partStart).coerceAtLeast(0))
                    part.finish()
                }
            }
        } finally {
            awaitFinishingQuietly()
        }
    }

    /** Waits for the full part being finished, if one is; throws what went wrong finishing it. */
    private fun awaitFinishing() {
        finishing?.join()
        finishing = null
        finishError?.let { throw it }
    }

    /** Waits for the full part being finished; what went wrong ends the WAV early ([error]). */
    private fun awaitFinishingQuietly() {
        finishing?.join()
        finishing = null
        finishError?.let { if (error == null) error = it }
    }

    /** Ends the WAV at [t]: the part keeps what it got, or goes if it got nothing. */
    private fun fail(t: Throwable) {
        error = t
        finishing?.join()
        finishing = null
        val part = current ?: return
        current = null
        try {
            if (framesInPart == 0L) part.abort() else part.finish()
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** The most sound a part on FAT32 holds: the file, header and all, under 4 GiB. */
        const val FAT32_PART_BYTES = WavPcmEncoder.FAT32_MAX_FILE - WavPcmEncoder.HEADER_BYTES
    }
}
