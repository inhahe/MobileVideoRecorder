package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

class SoundClockTest {

    private val rate = 48_000
    private val t0 = 7_000_000_000_000L // some hours into the phone's uptime
    private val second = 1_000_000_000L

    @Test
    fun countsFramesFromTheFirstReading() {
        val clock = SoundClock(rate)
        assertFalse(clock.anchored)
        clock.observe(delivered = 4_800, nanos = t0)
        assertTrue(clock.anchored)
        // The frame captured 0.1 s before the reading's is 4800 frames before it: frame 0.
        assertEquals(0L, clock.start(t0 - 100_000_000L))
        assertEquals(100_000L, clock.fileUsAt(t0))
        assertEquals(1_100_000L, clock.fileUsAt(t0 + second))
    }

    @Test
    fun keepsAnHourInRange() {
        val clock = SoundClock(96_000)
        clock.observe(0, t0)
        clock.start(t0)
        assertEquals(3_600_000_000L, clock.fileUsAt(t0 + 3_600 * second))
    }

    @Test(expected = IllegalStateException::class)
    fun refusesUseBeforeAReading() {
        SoundClock(rate).start(t0)
    }

    @Test
    fun startMakesThePicturesFirstFrameTimeZero() {
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        assertNull(clock.fileUsAt(t0))
        // The picture starts 0.25 s into the sound: the frame captured then is frame 12 000.
        assertEquals(12_000L, clock.start(t0 + 250_000_000L))
        assertEquals(0L, clock.fileUsAt(t0 + 250_000_000L))
        assertEquals(1_000_000L, clock.fileUsAt(t0 + 1_250_000_000L))
    }

    @Test
    fun theStartMayComeBeforeTheFirstFrame() {
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        assertEquals(-4_800L, clock.start(t0 - 100_000_000L)) // 0.1 s of silence to put first
    }

    /**
     * Feeds [clock] a reading every 20 ms of real time from [fromS] to [toS] seconds, for a sound
     * running [ppm] parts per million fast, with [jitterNs] of noise on each reading's time, and
     * [lostFrames] frames of sound lost at [lossAtS]: nothing is delivered for that long, then the
     * count goes on where it was. Returns the gaps the readings made, with when they were found.
     */
    private fun feed(
        clock: SoundClock,
        fromS: Double,
        toS: Double,
        ppm: Double = 0.0,
        jitterNs: Long = 0,
        lossAtS: Double = Double.MAX_VALUE,
        lostFrames: Long = 0,
        random: Random = Random(1),
    ): List<Pair<Double, SoundClock.Gap>> {
        val gaps = ArrayList<Pair<Double, SoundClock.Gap>>()
        val resumeS = lossAtS + lostFrames.toDouble() / rate
        var s = fromS
        while (s < toS) {
            if (s >= lossAtS && s < resumeS) {
                s += 0.02 // nothing delivered, nothing read
                continue
            }
            val captured = (s * rate * (1 + ppm / 1e6)).roundToLong()
            val delivered = if (s >= resumeS) captured - lostFrames else captured
            val noise = if (jitterNs > 0) random.nextLong(-jitterNs, jitterNs + 1) else 0L
            clock.observe(delivered, t0 + (s * second).roundToLong() + noise)?.let { gaps.add(s to it) }
            s += 0.02
        }
        return gaps
    }

