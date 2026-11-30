package com.lithic.videorecorder

import java.io.File

/**
 * A take the app died during (killed, the phone out of battery), from its files
 * ([Settings.unfinishedFiles]): what each was left as, and finishing it, which `MainActivity`
 * offers on the next start. Its MP4s play as they are, but not every player can seek in a
 * fragmented MP4, nor every editor open one ([Mp4Finish]); its WAVs too may say a length short of
 * what they hold ([WavPcmEncoder.inspectCutOff]). Pure (`java.io`).
 */
internal object TakeRepair {

    /**
     * What [file] was left as. One that isn't there is [FileState.GONE] if its storage is
     * there ([mounted]: whether the volume holding a path is in, and readable), else
     * [FileState.UNREACHABLE], as is one that can't be read now: a card taken out (being copied on
     * a PC, say) or still mounting, or the access to a folder withdrawn, mustn't make a take that
     * is only out of reach be forgotten.
     */
    fun inspect(file: File, mounted: (File) -> Boolean = { true }): FileState = when {
        !file.exists() -> if (mounted(file)) FileState.GONE else FileState.UNREACHABLE
        !file.isFile -> FileState.UNKNOWN
        !file.canRead() -> FileState.UNREACHABLE
        isWav(file) -> WavPcmEncoder.inspectCutOff(file)
        else -> Mp4Finish.inspect(file)
    }

    /**
     * Finishes [file] as [inspect] says it is: one cut off made whole, one in which nothing was
     * recorded deleted (as a take that ends with nothing is), any other left alone. Returns what
     * it was ([mounted] as for [inspect]). Throws if writing fails: the file is then as playable
     * as before.
     */
    fun finish(file: File, mounted: (File) -> Boolean = { true }): FileState {
        if (!file.exists()) return if (mounted(file)) FileState.GONE else FileState.UNREACHABLE
        if (!file.isFile) return FileState.UNKNOWN
        val state = if (isWav(file)) WavPcmEncoder.finishCutOff(file) else Mp4Finish.finish(file)
        if (state == FileState.EMPTY) file.delete()
        return state
    }

    private fun isWav(file: File) = file.extension.equals("wav", ignoreCase = true)

    /** What becomes of a noted file ([Settings.unfinishedFiles]) found so. */
    enum class Fate {
        /** No longer noted: whole, gone, or not this app's to mend. */
        FORGET,
        /** Noted still, and looked at again the next time: out of reach now. */
        KEEP,
        /** Offered to be finished (or, empty, removed). */
        OFFER,
    }

    fun fate(state: FileState): Fate = when (state) {
        FileState.FINISHED, FileState.GONE, FileState.UNKNOWN -> Fate.FORGET
        FileState.UNREACHABLE -> Fate.KEEP
        FileState.CUT_OFF, FileState.EMPTY -> Fate.OFFER
    }
}
