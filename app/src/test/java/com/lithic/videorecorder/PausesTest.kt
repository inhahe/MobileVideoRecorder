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
        assertEquals(0L, p.framesBefore(479_999))
        assertNull(p.framesBefore(480_000))
        assertEquals(240_000L, p.framesBefore(720_000)) // the first frame after it
        assertNull(p.framesBefore(1_000_000))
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
        assertNull(p.framesBefore(2_000_000))
        assertEquals(listOf(0L until 480_000L), p.keptFrames(0, 2_000_000))
        assertEquals(3 * second, p.pausedNanos(13 * second))
        p.end(14 * second, 672_000)
        assertFalse(p.paused)
        assertEquals(4 * second, p.pausedNanos(100 * second))
    }

    @Test
    fun aPauseGoesByTheSoundsFramesAlways() {
        val p = Pauses()
        assertTrue(runCatching { p.begin(10 * second, -1) }.isFailure)
        assertTrue(p.isEmpty)
        p.begin(10 * second, 480_000)
        assertTrue(runCatching { p.end(12 * second, -1) }.isFailure)
        assertTrue(p.paused)
    }

    // --- the picture ---------------------------------------------------------------------------

    /** 48 kHz sound, frame 0 captured at [base]: a clock started at the picture's first frame, 5 ms later. */
    private val base = 1_000_000_000_000L
    private fun startedClock(): SoundClock = SoundClock(48_000).apply {
        observe(0, base)
        start(base + 5_000_000L)
    }

    /** Frame [k] of 30 fps picture, captured 5 ms past each 33.3 ms. */
    private fun capturedAt(k: Int) = base + 5_000_000L + k * 33_333_333L

    @Test
    fun thePictureAfterAPauseWaitsForAKeyframeAndAsksAgainForOne() {
        val pauses = Pauses().apply {
            begin(1 * second, 48_000) // 1 s in
            end(2 * second, 96_000) // 2 s in
        }
        var asked = 0
        val gate = PictureGate(pauses) { asked++ }
        val clock = startedClock()
        val placed = (0 until 90).map { k -> gate.place(capturedAt(k), capturedAt(0), clock, keyFrame = k == 0 || k == 75) }
        // Before the pause, each frame at its own time.
        assertEquals(0L, placed[0])
        assertEquals(966_667L, placed[29])
        // Captured in the pause (1.0 to 2.0 s): left out.
        assertTrue((30 until 60).all { placed[it] == null })
        // After it, frames that lean on what isn't in the file are left out until a keyframe,
        // which is asked for at the first of them and again ten frames on.
        assertTrue((60 until 75).all { placed[it] == null })
        assertEquals(2, asked)
        // The keyframe, captured 2.5 s in, goes 1.5 s in: the second paused is closed up.
        assertEquals(1_500_000L, placed[75])
        assertEquals(1_533_333L, placed[76])
    }

    @Test
    fun thePictureKeepsItsOrderWhenTheTimelineStepsBack() {
        val gate = PictureGate(Pauses()) {}
        assertEquals(1_000L, gate.place(base + 1_000_000L, base, clock = null, keyFrame = true))
        // The next comes 1 us earlier by the timeline: it goes just after the one before.
        assertEquals(1_001L, gate.place(base + 999_000L, base, clock = null, keyFrame = false))
        assertEquals(34_333L, gate.place(base + 34_333_000L, base, clock = null, keyFrame = false))
    }

    // --- the sound as it leaves the hold-back -------------------------------------------------

    /**
     * 4000 frames delivered (mono, each frame's two bytes its delivered index), through a hold-back
     * of 1000 into a cut of pauses; a gap of [gapFrames] of lost sound found just before delivered
     * frame [gapAt], and confirmed [confirmAfter] frames later. Returns what came out, contiguous
     * runs merged: "s<from>-<until>" for sound (delivered indexes), "z<frames>" for silence.
     */
    private fun throughHoldBack(pauses: Pauses, gapAt: Long, gapFrames: Long, confirmAfter: Long): List<String> {
        val out = ArrayList<String>()
        fun sound(from: Int, until: Int) {
            val last = out.lastOrNull()
            if (last != null && last.startsWith("s") && last.substringAfter('-').toInt() == from) {
                out[out.size - 1] = last.substringBefore('-') + "-" + until
            } else {
                out.add("s$from-$until")
            }
        }
        val cut = PauseCut(2, pauses, next = 0, out = { data, offset, length ->
            val first = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            sound(first, first + length / 2)
        }, outSilence = { frames -> out.add("z$frames") })
        val delay = SoundDelay(2, holdFrames = 1_000, startFrames = 0,
            out = { data, offset, length -> cut.sound(data, offset, length) },
            silence = { frames -> cut.silence(frames) })
        for (start in 0 until 4_000 step 100) {
            delay.add(start.toLong(), ByteArray(200) { i -> ((start + i / 2) shr (if (i % 2 == 0) 8 else 0)).toByte() })
            if (start + 100L == gapAt + confirmAfter) delay.gap(gapAt, gapFrames)
        }
        delay.flush()
        return out
    }

    /** Paused from capture frame 1000 to 3000. */
    private fun pausedFrom1000To3000() = Pauses().apply {
        begin(1 * second, 1_000)
        end(3 * second, 3_000)
    }

    @Test
    fun silenceForSoundLostInAPauseIsLeftOutWithIt() {
        // 200 frames lost just before delivered frame 1500, in the pause; confirmed 1000 later.
        // Capture frames: delivered 0-1499 at 0-1499, the silence 1500-1699, delivered 1500 on
        // from 1700; the pause leaves out 1000-2999, which is delivered 1000-2799.
        assertEquals(listOf("s0-1000", "s2800-4000"), throughHoldBack(pausedFrom1000To3000(), gapAt = 1_500, gapFrames = 200, confirmAfter = 1_000))
    }

    @Test
    fun soundLostJustBeforeAPauseIsPlacedWhereItWas() {
        // 200 frames lost before delivered frame 900, confirmed only once the pause has begun:
        // the silence is at capture frames 900-1099, so half of it is before the pause, and the
        // pause's end, capture frame 3000, is delivered frame 2800.
        assertEquals(listOf("s0-900", "z100", "s2800-4000"), throughHoldBack(pausedFrom1000To3000(), gapAt = 900, gapFrames = 200, confirmAfter = 1_000))
    }

    @Test
    fun withoutPausesEverythingGoesThrough() {
        assertEquals(listOf("s0-1500", "z200", "s1500-4000"), throughHoldBack(Pauses(), gapAt = 1_500, gapFrames = 200, confirmAfter = 1_000))
    }
}
