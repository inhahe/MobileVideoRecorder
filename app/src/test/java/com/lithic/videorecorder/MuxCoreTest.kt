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
        /** What [release] throws, if anything: the file couldn't be written. */
        var releaseError: Throwable? = null

        var probes = 0
        private var onAnswer: ((Boolean) -> Unit)? = null
        private var onNoAnswer: ((String) -> Unit)? = null

        /** What the card turns out to be: told once it is asked and this is set (its try has run). */
        var grows: Boolean? = null
            set(value) {
                field = value
                if (value != null) onAnswer?.invoke(value)
            }

        /** The try couldn't tell, for the reason [why]. */
        fun cantTell(why: String) = onNoAnswer?.invoke(why)

        override fun startFat32Probe(onAnswer: (Boolean) -> Unit, onNoAnswer: (why: String) -> Unit) {
            probes++
            this.onAnswer = onAnswer
            this.onNoAnswer = onNoAnswer
            grows?.let(onAnswer)
        }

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
            releaseError?.let { throw it }
        }
    }

    private val parts = ArrayList<FakePart>()
    private val frameUs = 33_333L
    private val core = MuxCore(openPart = { _ -> FakePart().also { parts.add(it) } }, frameUs = frameUs, card = null)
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
    fun aFileThatCantBeOpenedIsTriedOnce() {
        var attempts = 0
        val failing = MuxCore<String>(
            openPart = { _ -> attempts++; throw java.io.IOException("EPERM") },
            frameUs = frameUs,
            card = null,
        )
        failing.setVideoFormat("v")
        failing.setAudioFormat("a")
        failing.writeVideo(data(), 0, keyFrame = true)
        val first = runCatching { failing.writeAudio(data(), 0) }.exceptionOrNull()
        assertTrue(first is java.io.IOException)
        // Every later sample, and the finish, says the same without making another file.
        assertTrue(runCatching { failing.writeVideo(data(), 33_333, keyFrame = false) }.exceptionOrNull() === first)
        assertTrue(runCatching { failing.finish() }.exceptionOrNull() === first)
        assertEquals(1, attempts)
        assertEquals(0, failing.parts)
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

    /** A core whose files are full after two 100-byte samples (each counts 132 with its index share). */
    private fun smallFiles(card: CardAnswer = CardAnswer(null)): MuxCore<String> {
        return MuxCore(
            openPart = { n -> assertEquals(parts.size, n); FakePart().also { parts.add(it) } },
            frameUs = frameUs,
            card = card,
            partLimitBytes = MuxCore.PART_MARGIN_BYTES + 250,
        )
    }

    @Test
    fun aFullFileGoesOnInTheNextFromAKeyframe() {
        val core = smallFiles()
        core.setVideoFormat("v")
        core.setAudioFormat("a")
        core.writeVideo(data(), 0, keyFrame = true)
        core.writeAudio(data(), 0)
        core.writeVideo(data(), 33_333, keyFrame = false) // now full: goes on at the next keyframe
        core.writeAudio(data(), 21_333)
        core.writeVideo(data(), 66_666, keyFrame = false) // not a keyframe: still the first file
        core.writeAudio(data(), 42_666)
        core.writeAudio(data(), 64_000)
        core.writeAudio(data(), 85_333) // waits: the picture is at 66 666
        core.writeVideo(data(), 100_000, keyFrame = true) // the second file starts here
        assertEquals(2, parts.size)
        assertEquals(2, core.parts)
        // The sound before the keyframe's time went to the first file, which waits for more.
        assertEquals(
            listOf("v:0k", "a:0", "v:33333", "a:21333", "v:66666", "a:42666", "a:64000", "a:85333"),
            parts[0].samples,
        )
        assertFalse(parts[0].stopped)
        // Once the sound passes the keyframe's time, the first file is ended.
        core.writeAudio(data(), 106_666) // waits for the picture, at 100 000
        assertFalse(parts[0].stopped)
        core.writeVideo(data(), 133_333, keyFrame = false)
        assertTrue(parts[0].stopped)
        // It is written in the background: the take doesn't wait for it until the end.
        assertFalse(parts[0].released)
        // The second file counts its time from the keyframe, and has both tracks.
        assertEquals(listOf("v", "a"), parts[1].tracks)
        assertEquals(listOf("v:0k", "v:33333", "a:6666"), parts[1].samples)
        assertTrue(core.finish())
        assertTrue(parts[1].stopped)
        assertTrue(parts[0].released && parts[1].released)
    }

    @Test
    fun aFileEndedMidTakeThatFailedToBeWrittenFailsTheFinish() {
        val core = smallFiles()
        core.setVideoFormat("v")
        core.noAudio()
        core.writeVideo(data(), 0, keyFrame = true)
        core.writeVideo(data(), 33_333, keyFrame = false)
        core.writeVideo(data(), 66_666, keyFrame = true) // the first file ends here
        parts[0].releaseError = java.io.IOException("disk full")
        val error = runCatching { core.finish() }.exceptionOrNull()
        assertEquals("disk full", error?.message)
        // The second file was let go of all the same.
        assertTrue(parts[1].stopped && parts[1].released)
    }

    @Test
    fun aCardThatHoldsBigFilesKeepsTheTakeInOneFile() {
        val core = smallFiles()
        core.setVideoFormat("v")
        core.noAudio()
        core.writeVideo(data(), 0, keyFrame = true)
        parts[0].grows = true // exFAT, as asked
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 1), keyFrame = true) }
        assertEquals(1, parts.size)
        assertEquals(1, parts[0].probes)
    }

    @Test
    fun theCardIsAskedOnlyJustBeforeTheSplitWouldBeDue() {
        // Asking grows the file to past 4 GiB for a moment: by as little as can be.
        val mb = 1L shl 20
        val core = MuxCore(openPart = { _ -> FakePart().also { parts.add(it) } }, frameUs = frameUs, card = CardAnswer(null), partLimitBytes = MuxCore.PART_MARGIN_BYTES + 100 * mb)
        core.setVideoFormat("v")
        core.noAudio()
        val sample = ByteBuffer.wrap(ByteArray(mb.toInt()))
        var written = 0
        while (parts.isEmpty() || parts[0].probes == 0) {
            core.writeVideo(sample.duplicate(), 33_333L * written, keyFrame = written == 0)
            written++
            assertTrue("never asked", written < 200)
        }
        // Not before the file is within PROBE_MARGIN_BYTES of its limit: 84 MB of the 100 left.
        assertTrue("asked after $written MB", written >= 84)
    }

    @Test
    fun aFat32CardOrNoAnswerSplitsAsBefore() {
        for (answer in listOf(false, null)) {
            parts.clear()
            val card = CardAnswer(null)
            val core = smallFiles(card)
            core.setVideoFormat("v")
            core.noAudio()
            core.writeVideo(data(), 0, keyFrame = true)
            parts[0].grows = answer
            core.writeVideo(data(), 33_333, keyFrame = false)
            core.writeVideo(data(), 66_666, keyFrame = true)
            assertEquals("$answer", 2, parts.size)
            assertEquals(0, parts[1].probes) // the card is asked once a take
            assertEquals("what was found is the card's", answer, card.bigFiles)
        }
    }

    /** A take of picture alone in [smallFiles], its first keyframe written: the card asked. */
    private fun takeOnACard(card: CardAnswer = CardAnswer(null)): MuxCore<String> = smallFiles(card).apply {
        setVideoFormat("v")
        noAudio()
        writeVideo(data(), 0, keyFrame = true)
    }

    @Test
    fun aYesThatComesOnceTheSplitIsDueCallsItOff() {
        val core = takeOnACard()
        core.writeVideo(data(), 33_333, keyFrame = false) // the split falls due, no answer yet
        parts[0].grows = true
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 2), keyFrame = true) }
        assertEquals(1, parts.size)
    }

    @Test
    fun aYesThatComesAfterTheSplitKeepsTheRestInOneFile() {
        val core = takeOnACard()
        core.writeVideo(data(), 33_333, keyFrame = false)
        core.writeVideo(data(), 66_666, keyFrame = true) // split: still no answer
        assertEquals(2, parts.size)
        parts[0].grows = true
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 3), keyFrame = true) }
        assertEquals(2, parts.size)
    }

    @Test
    fun aCardKnownToHoldBigFilesIsNotAsked() {
        // Its mount said so, or an earlier take found out.
        val core = takeOnACard(CardAnswer(true))
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 1), keyFrame = true) }
        assertEquals(1, parts.size)
        assertEquals(0, parts[0].probes)
    }

    @Test
    fun aCardTheWavFindsHoldsBigFilesStopsTheSplit() {
        val card = CardAnswer(null)
        val core = takeOnACard(card)
        core.writeVideo(data(), 33_333, keyFrame = false)
        card.found(true) // the WAV's part was full first, and tried the card
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 2), keyFrame = true) }
        assertEquals(1, parts.size)
    }

    @Test
    fun theFilesNoTakesBackAYesTheWavFoundMeanwhile() {
        // Asked while nothing was known; the WAV's try said yes before this file's try had run.
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(null) { remembered.add(it) }
        val core = takeOnACard(card)
        core.writeVideo(data(), 33_333, keyFrame = false) // the split falls due
        assertEquals(1, parts[0].probes)
        card.found(true)
        parts[0].grows = false
        core.writeVideo(data(), 66_666, keyFrame = true)
        assertEquals("it splits, as on FAT32", 2, parts.size)
        assertEquals(listOf(true, false), remembered)
    }

    @Test
    fun aYesTakenBackMidTakeSplitsTheFileAtTheLimit() {
        // Its mount said exFAT, but the WAV, its part full first, was refused past FAT32's size.
        val card = CardAnswer(true)
        val core = takeOnACard(card)
        card.found(false)
        core.writeVideo(data(), 33_333, keyFrame = false) // now full
        core.writeVideo(data(), 66_666, keyFrame = true)
        assertEquals(2, parts.size)
        assertEquals("not asked: the card has said", 0, parts[0].probes)
    }

    @Test
    fun aCardKnownToBeFat32IsNotAskedAndSplits() {
        val core = takeOnACard(CardAnswer(false))
        core.writeVideo(data(), 33_333, keyFrame = false)
        core.writeVideo(data(), 66_666, keyFrame = true)
        assertEquals(2, parts.size)
        assertEquals(0, parts[0].probes)
    }

    @Test
    fun anAnswerThatComesAfterTheLastPictureIsKeptToo() {
        // The take stopped before another picture came: the answer is in once the file is written.
        val remembered = ArrayList<Boolean>()
        val core = takeOnACard(CardAnswer(null) { remembered.add(it) })
        core.writeVideo(data(), 33_333, keyFrame = false) // the card asked
        assertEquals(1, parts[0].probes)
        parts[0].grows = true
        core.finish()
        assertEquals(listOf(true), remembered)
    }

    @Test
    fun offACardAFileHasNoLimit() {
        val core = MuxCore(openPart = { _ -> FakePart().also { parts.add(it) } }, frameUs = frameUs, card = null, partLimitBytes = MuxCore.PART_MARGIN_BYTES + 250)
        core.setVideoFormat("v")
        core.noAudio()
        repeat(10) { core.writeVideo(data(), 33_333L * it, keyFrame = true) }
        assertEquals(1, parts.size)
        assertEquals(0, parts[0].probes)
    }

    @Test
    fun whyATryCouldntTellReachesTheCard() {
        val whys = ArrayList<String>()
        val core = takeOnACard(CardAnswer(null, noAnswer = { why, _ -> whys.add(why) }))
        core.writeVideo(data(), 33_333, keyFrame = false) // the card asked
        parts[0].cantTell("too little free space")
        core.writeVideo(data(), 66_666, keyFrame = true)
        assertEquals(listOf("too little free space"), whys)
        assertEquals("it splits, as on FAT32", 2, parts.size)
    }

    @Test
    fun whatTheFileFindsIsRememberedForTheCard() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(null) { remembered.add(it) }
        val core = takeOnACard(card)
        parts[0].grows = true
        repeat(10) { core.writeVideo(data(), 33_333L * (it + 1), keyFrame = true) }
        assertEquals(listOf(true), remembered)
    }

    @Test
    fun withoutSoundTheFullFileEndsAtTheSplit() {
        val core = smallFiles()
        core.setVideoFormat("v")
        core.noAudio()
        core.writeVideo(data(), 0, keyFrame = true)
        core.writeVideo(data(), 33_333, keyFrame = false)
        core.writeVideo(data(), 66_666, keyFrame = true)
        assertEquals(2, parts.size)
        assertTrue(parts[0].stopped)
        assertEquals(listOf("v:0k", "v:33333"), parts[0].samples)
        assertEquals(listOf("v:0k"), parts[1].samples)
    }

    @Test
    fun noLimitMeansOneFile() {
        start()
        var pts = 0L
        repeat(1_000) {
            pts += frameUs
            core.writeVideo(data(), pts, keyFrame = true)
        }
        assertEquals(1, parts.size)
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
