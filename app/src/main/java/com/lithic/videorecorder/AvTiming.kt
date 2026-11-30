package com.lithic.videorecorder

import kotlin.math.abs

object AvTiming {

    /** How old a frame may be when it comes out of the encoder, at most, to be placed by its clock. */
    private const val MAX_FRAME_AGE_NS = 5_000_000_000L

    /** How far ahead of the clock a frame's timestamp may be (clocks read a moment apart). */
    private const val MAX_FRAME_LEAD_NS = 50_000_000L

    /** How close to a quarter turn the phone must come for the controls to turn to it, in degrees. */
    private const val TURN_CAPTURE_DEGREES = 30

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

    /**
     * How far the screen's controls are to be turned back (counterclockwise) to stay upright: the
     * quarter turn the phone is held at.
     *
     * @param current the turn they have now: 0, 90, 180 or 270.
     * @param orientation how far the phone is turned clockwise, in degrees, as
     *   `OrientationEventListener` reports it, or a negative value when unknown (the phone lying
     *   flat).
     * @return the nearest quarter turn once the phone is within [TURN_CAPTURE_DEGREES] of it, so
     *   that a phone held near 45° doesn't make them flip back and forth; [current] until then,
     *   and while the orientation is unknown.
     */
    fun buttonTurn(current: Int, orientation: Int): Int {
        if (orientation < 0) return current
        val nearest = (orientation + 45) / 90 * 90 % 360
        if (nearest == current) return current
        val off = abs(((orientation - nearest) % 360 + 540) % 360 - 180)
        return if (off <= TURN_CAPTURE_DEGREES) nearest else current
    }

    /**
     * The rotation for a view at rotation [from] to go to, to show rotation [to]: the one that
     * looks the same as [to] (a whole number of turns apart) reached the shorter way round, so that
     * a turn from 270° to 0° goes on 90°, not back 270°. In degrees, clockwise, as `View.rotation`.
     */
    fun nearestRotation(from: Float, to: Float): Float = from + (((to - from) % 360f + 540f) % 360f - 180f)
}
