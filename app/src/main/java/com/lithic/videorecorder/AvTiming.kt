package com.lithic.videorecorder

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * When each captured audio frame happened, on the same clock as the camera's frames, so the sound
 * can be laid against the picture exactly.
 *
 * `AudioRecord.getTimestamp` says at what time (in a chosen timebase) a given frame was captured.
 * One such reading anchors the stream; every other frame's time follows from the sample rate,
 * frames being captured at an even pace. Counting from one anchor, rather than re-reading the
 * timestamp per buffer, keeps the sound continuous: per-buffer readings jitter by a fraction of a
 * millisecond, which would come out as clicks or gaps once encoded.
 *
 * @param sampleRate the capture rate, in frames a second.
 */
class AudioClock(private val sampleRate: Int) {
    private var anchorFrame = 0L
    private var anchorNanos = 0L

    /** Whether [anchor] has been called: until then [timeOf] has nothing to count from. */
    var anchored = false
        private set

    /** Frame [framePosition] (counted from the start of capture) was captured at [nanoTime]. */
    fun anchor(framePosition: Long, nanoTime: Long) {
        anchorFrame = framePosition
        anchorNanos = nanoTime
        anchored = true
    }

    /** When frame [frame] (counted from the start of capture) was captured, in the anchor's timebase. */
    fun timeOf(frame: Long): Long {
        check(anchored) { "AudioClock used before it was anchored" }
        return anchorNanos + (frame - anchorFrame) * NANOS_PER_SECOND / sampleRate
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

/**
 * How the sound's first frames meet the picture's first frame: [dropFrames] captured before the
 * picture starts, to leave out, or [padFrames] of silence to put first when the sound started after
 * it. At most one of the two is non-zero.
 */
data class StartAlignment(val dropFrames: Long, val padFrames: Long)

object AvTiming {

    /** How old a frame may be when it comes out of the encoder, at most, to be placed by its clock. */
    private const val MAX_FRAME_AGE_NS = 5_000_000_000L

    /** How far ahead of the clock a frame's timestamp may be (clocks read a moment apart). */
    private const val MAX_FRAME_LEAD_NS = 50_000_000L

    /**
     * What to subtract from a camera frame's timestamp to put it on `CLOCK_MONOTONIC`
     * (`System.nanoTime`), the clock the sound is timed on; null when the timestamp is on neither
     * clock known here.
     *
     * Frames are timestamped on `CLOCK_BOOTTIME` or `CLOCK_MONOTONIC`, and which of the two
     * reaches a video encoder is not what `SENSOR_INFO_TIMESTAMP_SOURCE` says: Android puts the
     * frames it hands an encoder on the monotonic clock (documented from API 33, under
     * `OutputConfiguration.TIMESTAMP_BASE_DEFAULT`), but that isn't promised on every device and
     * version. So the clock is read off the first frame: captured a moment ago, its timestamp is
     * close to its own clock's present time, while the two clocks differ by all the time the phone
     * has slept since it started, hours as a rule. When it hasn't slept, they agree and either
     * does.
     *
     * @param frameNanos the frame's timestamp.
     * @param monotonicNow `System.nanoTime()` when the encoded frame came out.
     * @param boottimeNow `SystemClock.elapsedRealtimeNanos()` at the same moment.
     */
    fun frameClockOffset(frameNanos: Long, monotonicNow: Long, boottimeNow: Long): Long? {
        val sinceMonotonic = monotonicNow - frameNanos
        val sinceBoot = boottimeNow - frameNanos
        fun plausible(age: Long) = age in -MAX_FRAME_LEAD_NS..MAX_FRAME_AGE_NS
        return when {
            plausible(sinceMonotonic) && (!plausible(sinceBoot) || abs(sinceMonotonic) <= abs(sinceBoot)) -> 0L
            plausible(sinceBoot) -> boottimeNow - monotonicNow
            else -> null
        }
    }

    /**
     * The [StartAlignment] for sound whose first held frame was captured at [firstNanos], against
     * a picture whose first frame was captured at [videoStartNanos] (the same timebase), at
     * [sampleRate] frames a second. Rounded to the nearest frame.
     */
    fun alignStart(firstNanos: Long, videoStartNanos: Long, sampleRate: Int): StartAlignment {
        val gap = videoStartNanos - firstNanos
        val frames = (abs(gap).toDouble() * sampleRate / AudioClock.NANOS_PER_SECOND).roundToLong()
        return if (gap >= 0) StartAlignment(dropFrames = frames, padFrames = 0) else StartAlignment(0, frames)
    }

    /**
     * How far a player must turn the sensor's picture, clockwise, to show it upright: the MP4's
     * orientation hint.
     *
     * @param sensorOrientation `CameraCharacteristics.SENSOR_ORIENTATION`: how far the sensor's
     *   picture is turned from the phone's natural (portrait) orientation.
     * @param deviceRotation how far the phone is turned clockwise from its natural orientation, in
     *   degrees, as `OrientationEventListener` reports it (any value; snapped to the nearest 90),
     *   or a negative value when unknown (the phone lying flat), taken as upright.
     * @param frontFacing whether it is the front camera, whose picture turns the other way.
     */
    fun orientationHint(sensorOrientation: Int, deviceRotation: Int, frontFacing: Boolean): Int {
        val device = if (deviceRotation < 0) 0 else (deviceRotation + 45) / 90 * 90 % 360
        val turn = if (frontFacing) -device else device
        return ((sensorOrientation + turn) % 360 + 360) % 360
    }
}