    @Test
    fun thePictureFollowsASoundClockThatRunsFast() {
        // A USB mic whose clock runs 100 ppm fast: in 10 minutes it delivers 60 ms more sound.
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 600.0, ppm = 100.0).isEmpty())
        val fileUs = clock.fileUsAt(t0 + 600 * second)!!
        // A frame captured 600 s in goes where the sound captured then is: 600.06 s of sound in.
        assertTrue("at $fileUs", abs(fileUs - 600_060_000L) < 500)
    }

    @Test
    fun jitteryReadingsMakeNoGaps() {
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 120.0, jitterNs = 2_000_000L).isEmpty())
        val fileUs = clock.fileUsAt(t0 + 120 * second)!!
        assertTrue("at $fileUs", abs(fileUs - 120_000_000L) < 300)
    }

    @Test
    fun lostSoundIsFoundAndFilledWithSilence() {
        // 150 ms of sound never arrived, 10 s in.
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        val gaps = feed(clock, 0.02, 30.0, jitterNs = 300_000L, lossAtS = 10.0, lostFrames = 7_200)
        assertEquals(1, gaps.size)
        val (atS, gap) = gaps.single()
        assertTrue("found at $atS s", atS in 10.15..11.7)
        assertTrue("${gap.frames} frames", abs(gap.frames - 7_200) <= 48) // within a millisecond
        // Placed where the sound was lost, 10 s of it in, to within a buffer's read after.
        assertTrue("at ${gap.atDelivered}", gap.atDelivered - 480_000L in 0..960)
        // The line through the readings is the same after the gap: the picture keeps its place.
        assertTrue(abs(clock.fileUsAt(t0 + 20 * second)!! - 20_000_000L) < 1_000)
    }

    @Test
    fun aStrayReadingAfterTheLossDoesNotMoveIt() {
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 10.0).isEmpty())
        // 100 ms lost at 10 s; the readings after it are off by that, but for one stray reading.
        val gaps = ArrayList<SoundClock.Gap>()
        var s = 10.1
        while (s < 12.0) {
            val delivered = ((s - 0.1) * rate).roundToLong()
            val stray = abs(s - 10.5) < 0.005 // reads as if nothing had been lost
            val nanos = t0 + (s * second).roundToLong() - if (stray) 100_000_000L else 0L
            clock.observe(delivered, nanos)?.let { gaps.add(it) }
            s += 0.02
        }
        assertEquals(1, gaps.size)
        assertTrue("at ${gaps.single().atDelivered}", gaps.single().atDelivered - 480_000L in 0..960)
    }

    @Test
    fun aStallPlacesTheLossAtItsEnd() {
        // Capture stops reading for 1.5 s from 10 s in: the 1 s buffer fills, then 0.5 s is lost.
        // Delivered frames run on unbroken; their time jumps 0.5 s after frame 528 000.
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 10.0).isEmpty())
        val gaps = ArrayList<SoundClock.Gap>()
        var s = 11.5
        while (s < 14.0) {
            val delivered = ((s - 0.5) * rate).roundToLong()
            clock.observe(delivered, t0 + (s * second).roundToLong())?.let { gaps.add(it) }
            s += 0.02
        }
        assertEquals(1, gaps.size)
        assertTrue("${gaps.single().frames} frames", abs(gaps.single().frames - 24_000) <= 48)
        assertTrue("at ${gaps.single().atDelivered}", gaps.single().atDelivered - 528_000L in 0..960)
    }

    @Test
    fun aSecondGapRightAfterTheFirstIsPlacedByItsOwnReadings() {
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 10.0).isEmpty())
        // 50 ms lost at 10 s, and another 50 ms lost the moment the first gap is confirmed: the
        // readings that confirmed it are off the old line by just as much as the new gap.
        val gaps = ArrayList<SoundClock.Gap>()
        var lostS = 0.05
        var secondLossS = 0.0
        var s = 10.05
        while (s < 14.0) {
            clock.observe(((s - lostS) * rate).roundToLong(), t0 + (s * second).roundToLong())?.let { gap ->
                gaps.add(gap)
                if (gaps.size == 1) {
                    secondLossS = s
                    lostS = 0.1
                    s += 0.05 // nothing delivered, nothing read
                }
            }
            s += 0.02
        }
        assertEquals(2, gaps.size)
        assertTrue("first at ${gaps[0].atDelivered}", gaps[0].atDelivered - 480_000L in 0..960)
        // The second: where delivery stopped, at the reading that confirmed the first.
        val stopped = ((secondLossS - 0.05) * rate).roundToLong()
        assertTrue("second at ${gaps[1].atDelivered}, not ${stopped}", gaps[1].atDelivered - stopped in 0..1_920)
    }

    @Test
    fun soundTimedLateIsCut() {
        // The first reading (an estimate, say) put the sound 30 ms later than it was captured.
        val clock = SoundClock(rate)
        clock.observe(0, t0 + 30_000_000L)
        clock.start(t0 + 30_000_000L)
        val gaps = feed(clock, 0.02, 5.0)
        assertEquals(1, gaps.size)
        assertTrue("${gaps.single().second.frames} frames", abs(gaps.single().second.frames + 1_440) <= 48)
    }

    @Test
    fun aStrayFirstReadingIsReplacedBeforeTheStart() {
        val clock = SoundClock(rate)
        clock.observe(0, t0 + 40_000_000L) // 40 ms off
        assertTrue(feed(clock, 0.02, 1.5).isEmpty())
        // Frame 0 was captured at t0, not 40 ms later.
        assertTrue(abs(clock.start(t0)) <= 48)
    }

    @Test
    fun aSmallStepIsAbsorbedNotPadded() {
        // 4 ms lost: under the 10 ms it takes to make a gap; the line takes it in instead.
        val clock = SoundClock(rate)
        clock.observe(0, t0)
        clock.start(t0)
        assertTrue(feed(clock, 0.02, 20.0, lossAtS = 5.0, lostFrames = 192).isEmpty())
    }
}
