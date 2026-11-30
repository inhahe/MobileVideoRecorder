package com.lithic.videorecorder

import kotlin.math.min

/** One WAV file being written: [WavPcmEncoder] in the app, a fake in the tests. */
interface WavPart {
    /** Appends [length] bytes of [data] from [offset]: whole frames. */
    fun write(data: ByteArray, offset: Int, length: Int)

    /** Cuts what was written to its first [frames] frames, if it is longer. */
    fun truncate(frames: Long)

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
 * goes on in a new part ([partBytes]). And since the WAV is a copy of the sound, not the video's own, a
 * write that fails (the card removed, say) ends the WAV, keeping what it got, and not the take:
 * [error] says why.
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
    private val partFrames = partBytes / frameBytes
    private var current: WavPart? = null
    private var framesInPart = 0L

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
                if (framesInPart >= partFrames) {
                    part.finish()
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
                part.truncate((endFrames - partStart).coerceAtLeast(0))
                part.finish()
            }
        }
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
        const val FAT32_PART_BYTES = 0xFFFFFFFFL - WavPcmEncoder.HEADER_BYTES
    }
}
