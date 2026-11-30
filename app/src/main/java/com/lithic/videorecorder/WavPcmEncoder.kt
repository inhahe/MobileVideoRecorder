package com.lithic.videorecorder

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lossless 16-bit PCM to .wav. Writes a complete RIFF/WAVE header up front with both sizes marked
 * unknown, streams samples after it, and fills in the real sizes on [finish]: as RIFF's 32-bit
 * ones, or past 4 GiB as RF64's 64-bit ones ([header]).
 *
 * The up-front header is what keeps a take that never reaches [finish] readable: if the app is
 * killed or the phone dies mid-recording, ffmpeg and libsndfile read the unknown sizes as "to the
 * end of the file". The 44 zero bytes this used to start with aren't recognised as WAV at all.
 */
class WavPcmEncoder(
    private val spec: AudioFormatSpec,
    private val outputFile: File
) : WavPart {

    private var raf: RandomAccessFile? = null

    /**
     * Makes the file and writes the header. Throws if it can't, having kept the file, so that
     * [abort] takes it away (the caller's job).
     */
    fun start() {
        val f = RandomAccessFile(outputFile, "rw")
        raf = f
        f.setLength(0)
        f.write(header(dataBytes = null))
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        raf?.write(data, offset, length)
    }

    /**
     * Cuts the sound written so far to its first [frames] frames, if it is longer: a video's WAV
     * ends where its picture does. (Not in the voice recorder's copy.)
     */
    override fun truncate(frames: Long) {
        val f = raf ?: return
        val end = HEADER_BYTES + frames * spec.channels * BITS_PER_SAMPLE / 8
        if (f.length() > end) f.setLength(end)
    }

    override fun finish() {
        val f = raf ?: return
        try {
            val dataBytes = f.length() - HEADER_BYTES
            f.seek(0)
            f.write(header(dataBytes))
        } finally {
            f.close()
            raf = null
        }
    }

    override fun abort() {
        try {
            raf?.close()
        } catch (_: Exception) {
        }
        raf = null
        outputFile.delete()
    }

    /**
     * The 80-byte header for [dataBytes] of PCM: `RIFF`, a `JUNK` chunk held for RF64, `fmt `,
     * `data`. While [dataBytes] isn't known yet (null), both sizes are [UNKNOWN_SIZE].
     *
     * RIFF's sizes are 32-bit, so past 4 GiB the file is RF64 (EBU Tech 3306): `RF64` for `RIFF`,
     * the `JUNK` chunk turned `ds64` holding the true 64-bit sizes, and both 32-bit sizes
     * 0xFFFFFFFF. Readers of plain WAVs skip a `JUNK` chunk, so a file that never needs RF64 is an
     * ordinary WAV. The header is built in memory and written in one call, so it is never left
     * half-updated.
     */
    internal fun header(dataBytes: Long?): ByteArray {
        val blockAlign = spec.channels * BITS_PER_SAMPLE / 8
        val riffSize = dataBytes?.let { it + HEADER_BYTES - 8 }
        val rf64 = riffSize != null && riffSize > 0xFFFFFFFFL
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put((if (rf64) "RF64" else "RIFF").toByteArray(Charsets.US_ASCII))
            putInt(if (riffSize == null || rf64) UNKNOWN_SIZE else riffSize.toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put((if (rf64) "ds64" else "JUNK").toByteArray(Charsets.US_ASCII))
            putInt(DS64_BYTES)
            if (rf64) {
                putLong(riffSize!!)
                putLong(dataBytes!!)
                putLong(dataBytes / blockAlign) // sample frames
                putInt(0) // no table of other chunks' sizes
            } else {
                put(ByteArray(DS64_BYTES))
            }
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // fmt chunk size
            putShort(1) // PCM
            putShort(spec.channels.toShort())
            putInt(spec.sampleRate)
            putInt(spec.sampleRate * blockAlign) // byte rate
            putShort(blockAlign.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(if (dataBytes == null || rf64) UNKNOWN_SIZE else dataBytes.toInt())
        }.array()
    }

    companion object {
        const val HEADER_BYTES = 80
        private const val BITS_PER_SAMPLE = 16

        /** The `ds64` chunk's payload, and so the `JUNK` chunk's that holds its place. */
        private const val DS64_BYTES = 28

        /**
         * Both size fields until [finish] knows the real ones: 0xFFFFFFFF, which ffmpeg and
         * libsndfile read as "to the end of the file". A size of 0 would not do: libsndfile reads
         * that as an empty file.
         */
        private const val UNKNOWN_SIZE = -1
    }
}
