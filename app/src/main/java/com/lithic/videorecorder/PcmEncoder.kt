package com.lithic.videorecorder

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A sink that consumes raw 16-bit interleaved PCM and finalises a file in some container/codec.
 *
 * The capture loop in [AudioCapture] owns the PCM stream; the optional WAV copy of a video's sound
 * is written through one of these.
 */
interface PcmEncoder {
    /** Open the output file / codec. Throws on failure. */
    fun start()

    /** Encode/append one PCM buffer ([len] valid bytes). Called only from the capture thread. */
    fun encode(data: ByteArray, len: Int)

    /** Flush and finalise the output file. A second call does nothing. */
    fun finish()

    /**
     * Best-effort abort that deletes any partial output. Only for a take with nothing worth
     * keeping; see [endTake].
     */
    fun abort()
}

/**
 * Ends a take on [encoder]. Whatever was captured is finalised even when capture broke partway, so
 * an error costs the rest of the recording rather than all of it. Only a take that failed before
 * capturing anything is discarded, because there is nothing in it to keep.
 *
 * Returns the error to report: the capture [failure] if there was one, otherwise any failure to
 * finalise. A failure to finalise never deletes the file: a part-written file can still be
 * recovered, and a deleted one can't.
 */
fun endTake(encoder: PcmEncoder, failure: Throwable?, capturedBytes: Long): Throwable? {
    try {
        if (failure == null || capturedBytes > 0) encoder.finish() else encoder.abort()
    } catch (t: Throwable) {
        return failure ?: t
    }
    return failure
}

/**
 * Lossless 16-bit PCM to .wav. Writes a complete RIFF/WAVE header up front with both sizes marked
 * unknown, streams samples after it, and fills in the real sizes on [finish].
 *
 * The up-front header is what keeps a take that never reaches [finish] readable: if the app is
 * killed or the phone dies mid-recording, ffmpeg and libsndfile read the unknown sizes as "to the
 * end of the file". The 44 zero bytes this used to start with aren't recognised as WAV at all.
 */
class WavPcmEncoder(
    private val spec: AudioFormatSpec,
    private val outputFile: File
) : PcmEncoder, WavPart {

    private var raf: RandomAccessFile? = null

    override fun start() {
        val f = RandomAccessFile(outputFile, "rw")
        try {
            f.setLength(0)
            f.write(header(dataBytes = null))
        } catch (t: Throwable) {
            // Made but not started: let go of it and take it away, not leave a stray file.
            try { f.close() } catch (_: Throwable) {}
            outputFile.delete()
            throw t
        }
        raf = f
    }

    override fun encode(data: ByteArray, len: Int) {
        raf?.write(data, 0, len)
    }

    /** [encode] from [offset] in [data]. (Not in the voice recorder's copy.) */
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
     * The 44-byte RIFF/WAVE header for [dataBytes] of PCM. While that isn't known yet (null), both
     * size fields are [UNKNOWN_SIZE]. The header is built in memory and written in one call, so it
     * is never left half-updated.
     */
    private fun header(dataBytes: Long?): ByteArray {
        val blockAlign = spec.channels * BITS_PER_SAMPLE / 8
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(if (dataBytes == null) UNKNOWN_SIZE else (dataBytes + 36).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // fmt chunk size
            putShort(1) // PCM
            putShort(spec.channels.toShort())
            putInt(spec.sampleRate)
            putInt(spec.sampleRate * blockAlign) // byte rate
            putShort(blockAlign.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes?.toInt() ?: UNKNOWN_SIZE)
        }.array()
    }

    companion object {
        const val HEADER_BYTES = 44
        private const val BITS_PER_SAMPLE = 16

        /**
         * Both size fields until [finish] knows the real ones: 0xFFFFFFFF, which ffmpeg and
         * libsndfile read as "to the end of the file". A size of 0 would not do: libsndfile reads
         * that as an empty file.
         */
        private const val UNKNOWN_SIZE = -1
    }
}
