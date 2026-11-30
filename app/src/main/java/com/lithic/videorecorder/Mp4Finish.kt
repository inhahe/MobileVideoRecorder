package com.lithic.videorecorder

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** What a take's file was left as, for [TakeRepair]: by [Mp4Finish.inspect] or [WavPcmEncoder.inspectCutOff]. */
internal enum class FileState {
    /** Whole already: nothing to do. */
    FINISHED,
    /** Cut off: it plays as it is, but isn't whole. Finishing it makes it so. */
    CUT_OFF,
    /** Cut off before any of the take reached it: nothing in it to keep. */
    EMPTY,
    /** Not a file this app wrote, or damaged past what this mends: left alone. */
    UNKNOWN,
}

/**
 * A track's whole index, as an ordinary MP4's sample table holds it: each sample's size and
 * duration (in the track's timescale), which samples are sync samples (1-based), the chunks
 * (one a fragment: where its samples start, how many there are), and the first sample's time.
 */
internal class SampleIndex {
    val sizes = IntList()
    val durations = IntList()
    val syncSamples = IntList()
    val chunkOffsets = LongList()
    val chunkCounts = IntList()
    /** The first sample's time in the track's timescale; -1 before there is one. */
    var firstTicks = -1L
}

/**
 * Making a fragmented MP4 that [Mp4Writer] wrote an ordinary one: its whole index as a `moov` at
 * the end ([finalMoov]), then the fragmented header and the fragments' own indexes turned into
 * `free` boxes, which readers skip. [Mp4Writer.stop] does it as a take ends, from what it kept;
 * for a take cut off (the app killed, the battery dead), [finish] does it afterwards from the
 * file alone, reading the index back out of the fragments. Both build the index with
 * [finalMoov], so a take finished either way is the same file. Pure (`java.io`).
 *
 * Only this app's own layout is read: `ftyp`, the fragmented `moov` (version 1 headers, `mvex`),
 * then `moof`+`mdat` pairs whose `tfhd` counts from the `moof` and whose `trun`s give every
 * sample's duration, size and flags. Anything else is [FileState.UNKNOWN] and left alone.
 */
internal object Mp4Finish {

    /** What [file] is: see [FileState]. Never throws: what can't be read is [FileState.UNKNOWN]. */
    fun inspect(file: File): FileState = try {
        RandomAccessFile(file, "r").use { layout(it).state }
    } catch (_: Exception) {
        FileState.UNKNOWN
    }

    /**
     * Makes the cut-off take in [file] an ordinary MP4, in the order [Mp4Writer.stop] does it, so
     * that it can be cut off again at any step and finished later: what follows the last whole
     * fragment is cut away (a fragment half written when the take was cut off), the index is
     * appended, then the fragmented header and the fragments' indexes turned `free`, each step
     * pushed to the disk before the next. Returns what it found the file to be before: only a
     * [FileState.CUT_OFF] file is changed. Throws [IOException] if writing fails.
     */
    fun finish(file: File): FileState {
        RandomAccessFile(file, "rw").use { f ->
            val l = try {
                layout(f)
            } catch (_: IllegalArgumentException) {
                return FileState.UNKNOWN
            }
            if (l.state != FileState.CUT_OFF) return l.state
            if (l.finalMoov == null) {
                val indexes = l.trackIds.associateWith { SampleIndex() }
                for (fragment in l.fragments) for (run in fragment.runs) {
                    val index = indexes[run.trackId] ?: throw IllegalStateException("a fragment of track ${run.trackId}, which the file hasn't")
                    if (index.firstTicks < 0) index.firstTicks = run.baseTicks
                    index.chunkOffsets.add(run.dataOffset)
                    index.chunkCounts.add(run.sizes.size)
                    for (i in run.sizes.indices) {
                        index.sizes.add(run.sizes[i])
                        index.durations.add(run.durations[i])
                        if (run.sync[i]) index.syncSamples.add(index.sizes.size)
                    }
                }
                val moov = finalMoov(l.initialMoov, indexes)
                f.setLength(l.fragmentsEnd)
                f.seek(l.fragmentsEnd)
                f.write(moov.array, 0, moov.size)
                f.fd.sync()
            }
            markFree(f, l.initialOffset)
            f.fd.sync()
            for (moof in l.moofs) markFree(f, moof)
            f.fd.sync()
            return FileState.CUT_OFF
        }
    }

