package com.lithic.videorecorder

/**
 * A take's pauses, shared by the picture and the sound so that both leave out the same stretch
 * and both close the same gap after it: the file plays straight through, in step.
 *
 * Each pause is kept in two measures: when it began and ended on `CLOCK_MONOTONIC` (for the
 * timer), and which of the sound's capture frames ([SoundClock]'s positions) those moments were,
 * worked out once, when the pause begins and ends. The sound leaves out the frames in a pause
 * ([PauseCut]); the picture leaves out the frames captured in one, and puts the rest where the
 * sound's frames say, less the sound left out before them, so the two agree to the frame. A
 * pause can begin only once the sound's clock has started, so there are always frames to go by.
 * Synchronized: the main thread pauses, the capture and encoder threads ask.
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

    /** Whether the take has never been paused. */
    @get:Synchronized
    val isEmpty: Boolean get() = pauses.isEmpty()

    /** Pauses the take from [nanos], the sound's capture frame [frame] then. */
    @Synchronized
    fun begin(nanos: Long, frame: Long) {
        require(frame >= 0) { "a pause goes by the sound's frames: $frame" }
        check(!paused) { "paused twice" }
        pauses.add(Pause(nanos, frame))
    }

    /** Resumes the take at [nanos], capture frame [frame] (as for [begin]). */
    @Synchronized
    fun end(nanos: Long, frame: Long) {
        require(frame >= 0) { "a pause goes by the sound's frames: $frame" }
        val p = pauses.lastOrNull()?.takeIf { it.open } ?: error("not paused")
        p.endNanos = maxOf(nanos, p.startNanos)
        p.endFrame = maxOf(frame, p.startFrame)
    }

    /** The time paused so far, in nanoseconds, up to [now] for a pause still open. */
    @Synchronized
    fun pausedNanos(now: Long): Long = pauses.sumOf { minOf(it.endNanos, now) - it.startNanos }

    /**
     * For the picture: null if capture frame [frame] falls in a pause (left out); else the frames
     * of the pauses before it.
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
            if (at >= until) break
            if (p.endFrame <= at) continue
            if (p.startFrame >= until) break
            if (p.startFrame > at) kept.add(at until p.startFrame)
            at = maxOf(at, p.endFrame)
        }
        if (at < until) kept.add(at until until)
        return kept
    }
}

/**
 * The take's sound as it leaves the hold-back ([SoundDelay]), less what falls in a pause. The
 * hold-back passes the sound on in capture order, each gap's silence where the sound was lost,
 * so counting what it passes on from the capture frame of its first frame gives every frame its
 * capture frame, which pauses go by: silence for sound lost in a pause is left out with it, and
 * sound delivered before a gap was confirmed is counted where it really was. Pure; used on the
 * capture thread.
 *
 * @param frameBytes the bytes of one frame (all channels).
 * @param next the capture frame of the first frame to come.
 * @param out takes [length] bytes of kept sound from [offset] in an array.
 * @param outSilence takes that many frames of kept silence, in order with [out].
 */
internal class PauseCut(
    private val frameBytes: Int,
    private val pauses: Pauses,
    private var next: Long,
    private val out: (data: ByteArray, offset: Int, length: Int) -> Unit,
    private val outSilence: (frames: Long) -> Unit,
) {
    /** [length] bytes of sound from [offset] in [data], the next frames. */
    fun sound(data: ByteArray, offset: Int, length: Int) {
        val frames = (length / frameBytes).toLong()
        val first = next
        next += frames
        for (kept in pauses.keptFrames(first, first + frames)) {
            out(data, offset + ((kept.first - first) * frameBytes).toInt(), ((kept.last + 1 - kept.first) * frameBytes).toInt())
        }
    }

    /** [frames] of silence, the next frames (for sound the input lost). */
    fun silence(frames: Long) {
        val first = next
        next += frames
        for (kept in pauses.keptFrames(first, first + frames)) outSilence(kept.last + 1 - kept.first)
    }
}
