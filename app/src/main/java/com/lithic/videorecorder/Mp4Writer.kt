package com.lithic.videorecorder

import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** What a track holds, as the MP4 must describe it. */
sealed class Mp4Track {
    /**
     * H.264 of [width] x [height], with its sequence and picture parameter sets (NAL units
     * without start codes). [frameUs] is one frame's length: the last frame lasts that long.
     * [color] is how its colours are to be read, if the encoder said.
     */
    class Video(
        val width: Int,
        val height: Int,
        val sps: List<ByteArray>,
        val pps: List<ByteArray>,
        val frameUs: Long,
        val color: VideoColor? = null,
    ) : Mp4Track()

    /** AAC at [sampleRate] with [channels], [config] its AudioSpecificConfig (the encoder's csd-0). */
    class Audio(val sampleRate: Int, val channels: Int, val config: ByteArray, val bitrate: Int) : Mp4Track()
}

/**
 * How a picture's colours are to be read, as an MP4's `colr` box (`nclx`) says it: ISO/IEC
 * 23091-2 code points for the primaries, the transfer function and the matrix, and whether the
 * whole range of values is used (else 16 to 235). Players that aren't told must guess, and a
 * full-range picture guessed limited plays with its shadows crushed and its highlights clipped.
 */
data class VideoColor(val primaries: Int, val transfer: Int, val matrix: Int, val fullRange: Boolean) {
    companion object {
        /** ISO/IEC 23091-2's "unspecified", for each of the three. */
        private const val UNSPECIFIED = 2

        /**
         * What an encoder's output format says of its colours, as Android's own MP4 writer
         * writes it in a `colr` box (its `ColorUtils`).
         *
         * @param standard `MediaFormat.KEY_COLOR_STANDARD`, null if the format hasn't it.
         * @param transfer `MediaFormat.KEY_COLOR_TRANSFER`, likewise.
         * @param range `MediaFormat.KEY_COLOR_RANGE`, likewise.
         * @return null if the format says nothing of them: no box is written then.
         */
        fun of(standard: Int?, transfer: Int?, range: Int?): VideoColor? {
            if (standard == null && transfer == null && range == null) return null
            val (primaries, matrix) = when (standard) {
                MediaFormat.COLOR_STANDARD_BT709 -> 1 to 1
                MediaFormat.COLOR_STANDARD_BT601_PAL -> 5 to 6
                MediaFormat.COLOR_STANDARD_BT601_NTSC -> 6 to 6
                MediaFormat.COLOR_STANDARD_BT2020 -> 9 to 9
                else -> UNSPECIFIED to UNSPECIFIED
            }
            val iso = when (transfer) {
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> 1
                MediaFormat.COLOR_TRANSFER_LINEAR -> 8
                MediaFormat.COLOR_TRANSFER_ST2084 -> 16
                MediaFormat.COLOR_TRANSFER_HLG -> 18
                else -> UNSPECIFIED
            }
            return VideoColor(primaries, iso, matrix, fullRange = range == MediaFormat.COLOR_RANGE_FULL)
        }
    }
}

/** H.264 in Annex B form (NAL units after start codes), as encoders put it out. */
object AnnexB {

    /**
     * Where the NAL units in [data] are, from its position to its limit, without their start
     * codes: (start, end) index pairs, one after the other. Data before the first start code is
     * ignored. One pass, reading the buffer in place.
     */
    private fun ranges(data: ByteBuffer): IntList {
        val bounds = IntList(16)
        val from = data.position()
        val to = data.limit()
        var start = -1 // where the NAL unit being passed over began
        var i = from
        while (i + 2 < to) {
            val third = data.get(i + 2).toInt() and 0xFF
            when {
                // No start code (00 00 01) can begin at i, i+1 or i+2.
                third > 1 -> i += 3
                third == 1 && data.get(i).toInt() == 0 && data.get(i + 1).toInt() == 0 -> {
                    // A four-byte start code has one more zero first.
                    val codeStart = if (i > from && data.get(i - 1).toInt() == 0) i - 1 else i
                    if (start >= 0) {
                        bounds.add(start)
                        bounds.add(codeStart)
                    }
                    start = i + 3
                    i += 3
                }
                else -> i++
            }
        }
        if (start >= 0) {
            bounds.add(start)
            bounds.add(to)
        }
        return bounds
    }

