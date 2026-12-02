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
 * @param fat32Limit what FAT32 holds in a file, which [canGrowPastFat32] tries to grow past:
 *   [CardFiles.FAT32_MAX_FILE], less in the tests.
 * @param usableSpace the free space where the file is, which [canGrowPastFat32] wants enough of.
 * @param openFile opens the file for writing: as it is, or one that fails as asked in the tests.
 */
class WavPcmEncoder internal constructor(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val riffLimit: Long,
    private val fat32Limit: Long = CardFiles.FAT32_MAX_FILE,
    private val usableSpace: () -> Long = { CardFiles.freeSpaceBeside(outputFile) },
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") },
) : WavPart {

    constructor(spec: AudioFormatSpec, outputFile: File) : this(spec, outputFile, RIFF_LIMIT)

    init {
        checkRiffLimit(riffLimit)
    }

    private var raf: RandomAccessFile? = null

    /** One frame's bytes, all channels. */
    private val blockAlign = spec.frameBytes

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
        val f = openFile(outputFile)
        raf = f
        f.setLength(0)
        f.write(header(dataBytes = null))
    }

    /**
     * Whether this file can grow past what FAT32 holds ([CardFiles.FAT32_MAX_FILE]), tried by
     * making it that long and a byte more for a moment, then as it was ([CardFiles.canGrowPast]):
     * what the card's mount didn't say. Asked of a part about to reach that size, so it grows by a
     * frame at most. Null if that can't be told: the file isn't open, the card is too full for
     * the try ([TRY_FREE_MARGIN_BYTES]), or the try fails other than as FAT32 refuses. Where the
     * next write goes is left as it was, and so is the length, unless it can't be put back.
     */
    override fun canGrowPastFat32(): Boolean? {
        val f = raf ?: return null
        // A frame at most, left grown if it can't be put back: the next write covers it after a
        // yes, finish() keeps the header to what was written after a no, and a take cut off
        // between the two keeps it as a frame of silence.
        return CardFiles.canGrowPast(f, fat32Limit, stuck = {}) { growth -> usableSpace() >= growth + TRY_FREE_MARGIN_BYTES }
    }

    /**
     * Appends [length] bytes of [data] from [offset]. One that fails leaves the next write where
     * this one began: what it got partly written is overwritten, or left past the sound.
     */
    override fun write(data: ByteArray, offset: Int, length: Int) {
        val f = raf ?: return
        try {
            f.write(data, offset, length)
        } catch (e: java.io.IOException) {
            runCatching { f.seek(HEADER_BYTES + written) }
            throw e
        }
        written += length
        keepHeaderCurrent(f)
    }

    /**
     * Past [riffLimit], has the header say the sizes so far, as RF64, at most a second of sound
     * behind: there the unknown sizes no longer reach the end. Below it they stand.
     */
    private fun keepHeaderCurrent(f: RandomAccessFile) {
        if (!needsRf64(written, riffLimit)) return
        if (headerSays >= 0 && written - headerSays < byteRate) return
        f.seek(0)
        f.write(header(written))
        f.seek(HEADER_BYTES + written)
        headerSays = written
    }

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
            // What was written, and no more than reached the file: bytes past it (a try of the
            // card that couldn't put the file back) aren't sound.
            val dataBytes = minOf(f.length() - HEADER_BYTES, written)
            f.seek(0)
            f.write(header(dataBytes))
            // Then those bytes go if they can: the header says where the sound ends either way.
            try {
                if (f.length() > HEADER_BYTES + dataBytes) f.setLength(HEADER_BYTES + dataBytes)
            } catch (_: java.io.IOException) {
            }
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

    /** The header for [dataBytes] of this file's sound (null: not known yet): see the companion's [header]. */
    internal fun header(dataBytes: Long?): ByteArray = header(spec.sampleRate, spec.channels, dataBytes, riffLimit)

    companion object {
        const val HEADER_BYTES = 80
        private const val BITS_PER_SAMPLE = AudioFormatSpec.BYTES_PER_SAMPLE * 8

        /** The largest size RIFF's 32-bit fields can say. */
        const val RIFF_LIMIT = 0xFFFFFFFFL

        /** Free space [canGrowPastFat32] wants beyond the growth: a cluster, exFAT's largest. */
        private const val TRY_FREE_MARGIN_BYTES = 32L shl 20

        /** Whether [dataBytes] of samples make the file too large for RIFF's sizes ([riffLimit]): RF64. */
        private fun needsRf64(dataBytes: Long, riffLimit: Long): Boolean = dataBytes + HEADER_BYTES - 8 > riffLimit

        /** More than 32 bits can say, and a RIFF header's sizes would wrap. */
        private fun checkRiffLimit(riffLimit: Long) =
            require(riffLimit in 0..RIFF_LIMIT) { "riffLimit $riffLimit is past what RIFF can say" }

        /**
         * The 80-byte header for [dataBytes] of [channels]-channel 16-bit PCM at [sampleRate]:
         * `RIFF`, a `JUNK` chunk held for RF64, `fmt `, `data`. While [dataBytes] isn't known yet
         * (null), both sizes are [UNKNOWN_SIZE].
         *
         * RIFF's sizes are 32-bit, so past 4 GiB ([riffLimit]) the file is RF64 (EBU Tech 3306): `RF64`
         * for `RIFF`, the `JUNK` chunk turned `ds64` holding the true 64-bit sizes, and both 32-bit
         * sizes 0xFFFFFFFF. Readers that walk a WAV's chunks, as the format asks (ffmpeg, libsndfile,
         * Media3, Python's `wave`), skip a `JUNK` chunk, so a file that never needs RF64 is an ordinary
         * WAV to them; one that assumes the simplest WAV's 44-byte layout misreads it. The `ds64`
         * chunk must come first, so its place is held in every file. The header is built in memory and
         * written in one call, so it is never left half-updated.
         */
        internal fun header(sampleRate: Int, channels: Int, dataBytes: Long?, riffLimit: Long = RIFF_LIMIT): ByteArray {
            checkRiffLimit(riffLimit)
            val blockAlign = AudioFormatSpec.frameBytes(channels)
            val riffSize = dataBytes?.let { it + HEADER_BYTES - 8 }
            val rf64 = dataBytes != null && needsRf64(dataBytes, riffLimit)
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
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(sampleRate * blockAlign) // byte rate
                putShort(blockAlign.toShort())
                putShort(BITS_PER_SAMPLE.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(if (dataBytes == null || rf64) UNKNOWN_SIZE else dataBytes.toInt())
            }.array()
        }

        /**
         * What [file], a WAV this app wrote, was left as: [FileState.CUT_OFF] if its take never
         * reached [finish] (its sizes still unknown, or, past 4 GiB, a second or so short of its
         * end), [FileState.EMPTY] if not a frame of sound reached it then (nor, maybe, its whole
         * header), [FileState.UNKNOWN] if it isn't laid out as this app writes,
         * [FileState.UNREACHABLE] if it can't be read now. A size it states is taken as it is:
         * only the marks of a take cut off count. (Not in the voice recorder's copy.)
         */
        internal fun inspectCutOff(file: File): FileState = try {
            RandomAccessFile(file, "r").use { cutOffLayout(it).state }
        } catch (_: java.io.IOException) {
            FileState.UNREACHABLE
        } catch (_: RuntimeException) {
            FileState.UNKNOWN
        }

        /**
         * Gives a WAV cut off ([inspectCutOff]) the sizes of the sound it holds, in whole frames
         * (a half-written last frame is cut away), and pushes it to the disk. Returns what it
         * found the file to be: only a [FileState.CUT_OFF] one is changed. Throws if it can't write.
         */
        internal fun finishCutOff(file: File): FileState {
            RandomAccessFile(file, "rw").use { f ->
                val l = cutOffLayout(f)
                if (l.state != FileState.CUT_OFF) return l.state
                val dataBytes = l.held
                f.setLength(HEADER_BYTES + dataBytes)
                f.seek(0)
                f.write(header(l.sampleRate, l.channels, dataBytes))
                f.fd.sync()
                return l.state
            }
        }

        /** What [cutOffLayout] read: the state, the format, and the sound it holds in whole frames. */
        private class CutOffLayout(val state: FileState, val sampleRate: Int = 0, val channels: Int = 0, val held: Long = 0)

        private fun cutOffLayout(f: RandomAccessFile): CutOffLayout {
            if (f.length() < HEADER_BYTES) {
                // Cut off before its header was whole: nothing of the take in it, if what there is
                // starts as the header does.
                val start = ByteArray(minOf(f.length(), 4L).toInt())
                f.seek(0)
                f.readFully(start)
                val ours = start.contentEquals("RIFF".toByteArray(Charsets.US_ASCII).copyOf(start.size))
                return CutOffLayout(if (ours) FileState.EMPTY else FileState.UNKNOWN)
            }
            val h = ByteArray(HEADER_BYTES)
            f.seek(0)
            f.readFully(h)
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            fun id(at: Int) = String(h, at, 4, Charsets.US_ASCII)
            val form = id(0)
            val ours = (form == "RIFF" || form == "RF64") && id(8) == "WAVE" &&
                id(12) == (if (form == "RF64") "ds64" else "JUNK") && b.getInt(16) == DS64_BYTES &&
                id(48) == "fmt " && b.getInt(52) == 16 && b.getShort(56).toInt() == 1 &&
                b.getShort(70).toInt() == BITS_PER_SAMPLE && id(72) == "data"
            val channels = b.getShort(58).toInt()
            val rate = b.getInt(60)
            if (!ours || channels <= 0 || rate <= 0) return CutOffLayout(FileState.UNKNOWN)
            val blockAlign = AudioFormatSpec.frameBytes(channels)
            val held = (f.length() - HEADER_BYTES) / blockAlign * blockAlign
            // Finished: its size says what it holds. A size it can't hold is a mark of a cut too:
            // a header pushed to the disk before the sound it counts, then a power cut.
            val says = if (form == "RF64") b.getLong(28) else (b.getInt(76).toLong() and 0xFFFFFFFFL).takeIf { b.getInt(76) != UNKNOWN_SIZE }
            val state = when {
                form == "RIFF" && says != null && says <= held -> FileState.FINISHED
                form == "RF64" && says == held -> FileState.FINISHED
                held == 0L -> FileState.EMPTY
                else -> FileState.CUT_OFF
            }
            return CutOffLayout(state, rate, channels, held)
        }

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
