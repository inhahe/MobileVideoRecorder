package com.lithic.videorecorder

/**
 * The sound on its way to the track, held back [holdFrames], so that silence for sound lost on
 * the way can go where it was lost: a gap is only known for sure ([SoundClock]) a second or so
 * after it, by which time the sound after it has come too. Pure; used on the capture thread.
 *
 * Frames are counted as delivered (`AudioRecord`'s count), which is what gaps are placed by.
 *
 * The first [startFrames] go on at once, and the hold builds up after them: the MP4 can't start
 * until the sound's first encoded sample exists, and holds the picture in memory until then.
 *
 * @param frameBytes the bytes of one frame (all channels).
 * @param holdFrames how much sound to hold back, in frames.
 * @param startFrames how much sound to pass on unheld at the start, in frames.
 * @param out takes [length] bytes of sound from [offset] in an array, in order.
 * @param silence takes that many frames of silence, in order with [out].
 */
internal class SoundDelay(
    private val frameBytes: Int,
    private val holdFrames: Long,
    private val startFrames: Long,
    private val out: (data: ByteArray, offset: Int, length: Int) -> Unit,
    private val silence: (frames: Long) -> Unit,
) {
    private sealed class Item {
        /** Delivered frames from [start], [frames] of them. */
        class Sound(val start: Long, val data: ByteArray, val frames: Long) : Item()

        class Silence(val frames: Long) : Item()

        /** Frames of the sound after it to leave out. */
        class Drop(val frames: Long) : Item()
    }

    private val items = ArrayDeque<Item>()
    /**
     * Gaps placed past the sound delivered so far (a reading counts frames captured but not yet
     * read), with where they go: placed once that sound comes.
     */
    private val ahead = ArrayList<Pair<Long, Item>>()
    /** The delivered frame after the last sound taken. */
    private var nextStart = 0L
    private var heldFrames = 0L
    /** Frames still to leave out of the sound released next. */
    private var dropping = 0L
    /** Frames passed on (or left out) so far. */
    private var released = 0L

    /** Takes [data] (kept, not copied), the delivered frames from [start]; passes on what is now old enough. */
    fun add(start: Long, data: ByteArray) {
        val frames = (data.size / frameBytes).toLong()
        items.addLast(Item.Sound(start, data, frames))
        heldFrames += frames
        nextStart = start + frames
        val due = ahead.filter { it.first < nextStart }
        ahead.removeAll(due)
        for ((at, marker) in due) place(at, marker)
        release(keep = holdFrames)
    }

    /**
     * Puts [frames] of silence (positive), or leaves that many frames out (negative), just before
     * delivered frame [at]: once it comes, if it hasn't yet, or as soon as can be, if it has
     * already been passed on.
     */
    fun gap(at: Long, frames: Long) {
        if (frames == 0L) return
        val marker = if (frames > 0) Item.Silence(frames) else Item.Drop(-frames)
        if (at >= nextStart) ahead.add(at to marker) else place(at, marker)
    }

    private fun place(at: Long, marker: Item) {
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (item is Item.Sound) {
                if (at <= item.start) break
                if (at < item.start + item.frames) {
                    val split = ((at - item.start) * frameBytes).toInt()
                    items[i] = Item.Sound(item.start, item.data.copyOfRange(0, split), at - item.start)
                    items.add(i + 1, marker)
                    items.add(i + 2, Item.Sound(at, item.data.copyOfRange(split, item.data.size), item.start + item.frames - at))
                    return
                }
            }
            i++
        }
        items.add(i, marker)
    }

    /** Passes on everything held: the take has ended. */
    fun flush() {
        for ((_, marker) in ahead) items.addLast(marker)
        ahead.clear()
        release(keep = 0)
    }

    private fun release(keep: Long) {
        while (items.isNotEmpty()) {
            when (val head = items.first()) {
                is Item.Silence -> silence(head.frames)
                is Item.Drop -> dropping += head.frames
                is Item.Sound -> {
                    if (heldFrames <= (if (released < startFrames) 0L else keep)) return
                    heldFrames -= head.frames
                    released += head.frames
                    if (dropping >= head.frames) {
                        dropping -= head.frames
                    } else {
                        val skip = (dropping * frameBytes).toInt()
                        dropping = 0
                        out(head.data, skip, head.data.size - skip)
                    }
                }
            }
            items.removeFirst()
        }
    }
}