    /** The NAL units in [data], without their start codes. Data before the first start code is ignored. */
    fun nals(data: ByteArray): List<ByteArray> {
        val r = ranges(ByteBuffer.wrap(data))
        return (0 until r.size / 2).map { k -> data.copyOfRange(r[2 * k], r[2 * k + 1]) }
    }

    /** A NAL unit's type (5 a keyframe's slice, 7 an SPS, 8 a PPS, 9 an access unit delimiter). */
    fun type(nal: ByteArray): Int = nal[0].toInt() and 0x1F

    /**
     * [sample] (Annex B, from its position to its limit; left as it is) as an MP4 sample: each NAL
     * unit after a 4-byte length. The parameter sets and access unit delimiters are left out: the
     * track's avcC holds the former, and the latter have no place in MP4. Copies the sample once,
     * straight into its MP4 form: at 4K that is a quarter of a megabyte a frame.
     */
    fun toMp4Sample(sample: ByteBuffer): ByteArray {
        val r = ranges(sample)
        fun kept(k: Int): Boolean {
            val start = r[2 * k]
            if (r[2 * k + 1] <= start) return false
            val type = sample.get(start).toInt() and 0x1F
            return type != SPS && type != PPS && type != AUD
        }
        var total = 0
        for (k in 0 until r.size / 2) if (kept(k)) total += 4 + r[2 * k + 1] - r[2 * k]
        val out = ByteArray(total)
        val source = sample.duplicate()
        var at = 0
        for (k in 0 until r.size / 2) {
            if (!kept(k)) continue
            val length = r[2 * k + 1] - r[2 * k]
            out[at] = (length ushr 24).toByte()
            out[at + 1] = (length ushr 16).toByte()
            out[at + 2] = (length ushr 8).toByte()
            out[at + 3] = length.toByte()
            source.clear()
            source.position(r[2 * k])
            source.get(out, at + 4, length)
            at += 4 + length
        }
        return out
    }

    private const val SPS = 7
    private const val PPS = 8
    private const val AUD = 9
}

/**
 * One MP4 file, written so that a take cut off at any moment (the app killed, the battery dead)
 * still plays, all but its last moments, and a take ended normally is an ordinary MP4 that any
 * editor reads: a "hybrid" MP4, as OBS calls it. What a take cut off loses here is the fragment
 * being gathered (a second of picture, about), and, if the phone itself stops at once, what
 * wasn't yet pushed to the disk itself (every [syncEveryFragments] fragments): an app that is
 * killed has its writes kept by Android, a phone whose battery dies may not.
 *
 * While recording it is a fragmented MP4: an index-less `moov` (with `mvex`) up front, then a
 * fragment about every [fragmentUs] of picture, each a `moof` (that fragment's own small index)
 * and an `mdat` with its samples, starting at a keyframe (as a rule: see [fragmentDue]) and
 * written in one go. On [stop] the
 * whole index is written at the end as an ordinary `moov` (64-bit offsets: no 4 GiB limit), and
 * then the first `moov` and every `moof` are turned into `free` boxes, which readers skip: what is
 * left is an ordinary MP4 with its samples in many `mdat` boxes. The order keeps it playable
 * throughout: until the first `moov` is turned, readers use it and the fragments.
 *
 * The file is written on a thread of its own ([WriteQueue]), so the threads handing it samples
 * never wait for the disk, which may stall for seconds (a slow card, a push to it): [AvMuxer]
 * calls this under the lock that both the picture's and the sound's threads take, and the sound's
 * must keep reading the microphone. [stop] hands the ending to that thread too; [release] waits
 * for it.
 *
 * Called the way [Mp4Part] says, from one thread at a time ([AvMuxer] holds its lock).
 *
 * @param rotationDegrees how far players should turn the picture, clockwise: 0, 90, 180 or 270.
 * @param fragmentUs the picture a fragment holds, about (it ends at the first keyframe after).
 * @param syncEveryFragments how many fragments are written between pushes to the disk itself.
 * @param maxQueuedBytes how much may wait to be written before a write waits for the disk.
 * @param creationTime when the file was made, in MP4's measure ([mp4Time]): galleries and editors
 *   date the video by it.
 * @param fat32Limit what FAT32 holds in a file, which [startFat32Probe] tries to grow past:
 *   [CardFiles.FAT32_MAX_FILE], less in the tests.
 * @param usableSpace the free space where the file is, which [startFat32Probe] leaves enough of.
 */
