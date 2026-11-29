package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AvTimingTest {

    @Test
    fun clockCountsFramesFromTheAnchor() {
        val clock = AudioClock(48_000)
        assertFalse(clock.anchored)
        clock.anchor(framePosition = 4_800, nanoTime = 1_000_000_000L)
        assertTrue(clock.anchored)
        assertEquals(1_000_000_000L, clock.timeOf(4_800))
        assertEquals(900_000_000L, clock.timeOf(0)) // 4800 frames = 0.1 s earlier
        assertEquals(2_000_000_000L, clock.timeOf(52_800)) // one second of frames later
    }

    @Test
    fun clockKeepsAnHourInRange() {
        val clock = AudioClock(96_000)
        clock.anchor(0, 5_000_000_000_000L)
        // An hour at 96 kHz: no overflow in frames x 1e9.
        assertEquals(5_000_000_000_000L + 3_600_000_000_000L, clock.timeOf(96_000L * 3600))
    }

    @Test(expected = IllegalStateException::class)
    fun clockRefusesUseBeforeAnchoring() {
        AudioClock(48_000).timeOf(0)
    }

    @Test
    fun soundBeforeThePictureIsDropped() {
        // The sound's first held frame is 0.25 s before the picture's first frame.
        val a = AvTiming.alignStart(firstNanos = 10_000_000_000L, videoStartNanos = 10_250_000_000L, sampleRate = 48_000)
        assertEquals(StartAlignment(dropFrames = 12_000, padFrames = 0), a)
    }

    @Test
    fun soundAfterThePictureIsPaddedWithSilence() {
        val a = AvTiming.alignStart(firstNanos = 10_050_000_000L, videoStartNanos = 10_000_000_000L, sampleRate = 44_100)
        assertEquals(StartAlignment(dropFrames = 0, padFrames = 2_205), a)
    }

    @Test
    fun alignmentRoundsToTheNearestFrame() {
        // 1.5 frames' worth at 48 kHz is 31_250 ns: rounds to 2.
        assertEquals(2L, AvTiming.alignStart(0, 31_250, 48_000).dropFrames)
        assertEquals(StartAlignment(0, 0), AvTiming.alignStart(5, 5, 48_000))
    }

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
