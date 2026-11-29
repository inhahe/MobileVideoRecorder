package com.lithic.videorecorder

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * When the sound's frames were captured, on `CLOCK_MONOTONIC`, through a whole take, from
 * `AudioRecord.getTimestamp` readings; and so where in the file any moment of the take falls.
 *
 * Positions come two ways. *Delivered* positions count the frames `AudioRecord` has handed over,
 * as the readings' positions do. *Capture* positions are those plus the corrections made for
 * sound the input lost: when a stretch never arrives (the input re-routed, the buffer overran),
 * the frames after it were captured later than the line through the earlier readings says, by
 * the length of what was lost. Readings that keep saying so, two windows running, make a gap:
 * [observe] returns its length in frames, the track gets that much silence (or, the other way,
 * loses that many frames), and the sound after it is in step again.
 *
 * The line is a least-squares fit, capture time = a + b × capture position, over all readings
 * that agree with it. Its slope b is the sound's real rate against the system clock: a USB
 * microphone's own clock may run tens of parts per million off, tens of milliseconds over half
 * an hour. The sound is not resampled for it; the picture is placed on the sound's timeline
 * instead ([fileUsAt]): a frame captured at time t goes where the sound captured at t is.
 *
 * Counting from a line, not from each reading, keeps the sound continuous: single readings
 * jitter by a fraction of a millisecond, which encoded would be clicks.
 *
 * Synchronized: the capture thread feeds it, the video encoder's thread asks [fileUsAt].
 *
 * @param sampleRate the capture rate, in frames a second.
 */
class SoundClock(private val sampleRate: Int) {

    private val nominalNsPerFrame = NANOS_PER_SECOND.toDouble() / sampleRate

    // The fit, over points relative to the first reading (x frames, y nanoseconds).
    private var originFrames = 0L
    private var originNanos = 0L
    private var n = 0
    private var sumX = 0.0
    private var sumY = 0.0
    private var sumXX = 0.0
    private var sumXY = 0.0
    private var minX = 0.0
    private var maxX = 0.0
    private var intercept = 0.0
    private var slope = nominalNsPerFrame

    private class Point(val x: Double, val y: Double, val residual: Double)

    private val window = ArrayList<Point>()
    private var windowStartY = 0.0
    /** A window's median residual that wasn't on the line, waiting for the next to confirm it. */
    private var suspect: Double? = null

    /** Frames added (positive) or taken out (negative) for lost sound so far: capture minus delivered. */
    private var correction = 0L

    /** The capture position at the file's time 0; null until [start]. */
    private var startFrame: Long? = null

    /** Whether a reading has come: until then nothing can be timed. */
    @get:Synchronized
    val anchored: Boolean get() = n > 0

    /**
     * Takes one reading: delivered frame [delivered] was captured at [nanos]. Returns frames to
     * put into the track now, as silence (positive), or to leave out of what is delivered next
     * (negative), for a gap just confirmed; 0 otherwise. Gaps are looked for only once [start]ed.
     */
    @Synchronized
    fun observe(delivered: Long, nanos: Long): Long {
        if (n == 0) {
            originFrames = delivered + correction
            originNanos = nanos
            addPoint(0.0, 0.0)
            windowStartY = 0.0
            return 0
        }
        val x = (delivered + correction - originFrames).toDouble()
        val y = (nanos - originNanos).toDouble()
        window.add(Point(x, y, y - predict(x)))
        if (y - windowStartY < WINDOW_NS) return 0
        return closeWindow(y)
    }

    /** When delivered frame [delivered] was captured, on the readings' clock. */
    @Synchronized
    fun timeOfDelivered(delivered: Long): Long {
        check(n > 0) { "SoundClock used before its first reading" }
        return originNanos + predict((delivered + correction - originFrames).toDouble()).roundToLong()
    }

    /**
     * Makes the moment [videoStartNanos] the file's time 0. Returns the delivered position
     * captured then (it may be before the first frame delivered, or after the last).
     */
    @Synchronized
    fun start(videoStartNanos: Long): Long {
        val delivered = (positionAt(videoStartNanos) - correction).roundToLong()
        startFrame = delivered + correction
        return delivered
    }

    /** Where moment [nanos] falls in the file, on the sound's timeline, in microseconds; null before [start]. */
    @Synchronized
    fun fileUsAt(nanos: Long): Long? {
        val start = startFrame ?: return null
        return ((positionAt(nanos) - start) * 1_000_000.0 / sampleRate).roundToLong()
    }

    /** The capture position (fractional) at time [nanos]. */
    private fun positionAt(nanos: Long): Double {
        check(n > 0) { "SoundClock used before its first reading" }
        return originFrames + ((nanos - originNanos) - intercept) / slope
    }

    private fun predict(x: Double): Double = intercept + slope * x

    private fun closeWindow(endY: Double): Long {
        val points = ArrayList(window)
        window.clear()
        windowStartY = endY
        val median = points.map { it.residual }.sorted()[points.size / 2]
        if (abs(median) <= GAP_NS) {
            suspect = null
            for (p in points) if (abs(p.residual - median) <= OUTLIER_NS) addPoint(p.x, p.y)
            return 0
        }
        if (startFrame == null) {
            // Before the take starts nothing has been laid down yet: readings far from the line
            // mean the line was wrong (a stray first reading), so start it again from these.
            restartFit(points)
            return 0
        }
        val previous = suspect
        if (previous == null || abs(median - previous) > AGREE_NS) {
            suspect = median
            return 0
        }
        suspect = null
        val gapFrames = ((median + previous) / 2 / nominalNsPerFrame).roundToLong()
        correction += gapFrames
        return gapFrames
    }

    private fun restartFit(points: List<Point>) {
        n = 0
        sumX = 0.0; sumY = 0.0; sumXX = 0.0; sumXY = 0.0
        intercept = 0.0
        slope = nominalNsPerFrame
        suspect = null
        for (p in points) addPoint(p.x, p.y)
    }

    private fun addPoint(x: Double, y: Double) {
        if (n == 0) {
            minX = x
            maxX = x
        } else {
            minX = minOf(minX, x)
            maxX = maxOf(maxX, x)
        }
        n++
        sumX += x
        sumY += y
        sumXX += x * x
        sumXY += x * y
        slope = nominalNsPerFrame
        if (maxX - minX >= MIN_SLOPE_SPAN_S * sampleRate) {
            val d = n * sumXX - sumX * sumX
            if (d > 0) {
                val fitted = (n * sumXY - sumX * sumY) / d
                // A rate more than 1 % off isn't a clock running fast or slow: keep the nominal.
                if (abs(fitted / nominalNsPerFrame - 1) <= MAX_RATE_ERROR) slope = fitted
            }
        }
        intercept = (sumY - slope * sumX) / n
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L

        /** Readings are judged a window at a time, by their median: single readings jitter. */
        private const val WINDOW_NS = 500_000_000.0

        /** A window this far off the line, and the next agreeing with it, is a gap. */
        private const val GAP_NS = 10_000_000.0

        /** How closely two windows' medians must agree to make a gap. */
        private const val AGREE_NS = 4_000_000.0

        /** A reading this far from its window's median is left out of the fit. */
        private const val OUTLIER_NS = 20_000_000.0

        /** The rate is fitted once the readings span this many seconds; the nominal is used before. */
        private const val MIN_SLOPE_SPAN_S = 2

        private const val MAX_RATE_ERROR = 0.01
    }
}
