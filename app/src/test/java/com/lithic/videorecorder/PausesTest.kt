package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PausesTest {

    private val second = 1_000_000_000L

    /** Paused from 10 s to 15 s (frames 480 000..720 000 at 48 kHz), and from 20 s to 21 s. */
    private fun twoPauses() = Pauses().apply {
        begin(10 * second, 480_000)
        end(15 * second, 720_000)
        begin(20 * second, 960_000)
        end(21 * second, 1_008_000)
    }

    @Test
    fun thePictureLeavesOutWhatIsInAPauseAndClosesTheGap() {
        val p = twoPauses()
        assertEquals(0L, p.nanosBefore(9 * second))
        assertNull(p.nanosBefore(12 * second))
        assertEquals(5 * second, p.nanosBefore(15 * second)) // the first frame after it
        assertEquals(5 * second, p.nanosBefore(19 * second))
        assertNull(p.nanosBefore(20 * second))
        assertEquals(6 * second, p.nanosBefore(30 * second))
    }

    @Test
    fun theSameBySoundFrames() {
        val p = twoPauses()
        assertEquals(0L, p.framesBefore(479_999))
        assertNull(p.framesBefore(480_000))
        assertEquals(240_000L, p.framesBefore(720_000))
        assertEquals(288_000L, p.framesBefore(2_000_000))
    }

    @Test
    fun theSoundKeepsWhatIsOutsideThePauses() {
        val p = twoPauses()
        assertEquals(listOf(0L until 1_000L), p.keptFrames(0, 1_000))
        assertEquals(emptyList<LongRange>(), p.keptFrames(500_000, 600_000))
        // A buffer across the first pause's end: only the part after it.
        assertEquals(listOf(720_000L until 721_000L), p.keptFrames(719_000, 721_000))
        // A buffer across both: the stretches between and after.
        assertEquals(listOf(470_000L until 480_000L, 720_000L until 960_000L, 1_008_000L until 1_010_000L), p.keptFrames(470_000, 1_010_000))
    }

    @Test
    fun aPauseStillOpenLeavesOutEverythingAfterItsStart() {
        val p = Pauses()
        p.begin(10 * second, 480_000)
        assertTrue(p.paused)
        assertNull(p.nanosBefore(100 * second))
        assertEquals(listOf(0L until 480_000L), p.keptFrames(0, 2_000_000))
        assertEquals(3 * second, p.pausedNanos(13 * second))
        p.end(14 * second, 672_000)
        assertFalse(p.paused)
        assertEquals(4 * second, p.pausedNanos(100 * second))
    }

    @Test
    fun withoutSoundOnlyTheTimesCount() {
        val p = Pauses()
        p.begin(10 * second, -1)
        p.end(12 * second, -1)
        assertEquals(2 * second, p.nanosBefore(13 * second))
        assertEquals(listOf(0L until 100L), p.keptFrames(0, 100)) // no frames to leave out
    }
}
