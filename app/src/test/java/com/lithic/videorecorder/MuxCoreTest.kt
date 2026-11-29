package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class MuxCoreTest {

    /** A file that records what it was given, as "track:pts" (k for a keyframe). */
    private class FakePart : Mp4Part<String> {
        val tracks = ArrayList<String>()
        val samples = ArrayList<String>()
        var started = false
        var stopped = false
        var released = false

        override fun addTrack(format: String): Int {
            check(!started) { "track added after start" }
            tracks.add(format)
            return tracks.size - 1
        }

        override fun start() {
            started = true
        }

        override fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
            check(started) { "sample before start" }
            samples.add("${tracks[track]}:$ptsUs" + if (keyFrame) "k" else "")
        }

        override fun stop() {
            stopped = true
        }

        override fun release() {
            released = true
        }
    }

    private val parts = ArrayList<FakePart>()
    private val frameUs = 33_333L
    private val core = MuxCore(openPart = { FakePart().also { parts.add(it) } }, frameUs = frameUs)
    private val part get() = parts.single()
    private fun data() = ByteBuffer.wrap(ByteArray(100))

    @Test
    fun theFileWaitsForTheSoundsFirstSample() {
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        core.writeVideo(data(), 0, keyFrame = true)
        core.writeVideo(data(), 33_333, keyFrame = false)
        assertTrue("nothing opened before a sound sample", parts.isEmpty())
        core.writeAudio(data(), 0)
        assertEquals(listOf("v", "a"), part.tracks)
        assertEquals(listOf("v:0k", "v:33333", "a:0"), part.samples)
    }

    @Test
    fun soundThatNeverCameLeavesNoEmptyTrack() {
        // The encoder reported its format, but no sample: a track with none would spoil the file.
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        core.writeVideo(data(), 0, keyFrame = true)
        core.noAudio()
        core.writeVideo(data(), 33_333, keyFrame = false)
        assertTrue(core.finish())
        assertEquals(listOf("v"), part.tracks)
        assertEquals(listOf("v:0k", "v:33333"), part.samples)
        assertTrue(part.stopped && part.released)
    }

    @Test
    fun soundWaitsForThePictureToReachIt() {
        start()
        core.writeAudio(data(), 21_333) // ahead of the picture, at 0
        assertEquals(listOf("v:0k", "a:0"), part.samples)
        core.writeVideo(data(), 33_333, keyFrame = false)
        assertEquals(listOf("v:0k", "a:0", "v:33333", "a:21333"), part.samples)
    }

    @Test
    fun soundPastThePicturesEndIsLeftOut() {
        start()
        core.writeVideo(data(), 33_333, keyFrame = false) // the last frame: the picture ends at 66 666
        for (pts in listOf(21_333L, 42_666L, 64_000L, 85_333L, 106_666L)) core.writeAudio(data(), pts)
        assertTrue(core.finish())
        assertEquals(
            listOf("v:0k", "a:0", "v:33333", "a:21333", "a:42666", "a:64000"),
            part.samples,
        )
        assertEquals(66_666L, core.videoEndUs + frameUs)
    }

    @Test
    fun aFinishWithoutSoundStillWritesThePicture() {
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        core.writeVideo(data(), 0, keyFrame = true)
        assertTrue(core.finish())
        assertEquals(listOf("v"), part.tracks)
        assertEquals(listOf("v:0k"), part.samples)
    }

    @Test
    fun aTakeWithNoPictureOpensNoFile() {
        core.setVideoFormat("v")
        assertFalse(core.finish())
        assertTrue(parts.isEmpty())
    }

    @Test
    fun thePictureStopsWaitingForSoundThatIsLate() {
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        var pts = 0L
        while (parts.isEmpty() && pts < 20_000_000L) {
            core.writeVideo(data(), pts, keyFrame = pts == 0L)
            pts += frameUs
        }
        assertTrue("started without the sound after 10 s", pts in 10_000_000L..10_100_000L)
        assertTrue(core.soundAbandoned)
        assertEquals(listOf("v"), part.tracks)
        core.writeAudio(data(), pts) // too late: left out
        assertFalse(part.samples.any { it.startsWith("a") })
    }

    @Test
    fun aStalledPictureDoesNotHoldTheSoundForEver() {
        start()
        var pts = 0L
        while (part.samples.size < 3) {
            pts += 21_333
            core.writeAudio(data(), pts)
        }
        // Once the sound was 30 s ahead, it began to be written anyway.
        assertTrue(pts in 30_000_000L..30_100_000L)
    }

    /** Video and sound formats in, the first frame and the first sound sample at 0. */
    private fun start() {
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        core.writeVideo(data(), 0, keyFrame = true)
        core.writeAudio(data(), 0)
        assertEquals(listOf("v:0k", "a:0"), part.samples)
    }
}