    /**
     * The whole take's `moov`, from [initialMoov] (the fragmented one [Mp4Writer.start] wrote,
     * whole box) and each track's index by its id: the same boxes, `mvex` left out, the
     * durations put in, a track that starts after time 0 given an edit list that waits for it,
     * and each sample table filled in. Throws [IllegalArgumentException] if [initialMoov] isn't
     * this app's.
     */
    fun finalMoov(initialMoov: ByteArray, indexes: Map<Int, SampleIndex>): Boxes {
        val moov = BoxAt.whole(initialMoov)
        require(moov.type == "moov") { "not a moov" }
        val mvhd = moov.child("mvhd")
        require(mvhd.version == 1) { "mvhd version ${mvhd.version}" }
        val movieTimescale = mvhd.u32(MVHD_TIMESCALE)
        // Each track by where its trak is in the moov.
        val tracks = moov.children().filter { it.type == "trak" }.associate { trak ->
            val tkhd = trak.child("tkhd")
            val mdia = trak.child("mdia")
            val mdhd = mdia.child("mdhd")
            require(tkhd.version == 1 && mdhd.version == 1) { "tkhd/mdhd not version 1" }
            val id = tkhd.u32(TKHD_TRACK_ID).toInt()
            val video = mdia.child("hdlr").fourcc(HDLR_TYPE) == "vide"
            trak.start to FinalTrack(trak, indexes[id] ?: SampleIndex(), video, movieTimescale, mdhd.u32(MDHD_TIMESCALE))
        }

        val out = Boxes()
        out.box("moov") {
            for (child in moov.children()) when (child.type) {
                "mvhd" -> bytes(child.withU64(MVHD_DURATION, tracks.values.maxOfOrNull { it.movieDuration } ?: 0L))
                "trak" -> trak(tracks.getValue(child.start))
                "mvex" -> {} // the fragments' defaults: no fragments now
                else -> bytes(child.raw())
            }
        }
        return out
    }

    /** A track as the final index has it: [trak] from the fragmented header, [index] its samples. */
    private class FinalTrack(val trak: BoxAt, val index: SampleIndex, val video: Boolean, val movieTimescale: Long, val timescale: Long) {
        val startTicks = index.firstTicks.coerceAtLeast(0)
        val mediaTicks = index.durations.sum()
        /** In the movie's timescale, the start offset included. */
        val movieDuration = (startTicks + mediaTicks) * movieTimescale / timescale
    }

    private fun Boxes.trak(t: FinalTrack) = box("trak") {
        for (child in t.trak.children()) when (child.type) {
            "tkhd" -> {
                bytes(child.withU64(TKHD_DURATION, t.movieDuration))
                // A track starting after time 0 (the sound in a part that began on a keyframe) waits for it.
                if (t.startTicks > 0) box("edts") {
                    box("elst") {
                        u32(0x01000000) // version 1
                        u32(2)
                        u64(t.startTicks * t.movieTimescale / t.timescale) // an empty edit: nothing yet
                        u64(-1L)
                        u32(0x00010000)
                        u64(t.mediaTicks * t.movieTimescale / t.timescale)
                        u64(0)
                        u32(0x00010000)
                    }
                }
            }
            "mdia" -> box("mdia") {
                for (m in child.children()) when (m.type) {
                    "mdhd" -> bytes(m.withU64(MDHD_DURATION, t.mediaTicks))
                    "minf" -> box("minf") {
                        for (n in m.children()) when (n.type) {
                            "stbl" -> box("stbl") {
                                bytes(n.child("stsd").raw())
                                sampleTables(t.index, t.video)
                            }
                            else -> bytes(n.raw())
                        }
                    }
                    else -> bytes(m.raw())
                }
            }
            "edts" -> {} // made afresh above
            else -> bytes(child.raw())
        }
    }

