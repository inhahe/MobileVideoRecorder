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
class SoundClock(val sampleRate: Int) {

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

    /** A reading: at [x] frames and [y] ns from the first (capture positions), [delivered] as given. */
    private class Point(val x: Double, val y: Double, val residual: Double, val delivered: Long)

    /**
     * A gap: [frames] to put in as silence (positive) or leave out (negative), just before
     * delivered frame [atDelivered], where the readings show the sound was lost.
     */
    data class Gap(val frames: Long, val atDelivered: Long)

    private val window = ArrayList<Point>()
    private var windowStartY = 0.0
    /** A window's median residual that wasn't on the line, waiting for the next to confirm it. */
    private var suspect: Double? = null
    /**
     * That window's readings and the window's before it: where to look for the gap's start, which
     * may lie in the window before (its median still on the line, if most of it came first).
     */
    private var suspectPoints: List<Point> = emptyList()
    private var lastWindow: List<Point> = emptyList()

    /** Frames added (positive) or taken out (negative) for lost sound so far: capture minus delivered. */
    private var correction = 0L

    /** The capture position at the file's time 0; null until [start]. */
    private var startFrame: Long? = null

    /** Whether a reading has come: until then nothing can be timed. */
    @get:Synchronized
    val anchored: Boolean get() = n > 0

    /**
     * Takes one reading: delivered frame [delivered] was captured at [nanos]. Returns the gap just
     * confirmed, if one was; gaps are looked for only once [start]ed.
     */
    @Synchronized
    fun observe(delivered: Long, nanos: Long): Gap? {
        if (n == 0) {
            originFrames = delivered + correction
            originNanos = nanos
            addPoint(0.0, 0.0)
            windowStartY = 0.0
            return null
        }
        val x = (delivered + correction - originFrames).toDouble()
        val y = (nanos - originNanos).toDouble()
        window.add(Point(x, y, y - predict(x), delivered))
        if (y - windowStartY < WINDOW_NS) return null
        return closeWindow(y)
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

    /**
     * The capture frame captured at [nanos] (positions counting the frames put in or left out
     * for gaps); null before [start]: pauses, which go by it, can't come before.
     */
    @Synchronized
    fun captureFrameAt(nanos: Long): Long? = if (startFrame == null) null else positionAt(nanos).roundToLong()

    /**
     * Delivered frame [delivered] as a capture frame, as [captureFrameAt] counts them, by the gaps
     * confirmed so far: one not yet confirmed, before [delivered], would move it by its length.
     */
    @Synchronized
    fun captureFrameOf(delivered: Long): Long = delivered + correction

    /** The capture position (fractional) at time [nanos]. */
    private fun positionAt(nanos: Long): Double {
        check(n > 0) { "SoundClock used before its first reading" }
        return originFrames + ((nanos - originNanos) - intercept) / slope
    }

    private fun predict(x: Double): Double = intercept + slope * x

    private fun closeWindow(endY: Double): Gap? {
        val points = ArrayList(window)
        window.clear()
        windowStartY = endY
        val before = lastWindow
        lastWindow = points
        val median = points.map { it.residual }.sorted()[points.size / 2]
        if (abs(median) <= GAP_NS) {
            suspect = null
            for (p in points) if (abs(p.residual - median) <= OUTLIER_NS) addPoint(p.x, p.y)
            return null
        }
        if (startFrame == null) {
            // Before the take starts nothing has been laid down yet: readings far from the line
            // mean the line was wrong (a stray first reading), so start it again from these.
            restartFit(points)
            return null
        }
        val previous = suspect
        if (previous == null || abs(median - previous) > AGREE_NS) {
            suspect = median
            suspectPoints = before + points
            return null
        }
        suspect = null
        val gapNs = (median + previous) / 2
        val gapFrames = (gapNs / nominalNsPerFrame).roundToLong()
        correction += gapFrames
        val at = gapStart(suspectPoints + points, gapNs)
        // These readings' residuals were taken before this correction: no use to the next gap.
        lastWindow = emptyList()
        return Gap(gapFrames, at)
    }

    /**
     * Where, among [points] (in order), the readings move off the line by [gapNs]: the first
     * reading of the run off it. That run is found as the split that best fits "on the line
     * before, off by [gapNs] after" (least absolute deviations), so a stray reading on either
     * side doesn't move it. The first reading off the line is at or just after the loss: a
     * buffer's read after when readings are dense, and right at the end of a stall (when capture
     * stopped reading, the buffer filled, and the sound after it was lost), which left no
     * readings before it to place the loss by.
     */
    private fun gapStart(points: List<Point>, gapNs: Double): Long {
        val n = points.size
        val offAfter = DoubleArray(n + 1) // offAfter[i]: how far points i.. are from being off by gapNs
        for (j in n - 1 downTo 0) offAfter[j] = offAfter[j + 1] + abs(points[j].residual - gapNs)
        var onBefore = 0.0 // how far points ..i-1 are from being on the line
        var best = 0
        var bestCost = Double.MAX_VALUE
        for (i in 0 until n) {
            val cost = onBefore + offAfter[i]
            if (cost < bestCost) {
                bestCost = cost
                best = i
            }
            onBefore += abs(points[i].residual)
        }
        return points[best].delivered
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
