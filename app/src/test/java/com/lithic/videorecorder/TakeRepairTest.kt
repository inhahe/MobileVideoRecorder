package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class TakeRepairTest {

    @get:Rule val tmp = TemporaryFolder()

    private val spec = AudioFormatSpec(AudioFormat.M4A, 8_000, 64, 1)

    @Test
    fun aTakeWithNothingInItIsRemovedAndAWavCutOffFinished() {
        // An MP4 that never got a fragment, and its WAV, which got a second of sound.
        val mp4 = File(tmp.root, "take.mp4")
        Mp4Writer(mp4, 0).apply {
            addTrack(Mp4Track.Video(320, 240, listOf(byteArrayOf(0x67, 0x64, 0, 0x1F)), listOf(byteArrayOf(0x68, 1)), 33_333))
            start()
            write(0, ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)), 0, true)
            release()
        }
        val wav = File(tmp.root, "take.wav")
        val writer = WavPcmEncoder(spec, wav)
        writer.start()
        writer.write(ByteArray(16_000), 0, 16_000)
        val wavCut = File(tmp.root, "take-left.wav").also { wav.copyTo(it) }
        writer.abort()

        assertEquals(FileState.EMPTY, TakeRepair.inspect(mp4))
        assertEquals(FileState.CUT_OFF, TakeRepair.inspect(wavCut))
        assertEquals(FileState.EMPTY, TakeRepair.finish(mp4))
        assertFalse(mp4.exists())
        assertEquals(FileState.CUT_OFF, TakeRepair.finish(wavCut))
        assertEquals(FileState.FINISHED, TakeRepair.inspect(wavCut))
    }

    @Test
    fun aFileNotThereIsGoneOnlyIfItsStorageIsThere() {
        val missing = File(tmp.root, "gone.mp4")
        assertEquals(FileState.GONE, TakeRepair.inspect(missing, mounted = { true }))
        // Its card out, say: out of reach, to be looked at again, not forgotten.
        assertEquals(FileState.UNREACHABLE, TakeRepair.inspect(missing, mounted = { false }))
        assertEquals(FileState.GONE, TakeRepair.finish(missing))
        // The question answered with the card out: out of reach still, not gone.
        assertEquals(FileState.UNREACHABLE, TakeRepair.finish(missing, mounted = { false }))
        assertTrue(!missing.exists())
    }

    @Test
    fun whatIsForgottenWhatIsKeptWhatIsOffered() {
        for (s in listOf(FileState.FINISHED, FileState.GONE, FileState.UNKNOWN)) assertEquals(s.name, TakeRepair.Fate.FORGET, TakeRepair.fate(s))
        assertEquals(TakeRepair.Fate.KEEP, TakeRepair.fate(FileState.UNREACHABLE))
        for (s in listOf(FileState.CUT_OFF, FileState.EMPTY)) assertEquals(s.name, TakeRepair.Fate.OFFER, TakeRepair.fate(s))
    }
}