    /** One `trun`: [trackId]'s samples in a fragment, from [dataOffset] in the file. */
    private class Run(val trackId: Int, val baseTicks: Long, val dataOffset: Long, val durations: IntArray, val sizes: IntArray, val sync: BooleanArray)

    private class Fragment(val runs: List<Run>)

    /** What a file holds, as far as it is whole. */
    private class Layout(
        val state: FileState,
        val initialOffset: Long,
        val initialMoov: ByteArray,
        val trackIds: List<Int>,
        val fragments: List<Fragment>,
        /** Where the last whole fragment ends: what follows it is cut away. */
        val fragmentsEnd: Long,
        /** The `moof` boxes still typed so, to be turned `free`. */
        val moofs: List<Long>,
        /** The index at the end, if it was written whole. */
        val finalMoov: Long?,
    )

    /** Reads [f]'s top-level boxes as far as they are whole. Throws [IllegalArgumentException] if it isn't this app's. */
    private fun layout(f: RandomAccessFile): Layout {
        val length = f.length()
        class Top(val offset: Long, val type: String, val size: Long)
        val tops = ArrayList<Top>()
        var at = 0L
        val head = ByteArray(8)
        while (at + 8 <= length) {
            f.seek(at)
            f.readFully(head)
            val size = BoxAt.u32(head, 0)
            if (size < 8 || at + size > length) break // half written: the file is whole up to here
            tops.add(Top(at, String(head, 4, 4, Charsets.US_ASCII), size))
            at += size
        }
        require(tops.size >= 2 && tops[0].type == "ftyp") { "no ftyp" }
        fun read(t: Top): ByteArray {
            require(t.size <= MAX_HEADER_BYTES) { "a ${t.type} of ${t.size} bytes" }
            val bytes = ByteArray(t.size.toInt())
            f.seek(t.offset)
            f.readFully(bytes)
            return bytes
        }
        // The fragmented header, still a moov, or turned free once the index was written.
        val initialTop = tops[1]
        require(initialTop.type == "moov" || initialTop.type == "free") { "no moov after ftyp" }
        val initialMoov = read(initialTop).also { System.arraycopy("moov".toByteArray(Charsets.US_ASCII), 0, it, 4, 4) }
        val initial = BoxAt.whole(initialMoov)
        require(initial.children().any { it.type == "mvex" }) { "not fragmented" }
        val trackIds = initial.children().filter { it.type == "trak" }.map { it.child("tkhd").u32(TKHD_TRACK_ID).toInt() }

        val fragments = ArrayList<Fragment>()
        val moofs = ArrayList<Long>()
        var fragmentsEnd = initialTop.offset + initialTop.size
        var finalMoov: Long? = null
        var i = 2
        while (i < tops.size) {
            val t = tops[i]
            if (t.type == "moov" && i == tops.size - 1) {
                // The index, if it is one: the whole take's (no mvex), written last.
                val moov = BoxAt.whole(read(t))
                if (moov.children().none { it.type == "mvex" } && moov.children().any { it.type == "trak" }) finalMoov = t.offset
                break
            }
            val mdat = tops.getOrNull(i + 1)
            if ((t.type != "moof" && t.type != "free") || mdat?.type != "mdat") break
            val moofBytes = read(t)
            val fragment = fragmentOf(BoxAt.whole(moofBytes), t.offset, mdat.offset + 8, mdat.offset + mdat.size) ?: break
            fragments.add(fragment)
            if (t.type == "moof") moofs.add(t.offset)
            fragmentsEnd = mdat.offset + mdat.size
            i += 2
        }
        val state = when {
            finalMoov != null -> if (initialTop.type == "free" && moofs.isEmpty()) FileState.FINISHED else FileState.CUT_OFF
            fragments.isEmpty() -> FileState.EMPTY
            else -> FileState.CUT_OFF
        }
        return Layout(state, initialTop.offset, initialMoov, trackIds, fragments, fragmentsEnd, moofs, finalMoov)
    }

