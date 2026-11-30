package com.lithic.videorecorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class Mp4WriterTest {

    @get:Rule val tmp = TemporaryFolder()

    // --- Annex B ----------------------------------------------------------------------------

    @Test
    fun nalUnitsAreSplitAtBothKindsOfStartCode() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4, 5, 6)
        val nals = AnnexB.nals(data)
        assertEquals(3, nals.size)
        assertArrayEquals(byteArrayOf(0x67, 1, 2), nals[0])
        assertArrayEquals(byteArrayOf(0x68, 3), nals[1])
        assertArrayEquals(byteArrayOf(0x65, 4, 5, 6), nals[2])
        assertEquals(listOf(7, 8, 5), nals.map { AnnexB.type(it) })
    }

    @Test
    fun anMp4SampleHasLengthsAndNoParameterSets() {
        val data = byteArrayOf(0, 0, 0, 1, 0x09, 0x10, 0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2, 0, 0, 0, 1, 0x65, 7, 8)
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 0x65, 7, 8), AnnexB.toMp4Sample(ByteBuffer.wrap(data)))
    }

    @Test
    fun anMp4SampleIsTakenFromTheBuffersPositionToItsLimit() {
        // As an encoder's output buffer may hold it: other NAL units before and after the sample.
        val sample = byteArrayOf(0, 0, 1, 0x41, 9, 9, (0xFF).toByte(), 0, 0, 0, 1, 0x01, 5)
        val before = byteArrayOf(0, 0, 1, 0x65, 7)
        val buffer = ByteBuffer.wrap(before + sample + byteArrayOf(0, 0, 1, 0x65))
        buffer.position(before.size)
        buffer.limit(before.size + sample.size)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 4, 0x41, 9, 9, (0xFF).toByte(), 0, 0, 0, 2, 0x01, 5),
            AnnexB.toMp4Sample(buffer),
        )
        // The buffer is left as it was.
        assertEquals(before.size, buffer.position())
        assertEquals(before.size + sample.size, buffer.limit())
    }

    // --- structure ----------------------------------------------------------------------------

    /** A top-level box: where it is, its type, its size. */
    private data class Box(val offset: Long, val type: String, val size: Long)

    private fun topBoxes(file: File): List<Box> {
        val boxes = ArrayList<Box>()
        RandomAccessFile(file, "r").use { f ->
            var at = 0L
            while (at + 8 <= f.length()) {
                f.seek(at)
                val size = f.readInt().toLong() and 0xFFFFFFFFL
                val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
                boxes.add(Box(at, type, size))
                if (size < 8) break
                at += size
            }
        }
        return boxes
    }

    /** The boxes inside [box] at [path] (types, outer first), from [bytes] of the whole file. */
    private fun find(bytes: ByteArray, from: Int, to: Int, vararg path: String): Pair<Int, Int>? {
        var at = from
        while (at + 8 <= to) {
            val size = ByteBuffer.wrap(bytes, at, 4).int
            val type = String(bytes, at + 4, 4, Charsets.US_ASCII)
            if (type == path[0]) {
                return if (path.size == 1) at to at + size
                else {
                    // Sample entries and the like hold children after fields of their own; these don't.
                    val skip = when (type) { "stsd" -> 8; "dref" -> 8; else -> 0 }
                    find(bytes, at + 8 + skip, at + size, *path.copyOfRange(1, path.size))
                }
            }
            at += size
        }
        return null
    }

    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0x11, 0x22)
    private val pps = byteArrayOf(0x68, 0x33, 0x44)
    private val video = Mp4Track.Video(320, 240, listOf(sps), listOf(pps), frameUs = 33_333)
    private val audio = Mp4Track.Audio(48_000, 2, byteArrayOf(0x11, 0x90.toByte()), 128_000)

    /** A frame's Annex B bytes: a slice NAL (5 for a keyframe, 1 otherwise) of [size] bytes saying [n]. */
    private fun frame(n: Int, key: Boolean, size: Int = 100): ByteArray =
        byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41) + ByteArray(size) { (n + it).toByte() }

    /**
     * Writes [seconds] of 30 fps picture (a keyframe a second) and 48 kHz sound with the writer
     * [made] makes for [file]; [finish] or not. [midway] is done with it halfway through the picture.
     */
    private fun write(
        file: File,
        seconds: Int,
        finish: Boolean,
        rotation: Int = 0,
        made: (File) -> Mp4Writer = { Mp4Writer(it, rotation) },
        midway: (Mp4Writer) -> Unit = {},
    ): Mp4Writer {
        val w = made(file)
        val v = w.addTrack(video)
        val a = w.addTrack(audio)
        w.start()
        var vi = 0
        var ai = 0
        val frames = seconds * 30
        val sounds = seconds * 48_000 / 1024
        while (vi < frames || ai < sounds) {
            val vPts = vi * 1_000_000L / 30
            val aPts = ai * 1024L * 1_000_000L / 48_000
            if (vi < frames && (ai >= sounds || vPts <= aPts)) {
                if (vi == frames / 2) midway(w)
                w.write(v, ByteBuffer.wrap(frame(vi, key = vi % 30 == 0)), vPts, vi % 30 == 0)
                vi++
            } else {
                w.write(a, ByteBuffer.wrap(ByteArray(300) { ai.toByte() }), aPts, false)
                ai++
            }
        }
        if (finish) {
            w.stop()
            w.release()
        }
        return w
    }

    @Test
    fun aFinishedFileIsAnOrdinaryMp4WithTheFragmentsTurnedFree() {
        val file = tmp.newFile("done.mp4")
        write(file, seconds = 3, finish = true)
        val types = topBoxes(file).map { it.type }
        assertEquals("ftyp", types.first())
        assertEquals("free", types[1]) // the fragmented header, out of the way
        assertEquals("moov", types.last())
        assertEquals(1, types.count { it == "moov" })
        assertEquals(0, types.count { it == "moof" })
        assertTrue("fragments, each now free + mdat", types.count { it == "mdat" } >= 3)
    }

    @Test
    fun theIndexPointsAtEachSamplesBytes() {
        val file = tmp.newFile("index.mp4")
        write(file, seconds = 2, finish = true)
        val bytes = file.readBytes()
        val moov = topBoxes(file).last()
        val (trakStart, trakEnd) = find(bytes, moov.offset.toInt() + 8, (moov.offset + moov.size).toInt(), "trak")!!
        fun table(type: String) = find(bytes, trakStart + 8, trakEnd, "mdia", "minf", "stbl", type)!!
        val (stsz, _) = table("stsz")
        val count = ByteBuffer.wrap(bytes, stsz + 16, 4).int
        assertEquals(60, count)
        val sizes = IntArray(count) { ByteBuffer.wrap(bytes, stsz + 20 + 4 * it, 4).int }
        val (stsc, _) = table("stsc")
        val (co64, _) = table("co64")
        val chunks = ByteBuffer.wrap(bytes, co64 + 12, 4).int
        val offsets = LongArray(chunks) { ByteBuffer.wrap(bytes, co64 + 16 + 8 * it, 8).long }
        // Each chunk's samples, in order, from stsc: the first sample of the take is frame 0's slice.
        val firstPerChunk = ByteBuffer.wrap(bytes, stsc + 20, 4).int
        assertTrue(firstPerChunk in 1..60)
        val first = bytes.copyOfRange(offsets[0].toInt(), offsets[0].toInt() + sizes[0])
        assertArrayEquals(AnnexB.toMp4Sample(ByteBuffer.wrap(frame(0, key = true))), first)
        // Every keyframe is a sync sample: frames 1, 31.
        val (stss, _) = table("stss")
        assertEquals(2, ByteBuffer.wrap(bytes, stss + 12, 4).int)
        assertEquals(1, ByteBuffer.wrap(bytes, stss + 16, 4).int)
        assertEquals(31, ByteBuffer.wrap(bytes, stss + 20, 4).int)
    }

    @Test
    fun aFileCutOffMidTakeIsAFragmentedMp4() {
        val file = tmp.newFile("cut.mp4")
        val w = write(file, seconds = 3, finish = false) // the app dies here
        w.release()
        val types = topBoxes(file).map { it.type }
        assertEquals(listOf("ftyp", "moov"), types.take(2))
        assertTrue("fragments", types.count { it == "moof" } >= 2)
        assertEquals(types.count { it == "moof" }, types.count { it == "mdat" })
        val bytes = file.readBytes()
        val moov = topBoxes(file)[1]
        assertTrue("the header announces fragments", find(bytes, moov.offset.toInt() + 8, (moov.offset + moov.size).toInt(), "mvex") != null)
    }

    /** Writes [frames] of picture alone, [frameUs] apart, keyframes where [key] says; not finished. */
    private fun writePicture(file: File, frames: Int, frameUs: Long, key: (Int) -> Boolean): Mp4Writer {
        val w = Mp4Writer(file, 0)
        val v = w.addTrack(video)
        w.start()
        for (i in 0 until frames) w.write(v, ByteBuffer.wrap(frame(i, key(i))), i * frameUs, key(i))
        return w
    }

    @Test
    fun keyframesAHairUnderASecondApartStillMakeAFragmentASecond() {
        // 30 frames of 33 333 us: a keyframe each 999 990 us, as a camera's clock may put them.
        val file = tmp.newFile("hair.mp4")
        writePicture(file, frames = 180, frameUs = 33_333, key = { it % 30 == 0 }).release()
        // Six seconds: fragments ended at the keyframes 1 to 5 s in (the sixth is still gathering).
        assertEquals(5, topBoxes(file).count { it.type == "moof" })
    }

    @Test
    fun anEncoderThatStopsMakingKeyframesStillHasItsTakeWritten() {
        val file = tmp.newFile("keyless.mp4")
        // One keyframe, then twelve seconds without another.
        writePicture(file, frames = 360, frameUs = 33_333, key = { it == 0 }).release()
        assertEquals(2, topBoxes(file).count { it.type == "moof" }) // at 5 s and 10 s
        // Finished, the index holds every frame, and the one keyframe.
        val done = tmp.newFile("keyless-done.mp4")
        writePicture(done, frames = 360, frameUs = 33_333, key = { it == 0 }).apply { stop(); release() }
        val bytes = done.readBytes()
        val moov = topBoxes(done).last()
        val (trakStart, trakEnd) = find(bytes, moov.offset.toInt() + 8, (moov.offset + moov.size).toInt(), "trak")!!
        val (stsz, _) = find(bytes, trakStart + 8, trakEnd, "mdia", "minf", "stbl", "stsz")!!
        assertEquals(360, ByteBuffer.wrap(bytes, stsz + 16, 4).int)
        val (stss, _) = find(bytes, trakStart + 8, trakEnd, "mdia", "minf", "stbl", "stss")!!
        assertEquals(1, ByteBuffer.wrap(bytes, stss + 12, 4).int)
    }

    // --- the card's try (startFat32Probe) ---------------------------------------------------------

    private val tryTime = Mp4Writer.mp4Time(1_700_000_000_000L)

    /** A writer whose card's try is made against a limit of [limit], with [free] bytes free. */
    private fun trying(limit: Long, free: Long): (File) -> Mp4Writer =
        { Mp4Writer(it, 0, creationTime = tryTime, fat32Limit = limit, usableSpace = { free }) }

    /** What the card's try found, or why it couldn't tell. */
    private class Found(val answer: Boolean?, val why: String?)

    /** The take [write] makes in [file] with [made]'s writer, the card tried halfway; what the try found. */
    private fun tried(file: File, made: (File) -> Mp4Writer): Found {
        var answer: Boolean? = null
        var why: String? = null
        write(file, seconds = 3, finish = true, made = made, midway = { it.startFat32Probe({ answer = it }, { why = it }) })
        return Found(answer, why)
    }

    @Test
    fun theCardsTryLeavesTheTakeAsItWouldHaveBeen() {
        val plain = tmp.newFile("plain.mp4")
        write(plain, seconds = 3, finish = true, made = { Mp4Writer(it, 0, creationTime = tryTime) })
        val file = tmp.newFile("tried.mp4")
        // The temporary folder's disk holds files past the limit.
        assertEquals(true, tried(file, trying(limit = 4L shl 20, free = Long.MAX_VALUE)).answer)
        // Every sample where it would have been, and no byte more.
        assertArrayEquals(plain.readBytes(), file.readBytes())
    }

    @Test
    fun withTooLittleRoomTheCardIsNotTried() {
        // No answer: the take splits, and nothing is learnt of the card; the log says why.
        val found = tried(tmp.newFile("full.mp4"), trying(limit = 4L shl 20, free = 0))
        assertNull(found.answer)
        assertTrue("${found.why}", found.why!!.startsWith("too little free space"))
    }

    @Test
    fun aTryThatWouldGrowTheFileTooFarIsNotMade() {
        // Halfway through 3 s, the file holds a few hundred samples.
        val limit = Mp4Writer.maxProbeGrowth(samples = 1_000) + (1L shl 20)
        val found = tried(tmp.newFile("far.mp4"), trying(limit, free = Long.MAX_VALUE))
        assertNull(found.answer)
        assertTrue("${found.why}", found.why!!.startsWith("it would grow the file"))
    }

    @Test
    fun theTryStaysUnderItsCapWhenItIsAsked() {
        // It grows the file by what MuxCore leaves when it asks (PROBE_MARGIN_BYTES of what it
        // counts), the fragment held in memory, and the index's share MuxCore counts for each
        // sample, which the file doesn't hold yet. The cap allows that share for every sample, so
        // the rest must fit what it allows for none: or every try would be refused, unseen.
        assertTrue(MuxCore.PROBE_MARGIN_BYTES + Mp4Writer.MAX_FRAGMENT_BYTES <= Mp4Writer.maxProbeGrowth(samples = 0))
        assertEquals(1_000_000L * MuxCore.INDEX_BYTES_PER_SAMPLE, Mp4Writer.maxProbeGrowth(1_000_000) - Mp4Writer.maxProbeGrowth(0))
    }

    @Test
    fun aTakeCutOffDuringTheCardsTryIsStillCutOff() {
        // The app dies with the file grown as far as a try may grow it: zeros past the take.
        val file = tmp.newFile("cut-mid-try.mp4")
        val w = write(file, seconds = 3, finish = false)
        val samples = w.samplesWritten
        w.release()
        RandomAccessFile(file, "rw").use { it.setLength(it.length() + Mp4Writer.maxProbeGrowth(samples)) }
        assertEquals(FileState.CUT_OFF, Mp4Finish.inspect(file))
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    // --- finishing a take cut off -----------------------------------------------------------------

    /**
     * [file], finished, put back as a take cut off would have left it; its finished bytes are
     * returned. With [indexWritten], cut off after the index was appended, while the rest was
     * being turned free, as stop() and finish() do it: the header first ([headerFreed]), then the
     * fragments' indexes in order ([moofsFreed] of them). Without, cut off before the index: all
     * of them still typed moov and moof.
     */
    private fun unfinish(file: File, indexWritten: Boolean = false, headerFreed: Boolean = false, moofsFreed: Int = 0): ByteArray {
        val finished = file.readBytes()
        val boxes = topBoxes(file)
        RandomAccessFile(file, "rw").use { f ->
            fun type(b: Box, t: String) {
                f.seek(b.offset + 4)
                f.write(t.toByteArray(Charsets.US_ASCII))
            }
            if (!headerFreed) type(boxes[1], "moov")
            var k = 0
            for (i in 2 until boxes.size) {
                if (boxes[i].type == "free" && boxes.getOrNull(i + 1)?.type == "mdat" && k++ >= moofsFreed) type(boxes[i], "moof")
            }
            if (!indexWritten) f.setLength(boxes.last().offset)
        }
        return finished
    }

    /** How many samples the picture's track of [file], finished, has in its index. */
    private fun pictureSamples(file: File): Int {
        val bytes = file.readBytes()
        val moov = topBoxes(file).last()
        assertEquals("moov", moov.type)
        val (trakStart, trakEnd) = find(bytes, moov.offset.toInt() + 8, (moov.offset + moov.size).toInt(), "trak")!!
        val (stsz, _) = find(bytes, trakStart + 8, trakEnd, "mdia", "minf", "stbl", "stsz")!!
        return ByteBuffer.wrap(bytes, stsz + 16, 4).int
    }

    @Test
    fun aTakeFinishedAfterBeingCutOffIsTheSameFileAsOneStopped() {
        val file = tmp.newFile("cut-then-finished.mp4")
        write(file, seconds = 3, finish = true)
        val stopped = unfinish(file)
        assertEquals(FileState.CUT_OFF, Mp4Finish.inspect(file))
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        // The index read back out of the fragments is the one the writer kept, byte for byte.
        assertArrayEquals(stopped, file.readBytes())
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    @Test
    fun aTakeCutOffWhileItsRestWasTurnedFreeIsFinishedTheSame() {
        // Cut off with the header and the first fragment's index freed, the rest not yet.
        val file = tmp.newFile("cut-while-freeing.mp4")
        write(file, seconds = 3, finish = true)
        val stopped = unfinish(file, indexWritten = true, headerFreed = true, moofsFreed = 1)
        assertEquals(FileState.CUT_OFF, Mp4Finish.inspect(file))
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        assertArrayEquals(stopped, file.readBytes())
        // And cut off right after the index was appended, nothing freed yet.
        val other = tmp.newFile("cut-after-index.mp4")
        write(other, seconds = 3, finish = true)
        val alsoStopped = unfinish(other, indexWritten = true)
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(other))
        assertArrayEquals(alsoStopped, other.readBytes())
    }

    /** One picture sample's size in MP4 form: [frame] makes them all alike. */
    private val sampleBytes = 4 + 1 + 100

    @Test
    fun aFragmentCutOffInItsSamplesKeepsThoseThatReachedTheDiskWhole() {
        // Three fragments of 30 frames; cut off twelve and a half samples into the last.
        val file = tmp.newFile("cut-mid-samples.mp4")
        writePicture(file, frames = 90, frameUs = 33_333, key = { it % 30 == 0 }).apply { stop(); release() }
        unfinish(file)
        val lastMdat = topBoxes(file).last { it.type == "mdat" }
        RandomAccessFile(file, "rw").use { it.setLength(lastMdat.offset + 8 + 12L * sampleBytes + sampleBytes / 2) }
        assertEquals(FileState.CUT_OFF, Mp4Finish.inspect(file))
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        val after = topBoxes(file)
        // The last mdat shortened to its twelve whole samples, the index right after them.
        val mdat = after.last { it.type == "mdat" }
        assertEquals(lastMdat.offset, mdat.offset)
        assertEquals(8L + 12 * sampleBytes, mdat.size)
        assertEquals(mdat.offset + mdat.size, after.last().offset)
        assertEquals(60 + 12, pictureSamples(file))
        assertEquals(0, after.count { it.type == "moof" })
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    @Test
    fun aFinishingCutOffAfterShorteningTheLastMdatFinishesTheSame() {
        // Cut off again, after the last mdat was cut to its whole samples but before the index.
        val file = tmp.newFile("cut-twice.mp4")
        writePicture(file, frames = 90, frameUs = 33_333, key = { it % 30 == 0 }).apply { stop(); release() }
        unfinish(file)
        val lastMdat = topBoxes(file).last { it.type == "mdat" }
        val end = lastMdat.offset + 8 + 12L * sampleBytes
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(end)
            f.seek(lastMdat.offset)
            f.writeInt((end - lastMdat.offset).toInt())
        }
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        assertEquals(60 + 12, pictureSamples(file))
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    @Test
    fun aFinishingCutOffWhileAppendingTheIndexFinishesTheSame() {
        // Cut off again: the last mdat cut to its whole samples, and half the index after it.
        val file = tmp.newFile("cut-in-index.mp4")
        writePicture(file, frames = 90, frameUs = 33_333, key = { it % 30 == 0 }).apply { stop(); release() }
        unfinish(file)
        val lastMdat = topBoxes(file).last { it.type == "mdat" }
        val end = lastMdat.offset + 8 + 12L * sampleBytes
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(end)
            f.seek(lastMdat.offset)
            f.writeInt((end - lastMdat.offset).toInt())
            f.seek(end)
            f.writeInt(5_000) // an index of 5 000 bytes, its first 100 written
            f.write("moov".toByteArray(Charsets.US_ASCII))
            f.write(ByteArray(92))
        }
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        assertEquals(60 + 12, pictureSamples(file))
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    @Test
    fun zerosWhereAPowerCutLostTheLastWritesAreCutAway() {
        val file = tmp.newFile("zero-tail.mp4")
        writePicture(file, frames = 90, frameUs = 33_333, key = { it % 30 == 0 }).apply { stop(); release() }
        unfinish(file)
        val length = file.length()
        file.appendBytes(ByteArray(4_096)) // the file's length kept, what was in it lost
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        assertEquals(90, pictureSamples(file))
        assertTrue(file.length() < length + 4_096)
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
    }

    @Test
    fun aDamagedSizeIsNotTakenForACut() {
        // The first moof's size says more than the whole file: read as a cut there, the take
        // would be empty, and removed. More to cut than a cut can leave: left alone.
        val file = tmp.newFile("damaged-size.mp4")
        write(file, seconds = 3, finish = true)
        unfinish(file)
        val firstMoof = topBoxes(file).first { it.type == "moof" }
        RandomAccessFile(file, "rw").use { f ->
            f.seek(firstMoof.offset)
            f.writeInt(Int.MAX_VALUE)
        }
        val before = file.readBytes()
        val cutLimit = 1_000L // the file is a few kB: past this, no cut could have left it
        assertEquals(FileState.UNKNOWN, Mp4Finish.inspect(file, maxCutBytes = cutLimit))
        assertEquals(FileState.UNKNOWN, Mp4Finish.finish(file, maxCutBytes = cutLimit))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aBoxTooShortForItsFieldsIsUnknownNotACrash() {
        // A moof whose tfhd ends before its track's id, at the very end of the moof.
        val file = tmp.newFile("short-box.mp4")
        val w = Mp4Writer(file, 0)
        w.addTrack(video)
        w.start()
        w.release()
        val moof = Boxes().apply {
            box("moof") {
                box("mfhd") { u32(0); u32(1) }
                box("traf") { box("tfhd") { u32(Mp4Finish.TFHD_DEFAULT_BASE_IS_MOOF) } }
            }
            box("mdat") { zeros(16) }
        }
        file.appendBytes(moof.array.copyOf(moof.size))
        assertEquals(FileState.UNKNOWN, Mp4Finish.inspect(file))
        assertEquals(FileState.UNKNOWN, Mp4Finish.finish(file))
    }

    @Test
    fun aWholeFragmentNotLaidOutAsThisAppWritesLeavesTheFileAlone() {
        val file = tmp.newFile("strange-fragment.mp4")
        write(file, seconds = 3, finish = true)
        unfinish(file)
        val firstMoof = topBoxes(file).first { it.type == "moof" }
        // Its first traf's tfhd no longer counts from the moof (moof, mfhd, traf headers, tfhd's).
        RandomAccessFile(file, "rw").use { f ->
            f.seek(firstMoof.offset + 8 + 16 + 8 + 8)
            f.writeInt(0)
        }
        val before = file.readBytes()
        assertEquals(FileState.UNKNOWN, Mp4Finish.inspect(file))
        assertEquals(FileState.UNKNOWN, Mp4Finish.finish(file))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aTakeCutOffBeforeItsHeaderWasWholeIsEmpty() {
        // Made at Record, nothing in it yet.
        assertEquals(FileState.EMPTY, Mp4Finish.inspect(tmp.newFile("zero.mp4")))
        // Its header half written: the moov cut short.
        val half = tmp.newFile("half-header.mp4")
        val w = Mp4Writer(half, 0)
        w.addTrack(video)
        w.start()
        w.release()
        val bytes = half.readBytes()
        half.writeBytes(bytes.copyOf(bytes.size - 20))
        assertEquals(FileState.EMPTY, Mp4Finish.inspect(half))
        // Only the ftyp, whole.
        val ftyp = tmp.newFile("ftyp-only.mp4")
        ftyp.writeBytes(bytes.copyOf(topBoxes(half).first().size.toInt()))
        assertEquals(FileState.EMPTY, Mp4Finish.inspect(ftyp))
    }

    @Test
    fun aFinishedTakeIsLeftAlone() {
        val file = tmp.newFile("done-already.mp4")
        write(file, seconds = 2, finish = true)
        val before = file.readBytes()
        assertEquals(FileState.FINISHED, Mp4Finish.inspect(file))
        assertEquals(FileState.FINISHED, Mp4Finish.finish(file))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aTakeCutOffBeforeItsFirstFragmentIsEmpty() {
        val file = tmp.newFile("nothing.mp4")
        val w = Mp4Writer(file, 0)
        w.addTrack(video)
        w.start()
        w.write(0, ByteBuffer.wrap(frame(0, key = true)), 0, true) // held, never written
        w.release()
        assertEquals(FileState.EMPTY, Mp4Finish.inspect(file))
    }

    @Test
    fun aFileNotThisAppsIsUnknownAndLeftAlone() {
        val junk = tmp.newFile("junk.mp4")
        junk.writeBytes(ByteArray(5_000) { (it * 7).toByte() })
        assertEquals(FileState.UNKNOWN, Mp4Finish.inspect(junk))
        assertEquals(FileState.UNKNOWN, Mp4Finish.finish(junk))
        assertArrayEquals(ByteArray(5_000) { (it * 7).toByte() }, junk.readBytes())
        // An ordinary MP4 another app made: not fragmented, so not this app's to finish.
        val plain = tmp.newFile("plain.mp4")
        plain.writeBytes(Boxes().apply {
            box("ftyp") { fourcc("isom"); u32(0) }
            box("moov") { box("mvhd") { u32(0); zeros(96) } }
        }.let { it.array.copyOf(it.size) })
        assertEquals(FileState.UNKNOWN, Mp4Finish.inspect(plain))
    }

    // --- with ffmpeg: real streams, read by ffprobe ---------------------------------------------

    private fun tool(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(*args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(60, TimeUnit.SECONDS)
        return p.exitValue() to out
    }

    private fun haveFfmpeg(): Boolean = try {
        tool("ffprobe", "-version").first == 0 && tool("ffmpeg", "-version").first == 0
    } catch (_: Exception) {
        false
    }

    /** Access units of a real H.264 stream (3 s, 30 fps, a keyframe a second), and its parameter sets. */
    private fun realVideo(): Pair<List<ByteArray>, Mp4Track.Video> {
        val h264 = File(tmp.root, "v.h264")
        val (code, out) = tool(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=30", "-t", "3",
            "-c:v", "libx264", "-bf", "0", "-pix_fmt", "yuv420p", "-x264-params", "aud=1:keyint=30:min-keyint=30:scenecut=0",
            "-f", "h264", h264.path,
        )
        assertEquals(out, 0, code)
        val nals = AnnexB.nals(h264.readBytes())
        val units = ArrayList<ByteArray>()
        var current = java.io.ByteArrayOutputStream()
        for (nal in nals) {
            if (AnnexB.type(nal) == 9 && current.size() > 0) {
                units.add(current.toByteArray())
                current = java.io.ByteArrayOutputStream()
            }
            current.write(byteArrayOf(0, 0, 0, 1))
            current.write(nal)
        }
        if (current.size() > 0) units.add(current.toByteArray())
        val track = Mp4Track.Video(320, 240, nals.filter { AnnexB.type(it) == 7 }.take(1), nals.filter { AnnexB.type(it) == 8 }.take(1), 33_333)
        return units to track
    }

    /** Raw AAC frames of a real stream (3 s of a 440 Hz tone, 48 kHz stereo), and its config. */
    private fun realAudio(): Pair<List<ByteArray>, Mp4Track.Audio> {
        val adts = File(tmp.root, "a.aac")
        val (code, out) = tool(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "3",
            "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", adts.path,
        )
        assertEquals(out, 0, code)
        val b = adts.readBytes()
        val frames = ArrayList<ByteArray>()
        var at = 0
        var config = ByteArray(0)
        while (at + 7 <= b.size) {
            val protectionAbsent = b[at + 1].toInt() and 1
            val length = ((b[at + 3].toInt() and 3) shl 11) or ((b[at + 4].toInt() and 0xFF) shl 3) or ((b[at + 5].toInt() and 0xFF) ushr 5)
            val header = if (protectionAbsent == 1) 7 else 9
            if (config.isEmpty()) {
                val objectType = ((b[at + 2].toInt() and 0xFF) ushr 6) + 1
                val rateIndex = ((b[at + 2].toInt() and 0xFF) ushr 2) and 0xF
                val channels = ((b[at + 2].toInt() and 1) shl 2) or ((b[at + 3].toInt() and 0xFF) ushr 6)
                val asc = (objectType shl 11) or (rateIndex shl 7) or (channels shl 3)
                config = byteArrayOf((asc ushr 8).toByte(), asc.toByte())
            }
            frames.add(b.copyOfRange(at + header, at + length))
            at += length
        }
        return frames to Mp4Track.Audio(48_000, 2, config, 128_000)
    }

    /**
     * Muxes the real streams into [file], in time order, the picture's colours said to be [color];
     * stops after [stopAfterUs] of picture without finishing, if given.
     */
    private fun muxReal(
        file: File,
        rotation: Int = 0,
        stopAfterUs: Long? = null,
        color: VideoColor? = null,
        creationTime: Long = Mp4Writer.mp4Time(System.currentTimeMillis()),
    ) {
        val (units, plain) = realVideo()
        val vTrack = Mp4Track.Video(plain.width, plain.height, plain.sps, plain.pps, plain.frameUs, color)
        val (sounds, aTrack) = realAudio()
        val w = Mp4Writer(file, rotation, creationTime = creationTime)
        val v = w.addTrack(vTrack)
        val a = w.addTrack(aTrack)
        w.start()
        var vi = 0
        var ai = 0
        while (vi < units.size || ai < sounds.size) {
            val vPts = vi * 1_000_000L / 30
            val aPts = ai * 1024L * 1_000_000L / 48_000
            if (stopAfterUs != null && minOf(vPts, aPts) >= stopAfterUs) break
            if (vi < units.size && (ai >= sounds.size || vPts <= aPts)) {
                val key = AnnexB.nals(units[vi]).any { AnnexB.type(it) == 5 }
                w.write(v, ByteBuffer.wrap(units[vi]), vPts, key)
                vi++
            } else {
                w.write(a, ByteBuffer.wrap(sounds[ai]), aPts, false)
                ai++
            }
        }
        if (stopAfterUs == null) w.stop()
        w.release()
    }

    /** ffprobe's `key=value` lines for [file]'s streams and format. */
    private fun probe(file: File, vararg entries: String): Map<String, List<String>> {
        val (code, out) = tool("ffprobe", "-v", "error", "-count_frames", "-show_entries", entries.joinToString(":"), "-of", "default=nw=1", file.path)
        assertEquals(out, 0, code)
        return out.lines().filter { '=' in it }.groupBy({ it.substringBefore('=') }, { it.substringAfter('=') })
    }

    @Test
    fun ffprobeReadsAFinishedFileWhole() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "real.mp4")
        muxReal(file)
        val p = probe(file, "stream=codec_name,nb_read_frames", "format=duration")
        assertEquals(listOf("h264", "aac"), p["codec_name"])
        assertEquals("90", p["nb_read_frames"]!![0])
        assertTrue("sound frames: ${p["nb_read_frames"]}", p["nb_read_frames"]!![1].toInt() >= 140)
        assertTrue("duration ${p["duration"]}", p["duration"]!!.single().toDouble() in 2.9..3.2)
        // And everything in it decodes, without so much as a warning.
        val (code, out) = tool("ffmpeg", "-v", "warning", "-i", file.path, "-f", "null", "-")
        assertEquals(0, code)
        assertEquals("", out.trim())
    }

    @Test
    fun ffprobeReadsAFileCutOffMidTake() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "cut-real.mp4")
        muxReal(file, stopAfterUs = 2_500_000L) // the app died 2.5 s in
        val p = probe(file, "stream=codec_name,nb_read_frames")
        assertEquals(listOf("h264", "aac"), p["codec_name"])
        // Two whole fragments of a second each are there; the half-gathered third is lost.
        val frames = p["nb_read_frames"]!![0].toInt()
        assertTrue("$frames frames", frames in 60..75)
        val (code, out) = tool("ffmpeg", "-v", "error", "-i", file.path, "-f", "null", "-")
        assertEquals(0, code)
        assertEquals("", out.trim())
    }

    @Test
    fun ffprobeSeesWhenTheTakeWasMade() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "dated.mp4")
        // 2021-02-03 04:05:06 UTC.
        muxReal(file, creationTime = Mp4Writer.mp4Time(1_612_325_106_000L))
        val p = probe(file, "format_tags=creation_time")
        assertEquals(listOf("2021-02-03T04:05:06.000000Z"), p["TAG:creation_time"])
    }

    @Test
    fun ffprobeSeesThePicturesColours() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "colours.mp4")
        // What a camera's encoder may say: BT.601 (NTSC), the SDR curve, the full range.
        muxReal(file, color = VideoColor.of(4, 3, 1))
        val p = probe(file, "stream=color_range,color_space,color_primaries,color_transfer")
        assertEquals(listOf("pc"), p["color_range"])
        assertEquals(listOf("smpte170m"), p["color_space"])
        assertEquals(listOf("smpte170m"), p["color_primaries"])
        assertEquals(listOf("bt709"), p["color_transfer"])
    }

    @Test
    fun colourIsInTheSampleEntryOnlyWhenTheEncoderSaidIt() {
        fun hasColr(color: VideoColor?): Boolean {
            val file = tmp.newFile()
            val w = Mp4Writer(file, 0)
            w.addTrack(Mp4Track.Video(320, 240, listOf(sps), listOf(pps), 33_333, color))
            w.start()
            w.release()
            val bytes = file.readBytes()
            val tag = "colrnclx".toByteArray(Charsets.US_ASCII)
            return (0..bytes.size - tag.size).any { i -> tag.indices.all { bytes[i + it] == tag[it] } }
        }
        assertTrue(hasColr(VideoColor(1, 1, 1, false)))
        assertTrue(!hasColr(null))
    }

    @Test
    fun ffprobeReadsATakeCutOffAndFinishedAsAnOrdinaryMp4() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "cut-finished-real.mp4")
        muxReal(file, stopAfterUs = 2_500_000L) // the app died 2.5 s in
        val cut = probe(file, "stream=nb_read_frames")["nb_read_frames"]!!
        assertEquals(FileState.CUT_OFF, Mp4Finish.finish(file))
        // The same frames, now from an ordinary MP4's index, with its length in it.
        val p = probe(file, "stream=codec_name,nb_read_frames", "format=duration")
        assertEquals(listOf("h264", "aac"), p["codec_name"])
        assertEquals(cut, p["nb_read_frames"])
        assertTrue("duration ${p["duration"]}", p["duration"]!!.single().toDouble() in 1.9..2.6)
        assertEquals(0, topBoxes(file).count { it.type == "moof" })
        val (code, out) = tool("ffmpeg", "-v", "warning", "-i", file.path, "-f", "null", "-")
        assertEquals(0, code)
        assertEquals("", out.trim())
    }

    @Test
    fun ffprobeSeesTheRotation() {
        assumeTrue("needs ffmpeg and ffprobe on PATH", haveFfmpeg())
        val file = File(tmp.root, "turned.mp4")
        muxReal(file, rotation = 90)
        val (code, out) = tool("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "stream_side_data=rotation", "-of", "default=nw=1", file.path)
        assertEquals(out, 0, code)
        assertTrue(out, out.contains("rotation=-90"))
    }
}
