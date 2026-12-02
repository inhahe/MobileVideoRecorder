package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WavTrackTest {

    /** A WAV part that keeps its bytes; fails writes after [failAfter] bytes, if given. */
    private class FakePart(
        val failAfter: Int? = null,
        val finishError: Throwable? = null,
        val truncateError: Throwable? = null,
        /** Past this many bytes, writes are refused as FAT32 refuses a file of 4 GiB. */
        val refuseFrom: Int? = null,
        /** Writes wait on this: the card stalled. */
        val stall: java.util.concurrent.CountDownLatch? = null,
    ) : WavPart {
        val bytes = java.io.ByteArrayOutputStream()
        var finished = false
        var aborted = false

        override fun write(data: ByteArray, offset: Int, length: Int) {
            stall?.await()
            if (failAfter != null && bytes.size() + length > failAfter) throw IOException("card removed")
            if (refuseFrom != null && bytes.size() + length > refuseFrom) throw IOException("write failed: EFBIG (File too large)")
            bytes.write(data, offset, length)
        }

        override fun truncate(frames: Long) {
            truncateError?.let { throw it }
            val keep = (frames * FRAME).toInt()
            if (bytes.size() > keep) {
                val all = bytes.toByteArray()
                bytes.reset()
                bytes.write(all, 0, keep)
            }
        }

        /** What the card turns out to be, when asked: null if it can't be told. */
        var grows: Boolean? = false
        var asked = 0

        override fun canGrowPastFat32(): Boolean? {
            asked++
            return grows
        }

        override fun finish() {
            finished = true
            finishError?.let { throw it }
        }

        override fun abort() {
            aborted = true
        }
    }

    companion object {
        const val FRAME = 4 // 16-bit stereo
        const val QUEUE = 1L shl 20
    }

    private val parts = ArrayList<FakePart>()

    /** A WAV of parts of [partBytes] on a card ([card]), or off one (no [partBytes]: one file). */
    private fun track(
        partBytes: Long? = null,
        failAfter: Int? = null,
        grows: Boolean? = false,
        card: CardAnswer? = partBytes?.let { CardAnswer(null) },
    ) = WavTrack(
        open = { n -> assertEquals(parts.size, n); FakePart(failAfter).also { it.grows = grows; parts.add(it) } },
        frameBytes = FRAME, maxQueuedBytes = QUEUE,
        card = card,
        partBytes = partBytes ?: WavTrack.FAT32_PART_BYTES,
    )

    @Test
    fun aFullPartThatFailsToFinishEndsTheWav() {
        val removed = IOException("card removed")
        val wav = WavTrack(open = { n -> FakePart(finishError = removed.takeIf { n == 0 }).also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = QUEUE, card = CardAnswer(null), partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(15), 0, 15 * FRAME)
        wav.finish(-1) // nothing left to finish
        assertEquals(removed, wav.error)
        assertEquals("no part after it", 1, parts.size)
        assertEquals(10L, wav.frames)
    }

    @Test
    fun aStalledCardDoesntHoldUpWhoHandsOverTheSound() {
        // The capture thread hands the sound over and goes back to its input; the card catches up.
        // (The card comes back by itself after a while, so that a WAV written in place can't hang.)
        val stall = java.util.concurrent.CountDownLatch(1)
        val cameBack = java.util.concurrent.atomic.AtomicBoolean(false)
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(2_000)
            cameBack.set(true)
            stall.countDown()
        }
        val wav = WavTrack(open = { FakePart(stall = stall).also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = QUEUE, card = null)
        wav.start()
        repeat(3) { wav.write(frames(5, from = 5 * it), 0, 5 * FRAME) }
        assertTrue("handed over without waiting for the card", !cameBack.get())
        stall.countDown()
        wav.finish(-1)
        assertEquals(frames(15).toList(), parts[0].bytes.toByteArray().toList())
    }

    @Test(timeout = 20_000)
    fun soundTheCardFallsBehindWithIsLetGoForSilenceNotWaitedOn() {
        // Waiting would hold up the capture thread, and with it the video's own sound.
        val stall = java.util.concurrent.CountDownLatch(1)
        val wav = WavTrack(open = { FakePart(stall = stall).also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = 7L * FRAME, card = null)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME) // taken: the card stalls on it
        wav.write(frames(5, from = 5), 0, 5 * FRAME) // the queue too full for it: let go
        wav.write(frames(2, from = 10), 0, 2 * FRAME) // room for this: after the silence owed
        stall.countDown()
        wav.finish(-1)
        assertNull(wav.error)
        assertEquals((frames(5) + ByteArray(5 * FRAME) + frames(2, from = 10)).toList(), parts[0].bytes.toByteArray().toList())
        assertEquals(5L, wav.silencedFrames)
        assertEquals("in step with the video", 12L, wav.frames)
    }

    @Test(timeout = 20_000)
    fun soundLetGoAtTheEndIsSilenceToTheEnd() {
        val stall = java.util.concurrent.CountDownLatch(1)
        val wav = WavTrack(open = { FakePart(stall = stall).also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = 5L * FRAME, card = null)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
        wav.write(frames(3, from = 5), 0, 3 * FRAME) // let go: the take ends before the card catches up
        stall.countDown()
        wav.finish(-1)
        assertEquals((frames(5) + ByteArray(3 * FRAME)).toList(), parts[0].bytes.toByteArray().toList())
        assertEquals(3L, wav.silencedFrames)
    }

    @Test
    fun aCardWronglyBelievedToHoldBigFilesGoesBackToParts() {
        // Believed (a memory gone wrong, say), and the try passing, but its part is refused past
        // FAT32's size: the refusal is the backstop.
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(true) { remembered.add(it) }
        val wav = WavTrack(
            open = { FakePart(refuseFrom = 10 * FRAME).also { it.grows = true; parts.add(it) } },
            frameBytes = FRAME, maxQueuedBytes = QUEUE, card = card, partBytes = 10L * FRAME,
        )
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertNull(wav.error)
        assertEquals(listOf(40, 40, 20), parts.map { it.bytes.size() })
        assertEquals(frames(25).toList(), parts.flatMap { it.bytes.toByteArray().toList() })
        assertEquals(false, card.bigFiles)
        assertEquals("kept so for the card's later takes", listOf(false), remembered)
    }

    @Test
    fun aCardThatHoldsBigFilesKeepsTheWavInOne() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(null) { remembered.add(it) }
        val wav = track(partBytes = 10L * FRAME, grows = true, card = card)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(1, wav.parts)
        assertEquals(100, parts[0].bytes.size())
        assertEquals(1, parts[0].asked)
        // What it found is the card's: the take's MP4 needn't ask, nor the card's later takes.
        assertEquals(true, card.bigFiles)
        assertEquals(listOf(true), remembered)
    }

    @Test
    fun offACardTheWavIsOneFile() {
        val wav = WavTrack(open = { FakePart().also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = QUEUE, card = null, partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(1, wav.parts)
        assertEquals(0, parts[0].asked)
        // All of it, in that one file.
        assertNull(wav.error)
        assertEquals(100, parts[0].bytes.size())
    }

    @Test
    fun aLastPartThatCantBeCutIsStillFinished() {
        // Its file closed, its header true to what it holds; the error still told.
        val failed = IOException("I/O error")
        val wav = WavTrack(open = { FakePart(truncateError = failed).also { parts.add(it) } }, frameBytes = FRAME, maxQueuedBytes = QUEUE, card = null)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
        assertEquals(failed, runCatching { wav.finish(endFrames = 3) }.exceptionOrNull())
        assertTrue(parts[0].finished)
    }

    @Test
    fun aCardBelievedToHoldBigFilesIsStillTriedAtThePartsEnd() {
        // Its mount said so, an earlier take found out, or the take's MP4 did, hours ago: the try
        // confirms it, at a few bytes' growth.
        val card = CardAnswer(null)
        val wav = track(partBytes = 10L * FRAME, grows = true, card = card)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
        card.found(true)
        wav.write(frames(20, from = 5), 0, 20 * FRAME)
        wav.finish(-1)
        assertEquals(1, wav.parts)
        assertEquals(1, parts[0].asked)
    }

    @Test
    fun aBelievedYesTheTryBeliesGoesBackToParts() {
        // A storage layer that caches writes would take them past 4 GiB and refuse them only at
        // their close: the try, refused at once, is the card's own word.
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(true) { remembered.add(it) }
        val wav = track(partBytes = 10L * FRAME, grows = false, card = card)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(3, wav.parts)
        assertEquals(false, card.bigFiles)
        assertEquals(listOf(false), remembered)
    }

    @Test
    fun aBelievedYesStandsWhenTheTryCantTell() {
        val told = ArrayList<Boolean>()
        val wav = track(partBytes = 10L * FRAME, grows = null, card = CardAnswer(true, noAnswer = { _, yesStands -> told.add(yesStands) }))
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(1, wav.parts)
        assertEquals("the log says so, not that it splits", listOf(true), told)
    }

    @Test
    fun aWavWhoseFirstPartCantBeMadeLeavesNoWritingBehind() {
        fun writers() = Thread.getAllStackTraces().keys.count { it.name == "wav-writer" && it.isAlive }
        val before = writers()
        val refused = IOException("Recordings can't be made")
        val wav = WavTrack(open = { throw refused }, frameBytes = FRAME, maxQueuedBytes = QUEUE, card = null)
        assertEquals(refused, runCatching { wav.start() }.exceptionOrNull())
        assertEquals("its thread has ended", before, writers())
    }

    @Test
    fun aCardKnownToBeFat32IsNotAskedAndSplits() {
        val wav = track(partBytes = 10L * FRAME, grows = true, card = CardAnswer(false))
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(3, wav.parts)
        assertEquals(0, parts.sumOf { it.asked })
    }

    @Test
    fun aTryThatCantTellSplitsAndIsMadeAgainAtTheNextPart() {
        val told = ArrayList<Boolean>()
        val card = CardAnswer(null, noAnswer = { _, yesStands -> told.add(yesStands) })
        val wav = track(partBytes = 10L * FRAME, grows = null, card = card)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(-1)
        assertEquals(3, wav.parts)
        assertEquals(listOf(1, 1, 0), parts.map { it.asked })
        assertNull("nothing learnt of the card", card.bigFiles)
        assertEquals("the log told each time that it splits", listOf(false, false), told)
    }

    private fun frames(n: Int, from: Int = 0) = ByteArray(n * FRAME) { ((from * FRAME + it) % 251).toByte() }

    @Test
    fun aFullPartGoesOnInTheNext() {
        val wav = track(partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(endFrames = -1)
        assertEquals(3, wav.parts)
        assertEquals(listOf(40, 40, 20), parts.map { it.bytes.size() })
        assertTrue(parts.all { it.finished })
        // The parts together are the sound, unbroken.
        val joined = parts.flatMap { it.bytes.toByteArray().toList() }
        assertEquals(frames(25).toList(), joined)
        assertEquals(25L, wav.frames)
    }

    @Test
    fun theEndIsCutInTheLastPart() {
        val wav = track(partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        wav.finish(endFrames = 23) // the picture ended 23 frames in: the third part keeps 3
        assertEquals(12, parts[2].bytes.size())
        assertTrue(parts[2].finished)
    }

    @Test
    fun aPartStartedAfterTheEndIsDeleted() {
        val wav = track(partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(12), 0, 12 * FRAME)
        wav.finish(endFrames = 9)
        assertTrue(parts[1].aborted)
    }

    @Test
    fun aFailedWriteEndsTheWavNotTheTake() {
        val wav = track(failAfter = 8 * FRAME)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
        wav.write(frames(5), 0, 5 * FRAME) // fails: no throw
        wav.write(frames(5), 0, 5 * FRAME) // ignored
        wav.finish(endFrames = 100) // nothing left to finish
        assertTrue(wav.error is IOException)
        assertTrue("what it got is kept", parts[0].finished)
        assertEquals(20, parts[0].bytes.size())
    }

    @Test
    fun aPartWhoseFirstWriteFailsIsDeleted() {
        val wav = track(failAfter = 0)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
        wav.finish(-1)
        assertTrue(wav.error is IOException)
        assertTrue("an empty WAV isn't kept", parts.single().aborted)
    }

    @Test
    fun aWavThatGotNoSoundIsDeleted() {
        val wav = track()
        wav.start()
        wav.finish(endFrames = 10)
        assertTrue(parts.single().aborted)
        assertNull(wav.error)
    }

    @Test
    fun writesFromAnOffset() {
        val wav = track()
        wav.start()
        val data = frames(6)
        wav.write(data, 2 * FRAME, 4 * FRAME)
        wav.finish(-1)
        assertEquals(data.copyOfRange(2 * FRAME, 6 * FRAME).toList(), parts[0].bytes.toByteArray().toList())
    }
}
