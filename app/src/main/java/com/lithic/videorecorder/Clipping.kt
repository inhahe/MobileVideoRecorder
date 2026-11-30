package com.lithic.videorecorder

/**
 * The clipping [Gain.apply] found in one buffer, in samples of each of the two kinds, which are told
 * apart because they need different fixes:
 *
 * - [atInput]: the sample arrived at full scale, so it was clipped before the app saw it — the sound
 *   was too loud for the mic, its converter or the source feeding it. No gain setting can undo that,
 *   and it happens at 0 dB as readily as at any other gain.
 * - [byGain]: the app's own gain pushed the sample past full scale. A lower gain fixes it.
 */
data class ClipCount(val atInput: Int, val byGain: Int) {
    val any: Boolean get() = atInput > 0 || byGain > 0

    companion object {
        val NONE = ClipCount(0, 0)
    }
}

/**
 * One kind of clipping over a recording: how many samples, and the `SystemClock.elapsedRealtime()`
 * of the latest buffer with any ([lastMs] is meaningless while [samples] is 0).
 */
data class ClipTally(val samples: Long = 0L, val lastMs: Long = 0L) {
    /** This tally with [count] more samples, found in a buffer captured at [nowMs]. */
    fun add(count: Int, nowMs: Long): ClipTally = if (count == 0) this else ClipTally(samples + count, nowMs)

    /** Whether this kind clipped less than [windowMs] before [nowMs]: whether its CLIP light is lit. */
    fun within(nowMs: Long, windowMs: Long): Boolean = samples > 0 && nowMs - lastMs < windowMs
}

/** Where a recording clipped, which decides what the message after it says to do. */
enum class ClippedAt { INPUT, GAIN, BOTH }

/**
 * How one recording has clipped so far, a [ClipTally] for each kind (see [ClipCount]).
 *
 * Immutable, so the capture thread publishes a new one through a single volatile field and a reader
 * on another thread always sees one consistent record, never a total from one buffer and a time from
 * the next.
 */
data class ClipRecord(val input: ClipTally = ClipTally(), val gain: ClipTally = ClipTally()) {
    /** This record with [count], found in a buffer captured at [nowMs] (`elapsedRealtime()`), added. */
    fun add(count: ClipCount, nowMs: Long): ClipRecord =
        ClipRecord(input.add(count.atInput, nowMs), gain.add(count.byGain, nowMs))

    /** Where it clipped over the whole recording, or null if it never did. */
    val clippedAt: ClippedAt?
        get() = when {
            input.samples > 0 && gain.samples > 0 -> ClippedAt.BOTH
            input.samples > 0 -> ClippedAt.INPUT
            gain.samples > 0 -> ClippedAt.GAIN
            else -> null
        }

    companion object {
        val NONE = ClipRecord()
    }
}

/**
 * How a take's own sound clipped, for the message after it: clipping counted by where it falls in
 * the take's sound, so that sound the take leaves out isn't reported. Before the picture's first
 * frame (the tap on Record, say: the sound starts first), in a pause (see [Pauses.framesBefore])
 * and past the picture's end, which is known only once the take ends: the latest [holdFrames]
 * are held until [end]. Pure; used on the capture thread, then by [AudioCapture.stop].
 *
 * @param holdFrames how much of the latest sound may yet turn out past the picture's end: more
 *   than the camera and the encoder take to stop.
 */
internal class TakeClips(private val holdFrames: Long) {
    private class Clip(val at: Long, val count: ClipCount, val ms: Long)

    private val recent = ArrayDeque<Clip>()

    /** What has clipped in the take, as far as is known: complete after [end]. */
    var record: ClipRecord = ClipRecord.NONE
        private set

    /**
     * [count] in the [frames] of sound from [at], in frames from the take's start (negative:
     * before it), found at [ms] (`elapsedRealtime()`).
     */
    fun add(at: Long, frames: Long, count: ClipCount, ms: Long) {
        if (!count.any || at + frames <= 0) return
        val clip = Clip(maxOf(at, 0L), count, ms)
        recent.addLast(clip)
        while (recent.first().at < clip.at - holdFrames) {
            val old = recent.removeFirst()
            record = record.add(old.count, old.ms)
        }
    }

    /** The take ended at [endFrames], in frames from its start: what clipped before then counts. */
    fun end(endFrames: Long) {
        for (c in recent) if (c.at < endFrames) record = record.add(c.count, c.ms)
        recent.clear()
    }
}