    /**
     * The fragment whose `moof` is [moof] (at [offset] in the file; its type may say `free`, if it
     * was turned so), its samples in the `mdat` payload from [dataStart] to [dataEnd]; null if it
     * isn't one of this app's, or its samples aren't all there.
     */
    private fun fragmentOf(moof: BoxAt, offset: Long, dataStart: Long, dataEnd: Long): Fragment? {
        val children = moof.children()
        if (children.firstOrNull()?.type != "mfhd") return null
        val runs = ArrayList<Run>()
        for (traf in children.filter { it.type == "traf" }) {
            val tfhd = traf.childOrNull("tfhd") ?: return null
            if (tfhd.u32(8) and TFHD_DEFAULT_BASE_IS_MOOF.toLong() == 0L) return null
            val trackId = tfhd.u32(12).toInt()
            val tfdt = traf.childOrNull("tfdt") ?: return null
            if (tfdt.version != 1) return null
            val baseTicks = tfdt.u64(12)
            for (trun in traf.children().filter { it.type == "trun" }) {
                if (trun.u32(8) and 0xFFFFFFL != TRUN_FLAGS.toLong()) return null
                val count = trun.u32(12).toInt()
                if (count < 0 || trun.size < 20 + 12L * count) return null
                val dataOffset = offset + trun.s32(16)
                val durations = IntArray(count)
                val sizes = IntArray(count)
                val sync = BooleanArray(count)
                var end = dataOffset
                for (k in 0 until count) {
                    durations[k] = trun.u32(20 + 12 * k).toInt()
                    sizes[k] = trun.u32(24 + 12 * k).toInt()
                    sync[k] = trun.u32(28 + 12 * k) and SAMPLE_IS_NON_SYNC == 0L
                    end += sizes[k].toLong() and 0xFFFFFFFFL
                }
                if (dataOffset < dataStart || end > dataEnd) return null
                runs.add(Run(trackId, baseTicks, dataOffset, durations, sizes, sync))
            }
        }
        return Fragment(runs)
    }

    /** Turns the box at [offset] into a `free` box, which readers skip. */
    private fun markFree(f: RandomAccessFile, offset: Long) {
        f.seek(offset + 4)
        f.write(FREE)
    }

    private val FREE = "free".toByteArray(Charsets.US_ASCII)

    /** A box's header and fragmented indexes are small; a larger one isn't this app's. */
    private const val MAX_HEADER_BYTES = 64L shl 20

    // Where fields are in this app's version 1 boxes, from the box's start.
    private const val MVHD_TIMESCALE = 28
    private const val MVHD_DURATION = 32
    private const val TKHD_TRACK_ID = 28
    private const val TKHD_DURATION = 36
    private const val MDHD_TIMESCALE = 28
    private const val MDHD_DURATION = 32
    private const val HDLR_TYPE = 16

    const val TFHD_DEFAULT_BASE_IS_MOOF = 0x020000
    /** trun: data offset, and each sample's duration, size and flags. */
    const val TRUN_FLAGS = 0x000001 or 0x000100 or 0x000200 or 0x000400
    const val SAMPLE_SYNC = 0x02000000 // depends on no other sample
    const val SAMPLE_NOT_SYNC = 0x01010000 // depends on others; not a sync sample
    private const val SAMPLE_IS_NON_SYNC = 0x00010000L
}