class Mp4Writer(
    file: File,
    private val rotationDegrees: Int,
    private val fragmentUs: Long = 1_000_000L,
    private val syncEveryFragments: Int = 5,
    maxQueuedBytes: Long = MAX_QUEUED_BYTES,
    private val creationTime: Long = mp4Time(System.currentTimeMillis()),
    private val fat32Limit: Long = CardFiles.FAT32_MAX_FILE,
    private val usableSpace: () -> Long = { CardFiles.freeSpaceBeside(file) },
) : Mp4Part<Mp4Track> {

    private val raf = RandomAccessFile(file, "rw").also { it.setLength(0) }
    private val channel: FileChannel = raf.channel
    private val disk = WriteQueue("mp4-writer", maxQueuedBytes)
    /** Where the next bytes appended will be in the file, once [disk] has written what is before them. */
    private var position = 0L
    private val tracks = ArrayList<TrackState>()
    private var started = false
    private var stopped = false
    private var moovOffset = 0L
    /** The fragmented header as written: the final index is made from it ([Mp4Finish.finalMoov]). */
    private var initialMoov = ByteArray(0)
    private val moofOffsets = LongList()
    private var fragments = 0

    /** One sample waiting for its fragment: its bytes (MP4 form), time in the track's timescale, and whether it is a keyframe. */
    private class Pending(val data: ByteArray, val ticks: Long, val key: Boolean)

    private inner class TrackState(val id: Int, val spec: Mp4Track) {
        val video = spec is Mp4Track.Video
        val timescale: Int = when (spec) {
            is Mp4Track.Video -> VIDEO_TIMESCALE
            is Mp4Track.Audio -> spec.sampleRate
        }

        /** The last sample's length when nothing follows it, in the track's timescale. */
        val lastDuration: Int = when (spec) {
            is Mp4Track.Video -> ticks(spec.frameUs).toInt().coerceAtLeast(1)
            is Mp4Track.Audio -> AAC_FRAME
        }
        val pending = ArrayList<Pending>()
        var pendingBytes = 0L

        /** The whole take, for the final index: one chunk per fragment. */
        val index = SampleIndex()

        fun ticks(us: Long): Long = (us * timescale + 500_000L) / 1_000_000L
    }

    override fun addTrack(format: Mp4Track): Int {
        check(!started) { "track added after start" }
        tracks.add(TrackState(tracks.size + 1, format))
        return tracks.size - 1
    }

    override fun start() {
        check(!started && tracks.isNotEmpty()) { "start without tracks, or twice" }
        started = true
        val out = Boxes()
        out.box("ftyp") {
            fourcc("isom")
            u32(0x200)
            for (brand in listOf("isom", "iso2", "iso5", "iso6", "avc1", "mp41")) fourcc(brand)
        }
        append(out)
        moovOffset = position
        val moov = Boxes()
        moov.box("moov") {
            movieHeader()
            for (t in tracks) trak(t)
            box("mvex") {
                for (t in tracks) box("trex") {
                    u32(0) // version, flags
                    u32(t.id)
                    u32(1) // the sample description
                    u32(0) // default duration, size, flags: every trun says its own
                    u32(0)
                    u32(0)
                }
            }
        }
        initialMoov = moov.array.copyOf(moov.size)
        append(moov)
        force()
    }

    override fun write(track: Int, data: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
        check(started && !stopped) { "sample outside start..stop" }
        // The disk failed a moment ago: the take must hear of it, as it would have at once.
        disk.rethrow()
        val t = tracks[track]
        val bytes = if (t.video) AnnexB.toMp4Sample(data) else data.copyRemaining()
        val ticks = t.ticks(ptsUs)
        if (t.index.firstTicks < 0) t.index.firstTicks = ticks
        if (t.video && fragmentDue(t, ptsUs, keyFrame)) writeFragment(videoNext = ticks, final = false)
        t.pending.add(Pending(bytes, ticks, keyFrame))
        t.pendingBytes += bytes.size
    }

    /**
     * Whether the fragment so far ends before the picture's sample at [ptsUs] ([t] is the picture's
     * track): at a keyframe once it holds [fragmentUs] of picture, less half a frame, so that
     * keyframes a second apart by a clock a hair slow still end one each second; at any frame
     * once it holds [MAX_FRAGMENT_US] or [MAX_FRAGMENT_BYTES], so that an encoder that stops
     * making keyframes doesn't pile the take up in memory, unwritten. (A fragment may start with
     * a frame that leans on the one before: its flags say so.)
     */
    private fun fragmentDue(t: TrackState, ptsUs: Long, keyFrame: Boolean): Boolean {
        val first = t.pending.firstOrNull() ?: return false
        val heldUs = ptsUs - first.ticks * 1_000_000L / t.timescale
        if (heldUs >= MAX_FRAGMENT_US || tracks.sumOf { it.pendingBytes } >= MAX_FRAGMENT_BYTES) return true
        val halfFrameUs = (t.spec as Mp4Track.Video).frameUs / 2
        return keyFrame && heldUs >= fragmentUs - halfFrameUs
    }

    /**
     * Writes the samples gathered so far as one fragment. A sample's length is the time to the
     * next, so each track keeps its last sample back for the next fragment, except the video
     * (whose next, the keyframe at [videoNext], is known) and, [final]ly, every track.
     */
    private fun writeFragment(videoNext: Long?, final: Boolean) {
        class Run(val t: TrackState, val samples: List<Pending>, val durations: IntArray)
        val runs = tracks.mapNotNull { t ->
            val take = when {
                final -> t.pending.size
                t.video && videoNext != null -> t.pending.size
                else -> t.pending.size - 1
            }
            if (take <= 0) return@mapNotNull null
            val samples = t.pending.subList(0, take).toList()
            val durations = IntArray(take) { i ->
                val next = when {
                    i + 1 < take -> samples[i + 1].ticks
                    i + 1 < t.pending.size -> t.pending[i + 1].ticks
                    t.video && videoNext != null -> videoNext
                    else -> -1L
                }
                if (next < 0) t.lastDuration else (next - samples[i].ticks).toInt().coerceAtLeast(1)
            }
            Run(t, samples, durations)
        }
        if (runs.isEmpty()) return
        fragments++
        // The moof first with no data offsets, to know its size; then again with them.
        fun moof(offsets: IntArray): Boxes = Boxes().apply {
            box("moof") {
                box("mfhd") {
                    u32(0)
                    u32(fragments)
                }
                runs.forEachIndexed { k, run ->
                    box("traf") {
                        box("tfhd") {
                            u32(Mp4Finish.TFHD_DEFAULT_BASE_IS_MOOF)
                            u32(run.t.id)
                        }
                        box("tfdt") {
                            u32(0x01000000) // version 1: a 64-bit time
                            u64(run.samples.first().ticks)
                        }
                        box("trun") {
                            u32(Mp4Finish.TRUN_FLAGS)
                            u32(run.samples.size)
                            u32(offsets[k])
                            run.samples.forEachIndexed { i, s ->
                                u32(run.durations[i])
                                u32(s.data.size)
                                u32(if (!run.t.video || s.key) Mp4Finish.SAMPLE_SYNC else Mp4Finish.SAMPLE_NOT_SYNC)
                            }
                        }
                    }
                }
            }
        }
        val moofSize = moof(IntArray(runs.size)).size
        val offsets = IntArray(runs.size)
        var at = moofSize + 8 // past the mdat's header
        runs.forEachIndexed { k, run ->
            offsets[k] = at
            at += run.samples.sumOf { it.data.size }
        }
        val fragmentStart = position
        val mdatSize = 8L + runs.sumOf { r -> r.samples.sumOf { it.data.size.toLong() } }
        val head = moof(offsets)
        head.u32(mdatSize.toInt())
        head.fourcc("mdat")
        val segments = ArrayList<Segment>()
        segments.add(head.segment())
        runs.forEach { run -> run.samples.forEach { segments.add(Segment(it.data, it.data.size)) } }
        append(segments)
        moofOffsets.add(fragmentStart)
        runs.forEachIndexed { k, run ->
            val t = run.t
            val index = t.index
            index.chunkOffsets.add(fragmentStart + offsets[k])
            index.chunkCounts.add(run.samples.size)
            run.samples.forEachIndexed { i, s ->
                index.sizes.add(s.data.size)
                index.durations.add(run.durations[i])
                if (!t.video || s.key) index.syncSamples.add(index.sizes.size)
            }
            t.pendingBytes -= run.samples.sumOf { it.data.size.toLong() }
            t.pending.subList(0, run.samples.size).clear()
        }
        if (fragments % syncEveryFragments == 0) force()
    }

    /**
     * Ends the file: the samples still held as a last fragment, then the whole index at the end,
     * then the fragmented header and the fragments' own indexes turned into `free` boxes. All of
     * it is written in the background, after what came before: [release] waits for it, and
     * throws what went wrong. Until the first `moov` is turned, the file stays a playable
     * fragmented MP4.
     */
    override fun stop() {
        check(started) { "stop without start" }
        if (stopped) return
        stopped = true
        writeFragment(videoNext = null, final = true)
        append(Mp4Finish.finalMoov(initialMoov, tracks.associate { it.id to it.index }))
        force()
        markFree(longArrayOf(moovOffset))
        force()
        markFree(moofOffsets.toArray())
        force()
        disk.finish()
    }

    /**
     * Waits for everything handed to the disk to be written, then closes the file; throws what
     * went wrong writing it. A file not [stop]ped (the take failed) keeps what was written: its
     * fragments play.
     */
    override fun release() {
        try {
            disk.finish()
            disk.await()
        } finally {
            try { channel.close() } catch (_: Throwable) {}
            try { raf.close() } catch (_: Throwable) {}
        }
    }

    /** Turns the boxes at [offsets] into `free` boxes, which readers skip: one job, however many. */
    private fun markFree(offsets: LongArray) {
        disk.submit(FREE.size.toLong() * offsets.size) {
            for (offset in offsets) {
                // Four bytes where the file was written long ago: in place, by position.
                val type = ByteBuffer.wrap(FREE)
                var at = offset + 4
                while (type.hasRemaining()) at += channel.write(type, at)
            }
        }
    }

    /** The first [length] bytes of [bytes]: part of what [append] writes. */
    private class Segment(val bytes: ByteArray, val length: Int)

    private fun append(out: Boxes) = append(listOf(out.segment()))

    /**
     * Appends [segments] (kept, not copied, until written) to the file, after everything before.
     * Written from the arrays themselves (`RandomAccessFile.write`), not through NIO, whose
     * writes of heap buffers copy each one into a direct buffer first, and keep those for reuse.
     */
    private fun append(segments: List<Segment>) {
        val bytes = segments.sumOf { it.length.toLong() }
        position += bytes
        disk.submit(bytes) { for (s in segments) raf.write(s.bytes, 0, s.length) }
    }

    private fun Boxes.segment() = Segment(array, size)

    /** Pushes what is written so far to the disk itself, after it is written. */
    private fun force() = disk.submit(0L) { channel.force(false) }

    /**
     * Tries, after what is queued before it, whether the file can grow past what FAT32 holds
     * ([CardFiles.canGrowPast]): what the card's mount didn't say. Not if that would grow the file
     * by more than [maxProbeGrowth] for what it holds (a take cut off during the try must still
     * look cut off to [Mp4Finish]), nor with too little free space for the growth and a margin,
     * rather than run the card out of space: then, as when the try can't tell, [onNoAnswer] is
     * told why, so the take splits and nothing is learnt of the card. A try that can't put the
     * file back as it was fails the file, as a failed write does.
     */
    override fun startFat32Probe(onAnswer: (Boolean) -> Unit, onNoAnswer: (why: String) -> Unit) {
        // Counted now, in order with the queue: what the file holds when the try comes to run.
        val samples = samplesWritten
        disk.submit(0L) {
            var why = "the try failed other than as FAT32 refuses, or the file's length couldn't be read"
            val answer = CardFiles.canGrowPast(raf, fat32Limit) { growth ->
                when {
                    growth > maxProbeGrowth(samples) -> {
                        why = "it would grow the file by ${growth shr 20} MB, more than ${maxProbeGrowth(samples) shr 20} MB"
                        false
                    }
                    usableSpace() < growth + PROBE_FREE_MARGIN_BYTES -> {
                        why = "too little free space for its ${growth shr 20} MB"
                        false
                    }
                    else -> true
                }
            }
            if (answer != null) onAnswer(answer) else onNoAnswer(why)
        }
    }

    /** The samples handed to the disk so far, in fragments: what the file will hold once they are written. */
    internal val samplesWritten: Long get() = tracks.sumOf { it.index.sizes.size.toLong() }

    /** The fragmented header's movie header: no length yet ([Mp4Finish.finalMoov] puts it in). */
    private fun Boxes.movieHeader() = box("mvhd") {
        u32(0x01000000) // version 1
        u64(creationTime)
        u64(creationTime) // modified: when made
        u32(MOVIE_TIMESCALE)
        u64(0) // duration
        u32(0x00010000) // rate 1.0
        u16(0x0100) // volume 1.0
        zeros(10)
        matrix(0)
        zeros(24)
        u32(tracks.size + 1)
    }

    /**
     * A track as the fragmented header has it: no length yet, and an empty sample table (the
     * fragments hold the samples). [Mp4Finish.finalMoov] makes the final one from it.
     */
    private fun Boxes.trak(t: TrackState) = box("trak") {
        box("tkhd") {
            u32(0x01000003) // version 1; enabled, in the movie
            u64(creationTime)
            u64(creationTime)
            u32(t.id)
            u32(0)
            u64(0) // duration
            zeros(8)
            u16(0) // layer
            u16(0) // alternate group
            u16(if (t.video) 0 else 0x0100) // volume
            u16(0)
            matrix(if (t.video) rotationDegrees else 0)
            val spec = t.spec
            u32(if (spec is Mp4Track.Video) spec.width shl 16 else 0)
            u32(if (spec is Mp4Track.Video) spec.height shl 16 else 0)
        }
        box("mdia") {
            box("mdhd") {
                u32(0x01000000)
                u64(creationTime)
                u64(creationTime)
                u32(t.timescale)
                u64(0) // duration
                u16(0x55C4) // "und"
                u16(0)
            }
            box("hdlr") {
                u32(0)
                u32(0)
                fourcc(if (t.video) "vide" else "soun")
                zeros(12)
                bytes((if (t.video) "VideoHandler" else "SoundHandler").toByteArray(Charsets.US_ASCII))
                u8(0)
            }
            box("minf") {
                if (t.video) box("vmhd") {
                    u32(1)
                    zeros(8)
                } else box("smhd") {
                    u32(0)
                    zeros(4)
                }
                box("dinf") {
                    box("dref") {
                        u32(0)
                        u32(1)
                        box("url ") { u32(1) } // the samples are in this file
                    }
                }
                box("stbl") {
                    box("stsd") {
                        u32(0)
                        u32(1)
                        sampleEntry(t.spec)
                    }
                    emptySampleTables()
                }
            }
        }
    }

    private fun Boxes.emptySampleTables() {
        box("stts") { u32(0); u32(0) }
        box("stsc") { u32(0); u32(0) }
        box("stsz") { u32(0); u32(0); u32(0) }
        box("stco") { u32(0); u32(0) }
    }

    private fun Boxes.sampleEntry(spec: Mp4Track) = when (spec) {
        is Mp4Track.Video -> box("avc1") {
            zeros(6)
            u16(1) // data reference
            zeros(16)
            u16(spec.width)
            u16(spec.height)
            u32(0x00480000) // 72 dpi
            u32(0x00480000)
            u32(0)
            u16(1) // frames per sample
            zeros(32) // compressor name
            u16(0x0018) // depth
            u16(0xFFFF)
            box("avcC") {
                val sps = spec.sps.first()
                u8(1)
                u8(sps[1].toInt() and 0xFF) // profile
                u8(sps[2].toInt() and 0xFF) // its compatibility flags
                u8(sps[3].toInt() and 0xFF) // level
                u8(0xFF) // 4-byte NAL lengths
                u8(0xE0 or spec.sps.size)
                for (s in spec.sps) {
                    u16(s.size)
                    bytes(s)
                }
                u8(spec.pps.size)
                for (p in spec.pps) {
                    u16(p.size)
                    bytes(p)
                }
            }
            spec.color?.let { c ->
                box("colr") {
                    fourcc("nclx")
                    u16(c.primaries)
                    u16(c.transfer)
                    u16(c.matrix)
                    u8(if (c.fullRange) 0x80 else 0)
                }
            }
        }
        is Mp4Track.Audio -> box("mp4a") {
            zeros(6)
            u16(1)
            zeros(8)
            u16(spec.channels)
            u16(16)
            u32(0)
            // 16.16; a rate past 16 bits is left to the AudioSpecificConfig, as ffmpeg does.
            u32(if (spec.sampleRate <= 0xFFFF) spec.sampleRate shl 16 else 0)
            box("esds") {
                u32(0)
                val config = spec.config
                descriptor(0x03, 3 + (2 + 13 + 2 + config.size) + 3) {
                    u16(0) // ES_ID
                    u8(0)
                    descriptor(0x04, 13 + 2 + config.size) {
                        u8(0x40) // MPEG-4 audio
                        u8(0x15) // audio stream
                        u8(0); u16(0) // buffer size
                        u32(spec.bitrate)
                        u32(spec.bitrate)
                        descriptor(0x05, config.size) { bytes(config) }
                    }
                    descriptor(0x06, 1) { u8(0x02) }
                }
            }
        }
    }

    /** The 3x3 display matrix turning the picture [degrees] clockwise, as Android's own MP4 writer writes it. */
    private fun Boxes.matrix(degrees: Int) {
        val (a, b, c, d) = when ((degrees % 360 + 360) % 360) {
            90 -> listOf(0, 0x10000, -0x10000, 0)
            180 -> listOf(-0x10000, 0, 0, -0x10000)
            270 -> listOf(0, -0x10000, 0x10000, 0)
            else -> listOf(0x10000, 0, 0, 0x10000)
        }
        u32(a); u32(b); u32(0)
        u32(c); u32(d); u32(0)
        u32(0); u32(0); u32(0x40000000)
    }

    companion object {
        /** Seconds from 1904, when MP4's times count from, to 1970, when Unix's do. */
        private const val SECONDS_1904_TO_1970 = 2_082_844_800L

        /** [unixMs] (milliseconds since 1970, UTC) as MP4 times are kept: seconds since 1904. */
        fun mp4Time(unixMs: Long): Long = Math.floorDiv(unixMs, 1000L) + SECONDS_1904_TO_1970

        /** The picture's timescale: the 90 kHz clock of MPEG video. The sound's is its sample rate. */
        private const val VIDEO_TIMESCALE = 90_000
        private const val MOVIE_TIMESCALE = 1000
        private const val AAC_FRAME = 1024

        /** A fragment ends past this much data, at the next frame, keyframe or not. */
        internal const val MAX_FRAGMENT_BYTES = 32L shl 20

        /** A fragment ends past this much picture, at the next frame, keyframe or not. */
        private const val MAX_FRAGMENT_US = 5_000_000L

        /**
         * How much may wait to be written: several seconds of the highest bitrate (100 Mbit/s is
         * 12.5 MB a second), enough for a slow card's stalls.
         */
        private const val MAX_QUEUED_BYTES = 64L shl 20

        private val FREE = "free".toByteArray(Charsets.US_ASCII)

        /** Free space to leave beyond the try's growth: the take's WAV goes on writing meanwhile, and the MP4 after it. */
        private const val PROBE_FREE_MARGIN_BYTES = 256L shl 20

        /**
         * The most [startFat32Probe] may grow a file holding [samples] by: what a take cut off
         * with them can leave ([Mp4Finish.cutAllowance]), less a margin, so that one cut off
         * during the try still counts as cut off (checked in Mp4WriterTest). The try grows it by
         * what [MuxCore.PROBE_MARGIN_BYTES] leaves, the fragment held in memory, and the index's
         * share MuxCore counts for each sample, which this allows for too (also checked).
         */
        internal fun maxProbeGrowth(samples: Long): Long = Mp4Finish.cutAllowance(samples) - PROBE_CUT_MARGIN_BYTES

        /** How far under [Mp4Finish.cutAllowance] the try keeps. */
        private const val PROBE_CUT_MARGIN_BYTES = 32L shl 20

    }
}

