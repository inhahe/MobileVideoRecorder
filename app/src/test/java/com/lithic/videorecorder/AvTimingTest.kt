package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvTimingTest {

    @Test
    fun orientationOfTheBackCamera() {
        // Sensor turned 90 (usual); phone upright: players turn the picture 90 to show it upright.
        assertEquals(90, AvTiming.orientationHint(90, 0, frontFacing = false))
        // Phone turned 90 clockwise (landscape, top to the right): the sensor's picture is upright.
        assertEquals(180, AvTiming.orientationHint(90, 90, frontFacing = false))
        assertEquals(0, AvTiming.orientationHint(90, 270, frontFacing = false))
        // Snapped to the nearest 90, wrapping at 360.
        assertEquals(90, AvTiming.orientationHint(90, 350, frontFacing = false))
        assertEquals(180, AvTiming.orientationHint(90, 100, frontFacing = false))
    }

    @Test
    fun orientationOfTheFrontCameraTurnsTheOtherWay() {
        assertEquals(270, AvTiming.orientationHint(270, 0, frontFacing = true))
        assertEquals(180, AvTiming.orientationHint(270, 90, frontFacing = true))
        assertEquals(0, AvTiming.orientationHint(270, 270, frontFacing = true))
    }

    @Test
    fun unknownRotationCountsAsUpright() {
        assertEquals(90, AvTiming.orientationHint(90, -1, frontFacing = false))
    }

    // The phone slept 3 hours since it started: boot time runs that far ahead of monotonic time.
    private val mono = 50_000_000_000_000L
    private val slept = 3 * 3_600_000_000_000L
    private val boot = mono + slept

    @Test
    fun aMonotonicFrameNeedsNoOffset() {
        // Captured 80 ms before it came out of the encoder, stamped on the monotonic clock.
        assertEquals(0L, AvTiming.frameClockOffset(mono - 80_000_000L, mono, boot))
    }

    @Test
    fun aBoottimeFrameIsMovedByTheTimeAsleep() {
        assertEquals(slept, AvTiming.frameClockOffset(boot - 80_000_000L, mono, boot))
    }

    @Test
    fun withoutSleepEitherClockGivesTheSameTime() {
        val offset = AvTiming.frameClockOffset(mono - 80_000_000L, mono, mono + 2_000L)!!
        assertEquals(mono - 80_000_000L, mono - 80_000_000L - offset)
    }

    @Test
    fun aFrameOnNeitherClockIsUnknown() {
        assertNull(AvTiming.frameClockOffset(12_345L, mono, boot))
        // Nor is one from the future.
        assertNull(AvTiming.frameClockOffset(mono + 1_000_000_000L, mono, mono))
    }
}