/**
 * A track's sample table: `stts` (durations, one entry per run of equal ones), `stss` for the
 * picture (its sync samples), `stsc` (samples per chunk), `stsz` (sizes) and `co64` (64-bit chunk
 * offsets: no 4 GiB limit).
 */
internal fun Boxes.sampleTables(index: SampleIndex, video: Boolean) {
    box("stts") {
        // Counted first, so that a long take's million samples make no objects.
        u32(0)
        val d = index.durations
        var entries = 0
        for (i in 0 until d.size) if (i == 0 || d[i] != d[i - 1]) entries++
        u32(entries)
        var i = 0
        while (i < d.size) {
            var j = i + 1
            while (j < d.size && d[j] == d[i]) j++
            u32(j - i)
            u32(d[i])
            i = j
        }
    }
    if (video) box("stss") {
        u32(0)
        u32(index.syncSamples.size)
        for (i in 0 until index.syncSamples.size) u32(index.syncSamples[i])
    }
    box("stsc") {
        u32(0)
        // One entry per run of chunks with the same count: (first chunk, samples, description).
        var entries = 0
        for (c in 0 until index.chunkCounts.size) if (c == 0 || index.chunkCounts[c] != index.chunkCounts[c - 1]) entries++
        u32(entries)
        for (c in 0 until index.chunkCounts.size) {
            if (c > 0 && index.chunkCounts[c] == index.chunkCounts[c - 1]) continue
            u32(c + 1)
            u32(index.chunkCounts[c])
            u32(1)
        }
    }
    box("stsz") {
        u32(0)
        u32(0)
        u32(index.sizes.size)
        for (i in 0 until index.sizes.size) u32(index.sizes[i])
    }
    box("co64") {
        u32(0)
        u32(index.chunkOffsets.size)
        for (i in 0 until index.chunkOffsets.size) u64(index.chunkOffsets[i])
    }
}

/** A box in [bytes]: [size] bytes from [start], its header included. Read-only, big-endian. */
internal class BoxAt(private val bytes: ByteArray, val start: Int, val size: Int) {
    val type: String get() = String(bytes, start + 4, 4, Charsets.US_ASCII)

    /** A full box's version (its first payload byte). */
    val version: Int get() = bytes[start + 8].toInt() and 0xFF

    /** The boxes inside, for a box that holds only boxes. */
    fun children(): List<BoxAt> {
        val out = ArrayList<BoxAt>()
        var at = start + 8
        val end = start + size
        while (at + 8 <= end) {
            val s = u32(bytes, at)
            require(s >= 8 && at + s <= end) { "a box runs past its parent" }
            out.add(BoxAt(bytes, at, s.toInt()))
            at += s.toInt()
        }
        return out
    }

    fun childOrNull(type: String): BoxAt? = children().firstOrNull { it.type == type }

    fun child(type: String): BoxAt = requireNotNull(childOrNull(type)) { "no $type in ${this.type}" }

    fun u32(at: Int): Long = u32(bytes, start + at)

    fun s32(at: Int): Long = u32(at).toInt().toLong()

    fun u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)

    fun fourcc(at: Int): String = String(bytes, start + at, 4, Charsets.US_ASCII)

    fun raw(): ByteArray = bytes.copyOfRange(start, start + size)

    /** This box's bytes with the 64-bit field at [at] (from its start) set to [value]. */
    fun withU64(at: Int, value: Long): ByteArray = raw().also { r ->
        for (k in 0 until 8) r[at + k] = (value ushr (56 - 8 * k)).toByte()
    }

    companion object {
        /** [bytes] as one box, all of it. */
        fun whole(bytes: ByteArray): BoxAt {
            require(bytes.size >= 8 && u32(bytes, 0) == bytes.size.toLong()) { "not one whole box" }
            return BoxAt(bytes, 0, bytes.size)
        }

        fun u32(b: ByteArray, at: Int): Long =
            ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or
                ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)
    }
}
