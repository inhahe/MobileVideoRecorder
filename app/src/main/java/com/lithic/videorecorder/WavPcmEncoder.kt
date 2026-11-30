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
 * killed or the phone dies mid-recording, ffmpeg, libsndfile and Media3 read the unknown sizes as
 * "to the end of the file". (A header of zeros, to be filled in later, isn't recognised as WAV at
 * all.) Past 4 GiB that no longer does: the unknown size is a size too, 0xFFFFFFFF, and Media3 and
 * libsndfile stop there. So from there the header is rewritten as RF64 with the sizes so far,
 * every second of sound ([keepHeaderCurrent]): a take cut off past 4 GiB is RF64 already, all but
 * its last second.
 *
 * @param riffLimit the largest size RIFF's 32-bit fields can say, past which the file is RF64:
 *   [RIFF_LIMIT], or less in the tests, which can't write 4 GiB.
 */
class WavPcmEncoder internal constructor(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val riffLimit: Long,
) : WavPart {

    constructor(spec: AudioFormatSpec, outputFile: File) : this(spec, outputFile, RIFF_LIMIT)

    init {
        // More than 32 bits can say, and a RIFF header's sizes would wrap.
        require(riffLimit in 0..RIFF_LIMIT) { "riffLimit $riffLimit is past what RIFF can say" }
    }

    private var raf: RandomAccessFile? = null

    /** One frame's bytes, all channels. */
    private val blockAlign = spec.channels * BITS_PER_SAMPLE / 8

    /** Bytes of sound a second: the `fmt ` chunk's byte rate, and how often the header is kept current. */
    private val byteRate = spec.sampleRate.toLong() * blockAlign

    /** Bytes of samples written so far. */
    private var written = 0L

    /** [written] when the header last said it (RF64, past 4 GiB); -1 while it says "unknown". */
    private var headerSays = -1L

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
        val f = raf ?: return
        f.write(data, offset, length)
        written += length
        keepHeaderCurrent(f)
    }

    /**
     * Past [riffLimit], has the header say the sizes so far, as RF64, at most a second of sound
     * behind: there the unknown sizes no longer reach the end. Below it they stand.
     */
    private fun keepHeaderCurrent(f: RandomAccessFile) {
        if (!needsRf64(written)) return
        if (headerSays >= 0 && written - headerSays < byteRate) return
        f.seek(0)
        f.write(header(written))
        f.seek(HEADER_BYTES + written)
        headerSays = written
    }

    /** Whether [dataBytes] of samples make the file too large for RIFF's sizes: RF64. */
    private fun needsRf64(dataBytes: Long): Boolean = dataBytes + HEADER_BYTES - 8 > riffLimit

    /**
     * Cuts the sound written so far to its first [frames] frames, if it is longer: a video's WAV
     * ends where its picture does. (Not in the voice recorder's copy.)
     */
    override fun truncate(frames: Long) {
        val f = raf ?: return
        val end = HEADER_BYTES + frames * blockAlign
        if (f.length() > end) {
            f.setLength(end)
            written = end - HEADER_BYTES
        }
    }

    override fun finish() {
        val f = raf ?: return
        try {
            // The file's own length, not [written]: what really reached the file.
            f.seek(0)
            f.write(header(f.length() - HEADER_BYTES))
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
     * RIFF's sizes are 32-bit, so past 4 GiB ([riffLimit]) the file is RF64 (EBU Tech 3306): `RF64`
     * for `RIFF`, the `JUNK` chunk turned `ds64` holding the true 64-bit sizes, and both 32-bit
     * sizes 0xFFFFFFFF. Readers that walk a WAV's chunks, as the format asks (ffmpeg, libsndfile,
     * Media3, Python's `wave`), skip a `JUNK` chunk, so a file that never needs RF64 is an ordinary
     * WAV to them; one that assumes the simplest WAV's 44-byte layout misreads it. The `ds64`
     * chunk must come first, so its place is held in every file. The header is built in memory and
     * written in one call, so it is never left half-updated.
     */
    internal fun header(dataBytes: Long?): ByteArray {
        val riffSize = dataBytes?.let { it + HEADER_BYTES - 8 }
        val rf64 = dataBytes != null && needsRf64(dataBytes)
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
            putInt(byteRate.toInt())
            putShort(blockAlign.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(if (dataBytes == null || rf64) UNKNOWN_SIZE else dataBytes.toInt())
        }.array()
    }

    companion object {
        const val HEADER_BYTES = 80
        private const val BITS_PER_SAMPLE = 16

        /** The largest size RIFF's 32-bit fields can say. */
        const val RIFF_LIMIT = 0xFFFFFFFFL

        /** The `ds64` chunk's payload, and so the `JUNK` chunk's that holds its place. */
        private const val DS64_BYTES = 28

        /**
         * 0xFFFFFFFF, in both 32-bit size fields: while the sizes aren't known, "unknown", which
         * ffmpeg, libsndfile and Media3 read as "to the end of the file" (a size of 0 would not
         * do: libsndfile reads that as an empty file); and in an RF64 file, for good, "see
         * `ds64`".
         */
        private const val UNKNOWN_SIZE = -1
    }
}
