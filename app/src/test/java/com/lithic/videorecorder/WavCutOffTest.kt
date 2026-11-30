package com.lithic.videorecorder

import org.junit.Assert.assertEquals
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
