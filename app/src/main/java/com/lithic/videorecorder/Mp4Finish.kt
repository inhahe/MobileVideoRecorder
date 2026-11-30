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
    /** Cut off before any of the take reached it whole: nothing in it to keep. */
    EMPTY,
    /** Read, but not laid out as this app writes, or damaged past what this mends: left alone. */
    UNKNOWN,
    /** Can't be read now (its card out, the access to it withdrawn): to be looked at again later. */
    UNREACHABLE,
    /** Not there, on storage that is: deleted. */
    GONE,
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
 * sample's duration, size and flags, and at the end, once finished, the whole index. A box that
 * runs past the end of the file is where the take was cut off; anything else out of place,
 * whole, is [FileState.UNKNOWN], and the file is left alone.
 */
internal object Mp4Finish {

    /**
     * What [file] is: see [FileState]. Never throws: a file that can't be opened or read is
     * [FileState.UNREACHABLE], one that reads as nonsense [FileState.UNKNOWN]. Reads every
     * fragment's index, keeping nothing of it.
     */
    fun inspect(file: File, maxCutBytes: Long = MAX_CUT_BYTES): FileState = try {
        RandomAccessFile(file, "r").use { layout(it, index = false, maxCutBytes).state }
    } catch (_: IOException) {
        FileState.UNREACHABLE
    } catch (_: RuntimeException) {
        FileState.UNKNOWN // a field past the end of its box, say: damaged, not this app's to mend
    }

