package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Test

class SoundDelayTest {

    /** What came out, as "s<from>-<to>" for sound (delivered frames) and "z<frames>" for silence. */
    private val output = ArrayList<String>()

    /** Mono 16-bit, each frame's two bytes holding its own delivered index (mod 256, twice). */
    private val frameBytes = 2

    private val delay = SoundDelay(
        frameBytes,
        holdFrames = 25,
        startFrames = 0,
        out = { data, offset, length ->
            val first = data[offset].toInt() and 0xFF
            output.add("s$first-${first + length / frameBytes}")
        },
        silence = { frames -> output.add("z$frames") },
    )

    private fun chunk(start: Int, frames: Int) = ByteArray(frames * frameBytes) { ((start + it / frameBytes) and 0xFF).toByte() }

    private fun add(start: Int, frames: Int = 10) = delay.add(start.toLong(), chunk(start, frames))

    @Test
    fun soundGoesOnOnlyOnceOldEnough() {
        add(0)
        add(10)
        assertEquals(emptyList<String>(), output) // 20 frames held: within the 25
        add(20)
        assertEquals(listOf("s0-10"), output) // 30 held: the oldest goes on
        delay.flush()
        assertEquals(listOf("s0-10", "s10-20", "s20-30"), output)
    }

    @Test
    fun theStartGoesOnAtOnceAndTheHoldBuildsUpAfter() {
        val out = ArrayList<String>()
        val starting = SoundDelay(frameBytes, holdFrames = 25, startFrames = 15, out = { data, offset, length ->
            val first = data[offset].toInt() and 0xFF
            out.add("s$first-${first + length / frameBytes}")
        }, silence = {})
        starting.add(0, chunk(0, 10))
        assertEquals(listOf("s0-10"), out) // at once: the MP4 waits for the first sound
        starting.add(10, chunk(10, 10))
        assertEquals(listOf("s0-10", "s10-20"), out) // 15 frames weren't out yet
        starting.add(20, chunk(20, 10))
        starting.add(30, chunk(30, 10))
        assertEquals(listOf("s0-10", "s10-20"), out) // now held: 20 frames, within 25
        starting.add(40, chunk(40, 10))
        assertEquals(listOf("s0-10", "s10-20", "s20-30"), out)
    }

    @Test
    fun silenceGoesWhereTheSoundWasLost() {
        add(0)
        add(10)
        add(20) // frames 0-9 have gone on
        delay.gap(at = 15, frames = 5)
        delay.flush()
        assertEquals(listOf("s0-10", "s10-15", "z5", "s15-20", "s20-30"), output)
    }

    @Test
    fun aGapAtAChunksStartGoesBeforeIt() {
        add(0)
        add(10)
        delay.gap(at = 10, frames = 3)
        delay.flush()
        assertEquals(listOf("s0-10", "z3", "s10-20"), output)
    }

    @Test
    fun aGapForSoundAlreadyGoneComesNext() {
        add(0)
        add(10)
        add(20) // 0-9 gone
        delay.gap(at = 4, frames = 2)
        delay.flush()
        assertEquals(listOf("s0-10", "z2", "s10-20", "s20-30"), output)
    }

    @Test
    fun aGapPastTheSoundSoFarWaitsForItsPlace() {
        // A reading counts frames captured but not yet read: the gap can be ahead of the sound.
        add(0)
        delay.gap(at = 15, frames = 2)
        delay.gap(at = 40, frames = 3)
        add(10)
        delay.flush()
        assertEquals(listOf("s0-10", "s10-15", "z2", "s15-20", "z3"), output)
    }

    @Test
    fun framesDeliveredTooManyAreLeftOutThere() {
        add(0)
        add(10)
        add(20)
        delay.gap(at = 15, frames = -8) // leaves out 15..22
        delay.flush()
        assertEquals(listOf("s0-10", "s10-15", "s23-30"), output)
    }
}