/** Big-endian bytes, with boxes that know their sizes. */
internal class Boxes {
    private var bytes = ByteArray(4096)
    var size = 0
        private set

    private fun room(n: Int) {
        if (size + n > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + n))
    }

    fun u8(v: Int) {
        room(1)
        bytes[size++] = v.toByte()
    }

    fun u16(v: Int) {
        u8(v ushr 8)
        u8(v)
    }

    fun u32(v: Int) {
        u16(v ushr 16)
        u16(v)
    }

    fun u64(v: Long) {
        u32((v ushr 32).toInt())
        u32(v.toInt())
    }

    fun zeros(n: Int) {
        room(n)
        size += n
    }

    fun bytes(b: ByteArray) {
        room(b.size)
        b.copyInto(bytes, size)
        size += b.size
    }

    fun fourcc(s: String) = bytes(s.toByteArray(Charsets.US_ASCII))

    /** A box of [type] holding what [content] writes. */
    fun box(type: String, content: Boxes.() -> Unit) {
        val start = size
        u32(0)
        fourcc(type)
        content()
        val length = size - start
        bytes[start] = (length ushr 24).toByte()
        bytes[start + 1] = (length ushr 16).toByte()
        bytes[start + 2] = (length ushr 8).toByte()
        bytes[start + 3] = length.toByte()
    }

    /** An MPEG-4 descriptor: its tag, a one-byte length (all of these are short), then [content]. */
    fun descriptor(tag: Int, length: Int, content: Boxes.() -> Unit) {
        u8(tag)
        u8(length)
        val start = size
        content()
        check(size - start == length) { "descriptor $tag: $length bytes said, ${size - start} written" }
    }

    /** The bytes written so far: the first [size] of this array, which is the builder's own. */
    val array: ByteArray get() = bytes
}

/** A growable list of ints without boxing. */
internal class IntList(capacity: Int = 256) {
    private var a = IntArray(maxOf(capacity, 1))
    var size = 0
        private set

    fun add(v: Int) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = v
    }

    operator fun get(i: Int) = a[i]

    fun sum(): Long {
        var s = 0L
        for (i in 0 until size) s += a[i]
        return s
    }
}

/** A growable list of longs without boxing. */
internal class LongList {
    private var a = LongArray(256)
    var size = 0
        private set

    fun add(v: Long) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = v
    }

    operator fun get(i: Int) = a[i]

    fun toArray(): LongArray = a.copyOf(size)
}
