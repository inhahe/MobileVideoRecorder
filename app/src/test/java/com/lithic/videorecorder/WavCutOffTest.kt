package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What a WAV the app never finished (killed, the battery dead) says of itself. */
class WavCutOffTest {

    @get:Rule val tmp = TemporaryFolder()

    private val spec = AudioFormatSpec(AudioFormat.M4A, 44_100, 128, 1)

    /** 0.1 s of mono 16-bit PCM. */
    private val chunk = ByteArray(8_820) { (it % 251).toByte() }

    private val file get() = File(tmp.root, "take.wav")

    @Test
    fun aWavCutOffPast4GiBIsRf64AlreadyAllButItsLastSecond() {
        // 4 GiB can't be written here: the limit is put at 10 000 bytes instead.
        val wav = WavPcmEncoder(spec, file, riffLimit = 10_000)
        wav.start()
        try {
            repeat(15) { wav.write(chunk, 0, chunk.size) }
            // Past the limit at the second chunk (17 640 bytes), then every second of sound
            // (88 200 bytes): last at the twelfth, 105 840.
            val cut = WavFields.read(file.readBytes())
            assertEquals("RF64", cut.form)
            assertEquals(105_840L, cut.ds64Data)
            wav.finish()
            assertEquals(15L * chunk.size, WavFields.read(file.readBytes()).ds64Data)
        } finally {
            wav.abort()
        }
    }

    @Test
    fun belowTheLimitAWavCutOffKeepsItsSizesUnknown() {
        val wav = WavPcmEncoder(spec, file, riffLimit = 1_000_000)
        wav.start()
        try {
            repeat(15) { wav.write(chunk, 0, chunk.size) }
            val cut = WavFields.read(file.readBytes())
            assertEquals("RIFF", cut.form)
            assertEquals(0xFFFFFFFFL, cut.dataSize)
        } finally {
            wav.abort()
        }
    }

    /** A copy of [file] as it is now, its take still under way: what the app dying here leaves. */
    private fun leftBehind(name: String): File = File(tmp.root, name).also { file.copyTo(it) }

    @Test
    fun aWavCutOffIsFinishedWithTheSizesOfWhatItHolds() {
        val wav = WavPcmEncoder(spec, file)
        wav.start()
        repeat(15) { wav.write(chunk, 0, chunk.size) }
        wav.write(chunk, 0, 1) // half a frame, being written as it stopped
        val cut = leftBehind("cut.wav")
        wav.abort()
        assertEquals(FileState.CUT_OFF, WavPcmEncoder.inspectCutOff(cut))
        assertEquals(FileState.CUT_OFF, WavPcmEncoder.finishCutOff(cut))
        val done = WavFields.read(cut.readBytes())
        assertEquals("RIFF", done.form)
        assertEquals(15L * chunk.size, done.dataSize)
        assertEquals(WavPcmEncoder.HEADER_BYTES + 15L * chunk.size, cut.length()) // the half frame gone
        assertEquals(FileState.FINISHED, WavPcmEncoder.inspectCutOff(cut))
    }

    @Test
    fun anRf64WavCutOffIsFinishedToItsEnd() {
        val wav = WavPcmEncoder(spec, file, riffLimit = 10_000)
        wav.start()
        repeat(15) { wav.write(chunk, 0, chunk.size) } // its header 26 460 bytes behind
        val cut = leftBehind("cut-rf64.wav")
        wav.abort()
        assertEquals(FileState.CUT_OFF, WavPcmEncoder.finishCutOff(cut))
        // Small enough for RIFF by the real limit: plain RIFF, its true size.
        assertEquals(15L * chunk.size, WavFields.read(cut.readBytes()).dataSize)
    }

    @Test
    fun aFinishedWavIsLeftAloneAndOneWithNothingIsEmpty() {
        val wav = WavPcmEncoder(spec, file)
        wav.start()
        val nothing = leftBehind("nothing.wav")
        wav.write(chunk, 0, chunk.size)
        wav.finish()
        val before = file.readBytes()
        assertEquals(FileState.FINISHED, WavPcmEncoder.finishCutOff(file))
        org.junit.Assert.assertArrayEquals(before, file.readBytes())
        assertEquals(FileState.EMPTY, WavPcmEncoder.inspectCutOff(nothing))
        val junk = File(tmp.root, "junk.wav").apply { writeBytes(ByteArray(200)) }
        assertEquals(FileState.UNKNOWN, WavPcmEncoder.inspectCutOff(junk))
    }

    @Test
    fun aWavWhoseHeaderSaysMoreThanItHoldsIsCutOff() {
        // Its header pushed to the disk, the sound it counts not: a power cut.
        for (limit in listOf(WavPcmEncoder.RIFF_LIMIT, 10_000L)) {
            val wav = WavPcmEncoder(spec, file, riffLimit = limit)
            wav.start()
            repeat(15) { wav.write(chunk, 0, chunk.size) }
            wav.finish()
            val bytes = file.readBytes()
            val lost = File(tmp.root, "lost-$limit.wav").apply { writeBytes(bytes.copyOf(bytes.size - 2 * chunk.size)) }
            assertEquals(FileState.CUT_OFF, WavPcmEncoder.inspectCutOff(lost))
            assertEquals(FileState.CUT_OFF, WavPcmEncoder.finishCutOff(lost))
            assertEquals(13L * chunk.size, WavFields.read(lost.readBytes()).let { it.ds64Data ?: it.dataSize })
            file.delete()
        }
    }