    /**
     * Makes the cut-off take in [file] an ordinary MP4, in the order [Mp4Writer.stop] does it, so
     * that it can be cut off again at any step and finished later. What the take got whole is
     * kept, to the last whole sample: a fragment cut off within its samples keeps those that
     * reached the disk whole, its `mdat` shortened to them; only a sample half written, and what
     * follows it, is cut away. Then the index is appended, and the fragmented header and the
     * fragments' indexes turned `free`, each step pushed to the disk before the next. Returns
     * what it found the file to be: only a [FileState.CUT_OFF] file is changed. Throws
     * [IOException] if reading or writing fails.
     */
    fun finish(file: File, maxCutBytes: Long = MAX_CUT_BYTES): FileState {
        RandomAccessFile(file, "rw").use { f ->
            val l = try {
                layout(f, index = true, maxCutBytes)
            } catch (e: IOException) {
                throw e
            } catch (_: RuntimeException) {
                return FileState.UNKNOWN
            }
            if (l.state != FileState.CUT_OFF) return l.state
            if (l.finalMoov == null) {
                val moov = finalMoov(l.initialMoov, l.indexes)
                f.setLength(l.keptEnd)
                l.partialMdat?.let { mdat ->
                    f.seek(mdat)
                    f.writeInt((l.keptEnd - mdat).toInt()) // its whole samples, no more
                }
                // On the disk before the index follows it: else a power cut could keep the index
                // after an mdat that still claims the bytes the index now holds.
                f.fd.sync()
                f.seek(l.keptEnd)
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

    /** What a file holds, as far as it reached the disk whole. */
    private class Layout(
        val state: FileState,
        val initialOffset: Long = 0,
        val initialMoov: ByteArray = ByteArray(0),
        /** Each track's index, by its id, read out of the fragments (when asked for). */
        val indexes: Map<Int, SampleIndex> = emptyMap(),
        /** Where what the take got whole ends: what follows is cut away. */
        val keptEnd: Long = 0,
        /** The `mdat` of a fragment cut off within its samples, to be shortened to [keptEnd]. */
        val partialMdat: Long? = null,
        /** The `moof` boxes still typed so, to be turned `free`. */
        val moofs: List<Long> = emptyList(),
        /** The index at the end, if it was written whole. */
        val finalMoov: Long? = null,
    )

    /**
     * Reads [f]'s boxes as far as they are whole, and each fragment's index, into the tracks'
     * indexes if [index]. A file the take never got its header into is [FileState.EMPTY]; one
     * laid out otherwise than this app writes, or that a take cut off couldn't have left (more
     * past its last whole sample than [cutAllowance] for the samples it holds, [maxCutBytes] being
     * the part that doesn't grow with them: [MAX_CUT_BYTES], less in the tests),
     * [FileState.UNKNOWN].
     */
    private fun layout(f: RandomAccessFile, index: Boolean, maxCutBytes: Long): Layout {
        val length = f.length()
        class Top(val offset: Long, val type: String, val size: Long)
        val tops = ArrayList<Top>()
        // Where the boxes stop being whole: one runs past the end of the file, or what follows
        // isn't boxes at all (zeros, where a power cut lost what was written last). There the take
        // was cut off.
        var cut: Top? = null
        var at = 0L
        val head = ByteArray(8)
        while (at + 8 <= length) {
            f.seek(at)
            f.readFully(head)
            val size = BoxAt.u32(head, 0)
            val type = String(head, 4, 4, Charsets.US_ASCII)
            if (size < 8 || at + size > length) {
                cut = Top(at, type, size)
                break
            }
            tops.add(Top(at, type, size))
            at += size
        }
        fun read(t: Top): ByteArray {
            if (t.size > MAX_HEADER_BYTES) throw IllegalArgumentException("a ${t.type} of ${t.size} bytes")
            val bytes = ByteArray(t.size.toInt())
            f.seek(t.offset)
            f.readFully(bytes)
            return bytes
        }
        /** The types of [t]'s children, header by header, not reading them: null if they don't fill it. */
        fun childTypes(t: Top): List<String>? {
            val types = ArrayList<String>()
            var c = t.offset + 8
            val end = t.offset + t.size
            while (c + 8 <= end) {
                f.seek(c)
                f.readFully(head)
                val s = BoxAt.u32(head, 0)
                if (s < 8 || c + s > end) return null
                types.add(String(head, 4, 4, Charsets.US_ASCII))
                c += s
            }
            return types.takeIf { c == end }
        }
        // The header: ftyp, then the fragmented moov (turned free once the index was written).
        // A file cut off before them both reached the disk holds nothing of the take, if it is no
        // bigger than a header.
        val first = tops.firstOrNull() ?: cut
        if (first != null && first.type != "ftyp") return Layout(FileState.UNKNOWN)
        if (tops.size < 2) {
            val second = if (tops.size == 1) cut else null
            val header = second == null || second.type == "moov"
            return Layout(if (header && length <= MAX_EMPTY_BYTES) FileState.EMPTY else FileState.UNKNOWN)
        }
        val initialTop = tops[1]
        if (initialTop.type != "moov" && initialTop.type != "free") return Layout(FileState.UNKNOWN)
        val initialMoov = read(initialTop).also { System.arraycopy("moov".toByteArray(Charsets.US_ASCII), 0, it, 4, 4) }
        val initial = BoxAt.whole(initialMoov)
        if (initial.children().none { it.type == "mvex" }) return Layout(FileState.UNKNOWN)
        val tracks: Map<Int, Boolean> = initial.children().filter { it.type == "trak" }.associate { trak ->
            trak.child("tkhd").u32(TKHD_TRACK_ID).toInt() to (trak.child("mdia").child("hdlr").fourcc(HDLR_TYPE) == "vide")
        }
        val indexes = tracks.keys.associateWith { SampleIndex() }

        // The index written whole, last: the fragments' own indexes matter no more (the last may
        // list samples a finishing cut away), only which of them are still typed moof.
        val lastTop = tops.last()
        if (tops.size > 2 && lastTop.type == "moov") {
            val types = childTypes(lastTop) ?: return Layout(FileState.UNKNOWN)
            if ("mvex" in types || "trak" !in types) return Layout(FileState.UNKNOWN)
            val typedMoof = ArrayList<Long>()
            for (k in 2 until tops.size - 1 step 2) {
                val t = tops[k]
                if ((t.type != "moof" && t.type != "free") || tops[k + 1].type != "mdat") return Layout(FileState.UNKNOWN)
                if (t.type == "moof") typedMoof.add(t.offset)
            }
            val state = if (initialTop.type == "free" && typedMoof.isEmpty()) FileState.FINISHED else FileState.CUT_OFF
            return Layout(state, initialTop.offset, initialMoov, moofs = typedMoof, finalMoov = lastTop.offset)
        }

        // No index yet: every fragment's moof still typed so, each followed by its mdat.
        val moofs = ArrayList<Long>()
        var samples = 0L
        var keptEnd = initialTop.offset + initialTop.size
        var partialMdat: Long? = null
        var i = 2
        while (i < tops.size) {
            val t = tops[i]
            val last = i == tops.size - 1
            if (t.type != "moof") return Layout(FileState.UNKNOWN)
            val mdat = tops.getOrNull(i + 1)
            val (dataStart, dataEnd, mdatOffset) = when {
                mdat != null && mdat.type == "mdat" -> Triple(mdat.offset + 8, mdat.offset + mdat.size, mdat.offset)
                // Cut off within this fragment's samples: those whole are kept.
                last && cut?.type == "mdat" && cut.offset == t.offset + t.size -> Triple(cut.offset + 8, length, cut.offset)
                // Cut off before its samples began: nothing of it to keep.
                last -> break
                else -> return Layout(FileState.UNKNOWN)
            }
            // The last fragment may hold fewer samples than its moof says: cut off within them,
            // or its mdat shortened by a finishing that was cut off in its turn (whatever of the
            // index followed it).
            val lenient = mdat == null || i + 1 == tops.size - 1
            val fragment = fragmentOf(BoxAt.whole(read(t)), t.offset, dataStart, dataEnd, lenient, tracks, if (index) indexes else null)
                ?: return Layout(FileState.UNKNOWN)
            samples += fragment.samples
            moofs.add(t.offset)
            if (mdat == null || fragment.end < dataEnd) {
                if (fragment.samples == 0L) break // none whole: cut at the moof, as if never begun
                keptEnd = fragment.end
                partialMdat = mdatOffset
                break
            }
            keptEnd = dataEnd
            i += 2
        }
        // More to cut away than a take cut off can leave (its last fragment, an index half
        // written): a damaged size, not a cut. Left alone, rather than cut, or deleted as empty.
        if (length - keptEnd > cutAllowance(samples, maxCutBytes)) return Layout(FileState.UNKNOWN)
        val state = if (samples == 0L) FileState.EMPTY else FileState.CUT_OFF
        // A moof whose samples are all cut away is cut away with them: not to be turned free.
        val keptMoofs = moofs.filter { it < keptEnd }
        return Layout(state, initialTop.offset, initialMoov, indexes, keptEnd, partialMdat, keptMoofs)
    }

    /** What [fragmentOf] found in a fragment: how many samples whole, and where the last of them ends. */
    private class Fragment(val samples: Long, val end: Long)

    /**
     * The fragment whose `moof` is [moof] (at [offset] in the file), its samples in the `mdat`
     * payload from [dataStart] to [dataEnd], its samples added to [indexes] if given; null if it
     * isn't one of this app's tracks' ([tracks]: each id, and whether it is the picture), or its
     * samples aren't where its moof says. If [lenient] (the last fragment, cut off), samples past
     * [dataEnd] are dropped instead, with every later one. On null, what was added is to be
     * thrown away.
     */
    private fun fragmentOf(
        moof: BoxAt,
        offset: Long,
        dataStart: Long,
        dataEnd: Long,
        lenient: Boolean,
        tracks: Map<Int, Boolean>,
        indexes: Map<Int, SampleIndex>?,
    ): Fragment? {
        val children = moof.children()
        if (children.firstOrNull()?.type != "mfhd") return null
        var samples = 0L
        var end = dataStart
        var dropping = false
        for (traf in children.filter { it.type == "traf" }) {
            val tfhd = traf.childOrNull("tfhd") ?: return null
            if (tfhd.size < 16 || tfhd.u32(8) and TFHD_DEFAULT_BASE_IS_MOOF.toLong() == 0L) return null
            val trackId = tfhd.u32(12).toInt()
            val video = tracks[trackId] ?: return null
            val tfdt = traf.childOrNull("tfdt") ?: return null
            if (tfdt.size < 20 || tfdt.version != 1) return null
            val baseTicks = tfdt.u64(12)
            for (trun in traf.children().filter { it.type == "trun" }) {
                if (trun.size < 20 || trun.u32(8) and 0xFFFFFFL != TRUN_FLAGS.toLong()) return null
                val count = trun.u32(12)
                if (trun.size < 20 + 12L * count) return null
                val dataOffset = offset + trun.s32(16)
                if (dataOffset < dataStart) return null
                var kept = 0
                var at = dataOffset
                while (kept < count && !dropping) {
                    val size = trun.u32(24 + 12 * kept)
                    if (at + size > dataEnd) {
                        if (!lenient) return null
                        dropping = true
                        break
                    }
                    at += size
                    kept++
                }
                if (kept > 0 && indexes != null) {
                    val index = indexes.getValue(trackId)
                    if (index.firstTicks < 0) index.firstTicks = baseTicks
                    index.chunkOffsets.add(dataOffset)
                    index.chunkCounts.add(kept)
                    for (k in 0 until kept) {
                        index.sizes.add(trun.u32(24 + 12 * k).toInt())
                        index.durations.add(trun.u32(20 + 12 * k).toInt())
                        if (!video || trun.u32(28 + 12 * k) and SAMPLE_IS_NON_SYNC == 0L) index.syncSamples.add(index.sizes.size)
                    }
                }
                samples += kept
                if (kept > 0) end = maxOf(end, at)
            }
        }
        return Fragment(samples, end)
    }

    /** Turns the box at [offset] into a `free` box, which readers skip. */
    private fun markFree(f: RandomAccessFile, offset: Long) {
        f.seek(offset + 4)
        f.write(FREE)
    }

    private val FREE = "free".toByteArray(Charsets.US_ASCII)

    /** A box's header and fragmented indexes are small; a larger one isn't this app's. */
    private const val MAX_HEADER_BYTES = 64L shl 20

    /** A file cut off before its header was whole is no bigger than a header. */
    private const val MAX_EMPTY_BYTES = 64L shl 10

    /**
     * What a take cut off with [samples] whole samples can leave past them: its last fragment's
     * samples (32 MB at most, as [Mp4Writer] writes them), an index half written (at most
     * [MuxCore.INDEX_BYTES_PER_SAMPLE] a sample), or the growth of a try of the card
     * ([Mp4Writer.maxProbeGrowth], which stays under this). More is a damaged size, not a cut.
     * [fixedBytes]: the part that doesn't grow with the take.
     */
    internal fun cutAllowance(samples: Long, fixedBytes: Long = MAX_CUT_BYTES): Long =
        fixedBytes + samples * MuxCore.INDEX_BYTES_PER_SAMPLE

    /** The part of [cutAllowance] that doesn't grow with the take. */
    internal const val MAX_CUT_BYTES = 256L shl 20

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
