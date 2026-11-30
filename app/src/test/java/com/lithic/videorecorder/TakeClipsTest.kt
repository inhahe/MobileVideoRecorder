package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TakeClipsTest {

    private val atInput = ClipCount(atInput = 3, byGain = 0)
    private val byGain = ClipCount(atInput = 0, byGain = 2)

    @Test
    fun clippingBeforeThePicturesFirstFrameIsNotTheTakes() {
        val t = TakeClips(holdFrames = 480_000)
        // The tap on Record clipped the mic in sound captured before the picture began.
        t.add(at = -24_000, frames = 960, count = atInput, ms = 1)
        t.end(endFrames = 1_000_000)
        assertNull(t.record.clippedAt)
    }

    @Test
    fun aBufferReachingIntoTheTakeCounts() {
        val t = TakeClips(holdFrames = 480_000)
        t.add(at = -500, frames = 960, count = byGain, ms = 1)
        t.end(endFrames = 1_000_000)
        assertEquals(ClippedAt.GAIN, t.record.clippedAt)
    }

    @Test
    fun clippingPastThePicturesEndIsNotTheTakes() {
        val t = TakeClips(holdFrames = 480_000)
        t.add(at = 100_000, frames = 960, count = byGain, ms = 1)
        // Past the end, which turns out to be at 900 000.
        t.add(at = 950_000, frames = 960, count = atInput, ms = 2)
        t.end(endFrames = 900_000)
        assertEquals(ClippedAt.GAIN, t.record.clippedAt)
        assertEquals(2L, t.record.gain.samples)
        assertEquals(0L, t.record.input.samples)
    }

    @Test
    fun clippingLongBeforeTheEndCountsEvenAtAnEarlyEnd() {
        // Held only for the latest 480 000 frames: what is older is the take's already.
        val t = TakeClips(holdFrames = 480_000)
        t.add(at = 0, frames = 960, count = atInput, ms = 1)
        t.add(at = 600_000, frames = 960, count = byGain, ms = 2)
        assertEquals(ClippedAt.INPUT, t.record.clippedAt)
        t.end(endFrames = 1_000_000)
        assertEquals(ClippedAt.BOTH, t.record.clippedAt)
    }
}