    @Test
    fun tryingTheCardLeavesTheFileAsItWas() {
        // As at a part's end on a card, with the limit put low: grown past it, then back.
        // Room enough, whatever the temporary folder's disk has.
        val wav = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, fat32Limit = 1_000_000, usableSpace = { Long.MAX_VALUE })
        wav.start()
        try {
            wav.write(chunk, 0, chunk.size)
            assertEquals(true, wav.canGrowPastFat32())
            assertEquals(WavPcmEncoder.HEADER_BYTES + chunk.size.toLong(), file.length())
            wav.write(chunk, 0, chunk.size) // and the next write goes where it would have
            wav.finish()
            val bytes = file.readBytes()
            org.junit.Assert.assertArrayEquals(chunk + chunk, bytes.copyOfRange(WavPcmEncoder.HEADER_BYTES, bytes.size))
        } finally {
            wav.abort()
        }
    }

    @Test
    fun aCardTooFullToTryIsNotTried() {
        // It would refuse for want of room: that says nothing of the card.
        val wav = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, fat32Limit = 1_000_000, usableSpace = { 1L shl 20 })
        wav.start()
        try {
            wav.write(chunk, 0, chunk.size)
            assertNull(wav.canGrowPastFat32())
        } finally {
            wav.abort()
        }
    }

    /** A file whose next write ([failNext]) gets half its bytes in, then fails: as a card filling, or refusing. */
    private class HalfWrite(f: File) : java.io.RandomAccessFile(f, "rw") {
        var failNext = false

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (!failNext) return super.write(b, off, len)
            failNext = false
            super.write(b, off, len / 2)
            throw java.io.IOException("write failed: EFBIG (File too large)")
        }
    }

    @Test
    fun aWriteThatFailsPartwayLeavesTheNextWhereItBegan() {
        lateinit var raf: HalfWrite
        val wav = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, openFile = { HalfWrite(it).also { f -> raf = f } })
        wav.start()
        try {
            val other = ByteArray(chunk.size) { 7 }
            wav.write(chunk, 0, chunk.size)
            raf.failNext = true
            assertTrue(runCatching { wav.write(other, 0, other.size) }.isFailure)
            wav.write(chunk, 0, chunk.size)
            wav.finish()
            val bytes = file.readBytes()
            org.junit.Assert.assertArrayEquals(chunk + chunk, bytes.copyOfRange(WavPcmEncoder.HEADER_BYTES, WavPcmEncoder.HEADER_BYTES + 2 * chunk.size))
            assertEquals(2L * chunk.size, WavFields.read(bytes).dataSize)
        } finally {
            wav.abort()
        }
    }

    /** A file that can't be made shorter: as a failing card refuses to cut stray bytes away. */
    private class NoShrink(f: File) : java.io.RandomAccessFile(f, "rw") {
        override fun setLength(newLength: Long) {
            if (newLength < length()) throw java.io.IOException("ftruncate failed: EIO (I/O error)")
            super.setLength(newLength)
        }
    }

    @Test
    fun theHeaderIsWrittenEvenIfTheStrayBytesCantBeCut() {
        // The card failing as a try put the file back, and again as finish() cuts the rest.
        val wav = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, openFile = ::NoShrink)
        wav.start()
        try {
            wav.write(chunk, 0, chunk.size)
            java.io.RandomAccessFile(file, "rw").use { it.setLength(it.length() + 1_000) }
            wav.finish()
            // The sizes say the sound, the stray bytes past it, where readers stop.
            assertEquals(chunk.size.toLong(), WavFields.read(file.readBytes()).dataSize)
            assertEquals(WavPcmEncoder.HEADER_BYTES + chunk.size + 1_000L, file.length())
        } finally {
            wav.abort()
        }
    }

    @Test
    fun bytesPastTheSoundAreNotCountedAsSound() {
        // As a try of the card that couldn't put the file back would leave it: longer than written.
        val wav = WavPcmEncoder(spec, file)
        wav.start()
        try {
            wav.write(chunk, 0, chunk.size)
            java.io.RandomAccessFile(file, "rw").use { it.setLength(it.length() + 1_000) }
            wav.finish()
            assertEquals(WavPcmEncoder.HEADER_BYTES + chunk.size.toLong(), file.length())
            assertEquals(chunk.size.toLong(), WavFields.read(file.readBytes()).dataSize)
        } finally {
            wav.abort()
        }
    }

    @Test
    fun aWavCutOffBeforeItsHeaderWasWholeIsEmpty() {
        val made = File(tmp.root, "made.wav").apply { writeBytes(ByteArray(0)) }
        assertEquals(FileState.EMPTY, WavPcmEncoder.inspectCutOff(made))
        val wav = WavPcmEncoder(spec, file)
        wav.start()
        val half = File(tmp.root, "half.wav").apply { writeBytes(file.readBytes().copyOf(30)) }
        wav.abort()
        assertEquals(FileState.EMPTY, WavPcmEncoder.inspectCutOff(half))
        val other = File(tmp.root, "other.wav").apply { writeBytes("OggS".toByteArray() + ByteArray(20)) }
        assertEquals(FileState.UNKNOWN, WavPcmEncoder.inspectCutOff(other))
    }

    @Test
    fun aWavCutShortPastTheLimitEndsWhereItWasCut() {
        val wav = WavPcmEncoder(spec, file, riffLimit = 10_000)
        wav.start()
        try {
            repeat(15) { wav.write(chunk, 0, chunk.size) }
            wav.truncate(frames = 50_000)
            wav.finish()
            assertEquals(100_000L, WavFields.read(file.readBytes()).ds64Data)
            assertEquals(WavPcmEncoder.HEADER_BYTES + 100_000L, file.length())
        } finally {
            wav.abort()
        }
    }
}
