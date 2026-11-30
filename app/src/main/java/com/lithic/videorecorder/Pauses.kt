package com.lithic.videorecorder

/**
 * A take's pauses, shared by the picture and the sound so that both leave out the same stretch
 * and both close the same gap after it: the file plays straight through, in step.
 *
 * Each pause is kept in two measures: when it began and ended on `CLOCK_MONOTONIC`, and which of
 * the sound's capture frames ([SoundClock]'s positions) those moments were, worked out once, when
 * the pause begins and ends. The sound leaves out the frames in a pause; the picture leaves out
 * the frames captured in one, and puts the rest where the sound's frames say, less the sound left
 * out before them, so the two agree to the frame. A take without sound (frames unknown, -1) goes
 * by the times alone. Synchronized: the main thread pauses, the capture and encoder threads ask.
 */
class Pauses {

    private class Pause(val startNanos: Long, val startFrame: Long) {
        var endNanos = Long.MAX_VALUE
        var endFrame = Long.MAX_VALUE
        val open: Boolean get() = endNanos == Long.MAX_VALUE
    }

    private val pauses = ArrayList<Pause>()

    /** Whether the take is paused now. */
    @get:Synchronized
    val paused: Boolean get() = pauses.lastOrNull()?.open == true

    /** Pauses the take from [nanos], the sound's capture frame [frame] then (-1 if there is no sound). */
    @Synchronized
    fun begin(nanos: Long, frame: Long) {
        check(!paused) { "paused twice" }
        pauses.add(Pause(nanos, frame))
    }

    /** Resumes the take at [nanos], capture frame [frame] (as for [begin]). */
    @Synchronized
    fun end(nanos: Long, frame: Long) {
        val p = pauses.lastOrNull()?.takeIf { it.open } ?: error("not paused")
        p.endNanos = maxOf(nanos, p.startNanos)
        p.endFrame = if (frame < 0 || p.startFrame < 0) -1 else maxOf(frame, p.startFrame)
    }

    /** The time paused so far, in nanoseconds, up to [now] for a pause still open. */
    @Synchronized
    fun pausedNanos(now: Long): Long = pauses.sumOf { minOf(it.endNanos, now) - it.startNanos }

    /**
     * For the picture: null if a frame captured at [nanos] falls in a pause (left out); else the
     * time of the pauses before it, in nanoseconds.
     */
    @Synchronized
    fun nanosBefore(nanos: Long): Long? {
        var before = 0L
        for (p in pauses) {
            if (nanos < p.startNanos) break
            if (nanos < p.endNanos) return null
            before += p.endNanos - p.startNanos
        }
        return before
    }

    /**
     * For the picture, by the sound's frames: null if capture frame [frame] falls in a pause; else
     * the frames of the pauses before it. Only for a take with sound.
     */
    @Synchronized
    fun framesBefore(frame: Long): Long? {
        var before = 0L
        for (p in pauses) {
            if (frame < p.startFrame) break
            if (frame < p.endFrame) return null
            before += p.endFrame - p.startFrame
        }
        return before
    }

    /**
     * For the sound: the parts of capture frames [from] until [until] that fall outside every
     * pause, as (from, until) pairs, in order.
     */
    @Synchronized
    fun keptFrames(from: Long, until: Long): List<LongRange> {
        val kept = ArrayList<LongRange>()
        var at = from
        for (p in pauses) {
            if (p.startFrame < 0 || at >= until) break
            if (p.endFrame <= at) continue
            if (p.startFrame >= until) break
            if (p.startFrame > at) kept.add(at until p.startFrame)
            at = maxOf(at, p.endFrame)
        }
        if (at < until) kept.add(at until until)
        return kept
    }
}
