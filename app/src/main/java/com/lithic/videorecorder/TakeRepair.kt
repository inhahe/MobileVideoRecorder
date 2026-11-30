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

    /** What [file] was left as; [FileState.UNKNOWN] for one that isn't there. */
    fun inspect(file: File): FileState = when {
        !file.isFile -> FileState.UNKNOWN
        isWav(file) -> WavPcmEncoder.inspectCutOff(file)
        else -> Mp4Finish.inspect(file)
    }

    /**
     * Finishes [file] as [inspect] says it is: one cut off made whole, one in which nothing was
     * recorded deleted (as a take that ends with nothing is), any other left alone. Returns what
     * it was. Throws if writing fails: the file is then as playable as before.
     */
    fun finish(file: File): FileState {
        if (!file.isFile) return FileState.UNKNOWN
        val state = if (isWav(file)) WavPcmEncoder.finishCutOff(file) else Mp4Finish.finish(file)
        if (state == FileState.EMPTY) file.delete()
        return state
    }

    private fun isWav(file: File) = file.extension.equals("wav", ignoreCase = true)
}
