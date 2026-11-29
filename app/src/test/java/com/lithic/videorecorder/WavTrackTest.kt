package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WavTrackTest {

    /** A WAV part that keeps its bytes; fails writes after [failAfter] bytes, if given. */
    private class FakePart(val failAfter: Int? = null) : WavPart {
        val bytes = java.io.ByteArrayOutputStream()
        var finished = false
        var aborted = false

        override fun write(data: ByteArray, offset: Int, length: Int) {
            if (failAfter != null && bytes.size() + length > failAfter) throw IOException("card removed")
            bytes.write(data, offset, length)
        }

        override fun truncate(frames: Long) {
            val keep = (frames * FRAME).toInt()
            if (bytes.size() > keep) {
                val all = bytes.toByteArray()
                bytes.reset()
                bytes.write(all, 0, keep)
            }
        }

        override fun finish() {
            finished = true
        }

        override fun abort() {
            aborted = true
        }
    }

    companion object {
        const val FRAME = 4 // 16-bit stereo
    }

    private val parts = ArrayList<FakePart>()

    private fun track(partBytes: Long = WavTrack.MAX_PART_BYTES, failAfter: Int? = null) =
        WavTrack(open = { n -> assertEquals(parts.size, n); FakePart(failAfter).also { parts.add(it) } }, frameBytes = FRAME, partBytes = partBytes)

    private fun frames(n: Int, from: Int = 0) = ByteArray(n * FRAME) { ((from * FRAME + it) % 251).toByte() }

    @Test
    fun aFullPartGoesOnInTheNext() {
        val wav = track(partBytes = 10L * FRAME)
        wav.start()
        wav.write(frames(25), 0, 25 * FRAME)
        assertEquals(3, wav.parts)
        assertEquals(listOf(40, 40, 20), parts.map { it.bytes.size() })
        assertTrue(parts[0].finished && parts[1].finished)
        // The parts together are the sound, unbroken.
        val joined = parts.flatMap { it.bytes.toByteArray().toList() }
        assertEquals(frames(25).toList(), joined)
        wav.finish(endFrames = -1)
        assertTrue(parts[2].finished)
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
        assertTrue(wav.error is IOException)
        assertTrue("what it got is kept", parts[0].finished)
        assertEquals(20, parts[0].bytes.size())
        wav.finish(endFrames = 100) // nothing left to finish
    }

    @Test
    fun aPartWhoseFirstWriteFailsIsDeleted() {
        val wav = track(failAfter = 0)
        wav.start()
        wav.write(frames(5), 0, 5 * FRAME)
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
        assertEquals(data.copyOfRange(2 * FRAME, 6 * FRAME).toList(), parts[0].bytes.toByteArray().toList())
    }
}
