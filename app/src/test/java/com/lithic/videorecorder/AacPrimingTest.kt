package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Test

class AacPrimingTest {

    @Test
    fun theClickIsTheLoudestFrame() {
        // The click as a decoder gives it back: smeared over a few frames, ringing either side.
        val samples = ShortArray(4_096)
        samples[2_000] = 9_000
        samples[2_001] = -21_000
        samples[2_002] = 27_500
        samples[2_003] = -12_000
        samples[100] = 800 // noise
        assertEquals(2_002, AacPriming.peakFrame(samples, channels = 1))
    }

    @Test
    fun stereoIsReadByFrame() {
        val samples = ShortArray(2 * 1_000)
        samples[2 * 640] = -30_000 // frame 640, left
        samples[2 * 700 + 1] = 32_000 // frame 700, right: the first channel is the one read
        assertEquals(640, AacPriming.peakFrame(samples, channels = 2))
    }

    @Test
    fun noSamplesNoPeak() {
        assertEquals(-1, AacPriming.peakFrame(ShortArray(0), channels = 2))
    }
}
