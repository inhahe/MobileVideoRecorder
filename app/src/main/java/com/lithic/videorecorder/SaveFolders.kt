package com.lithic.videorecorder

import android.os.Environment
import java.io.File
import java.io.IOException

/** Which folder each file of a take goes in, where Android lets this app put it. */
object SaveFolders {

    /**
     * Whether [dir] is on a removable card, which may be FAT32 and so hold no file of 4 GiB or
     * more; whether it is can't be read through Android's API.
     */
    fun onRemovableStorage(dir: File): Boolean = try {
        Environment.isExternalStorageRemovable(dir)
    } catch (_: IllegalArgumentException) {
        false // not on shared storage at all
    }

    /**
     * What is known of whether the card [dir] is on holds files of 4 GiB ([CardFiles.knownOf]),
     * for a take there or the settings screen; null if [dir] isn't on a removable card. [dir]
     * needn't exist yet: its nearest folder that does stands for it, on the same card.
     */
    fun cardKnown(dir: File, settings: Settings): CardKnown? {
        if (!onRemovableStorage(dir)) return null
        val there = generateSequence(dir.absoluteFile) { it.parentFile }.firstOrNull { it.exists() } ?: dir
        val path = try { there.canonicalPath } catch (_: IOException) { there.absolutePath }
        return CardFiles.knownOf(path, there.totalSpace, CardFiles.readMountInfo(), settings::cardBigFiles)
    }

    /**
     * The shared folders that, for an app without "All files access", Android keeps to pictures
     * and video: a sound file can't be made in them. (`Environment.DIRECTORY_MOVIES` and the rest
     * hold these names, but aren't constants, so the JVM tests would see null.)
     */
    private val PICTURE_FOLDERS = listOf("Movies", "DCIM", "Pictures")

    /**
     * Where a take's WAV goes: beside its video in [videoDir], unless the app may not make a
     * sound file there. Without "All files access" (Android 11 and later), an app may make in a
     * shared folder only the kind of file that folder is for, and Movies, DCIM and Pictures take
     * no sound; then the WAV goes in the same volume's [audioFolder], in a folder named as the
     * video's.
     *
     * @param storageRoot the top of the phone's own shared storage (`/storage/emulated/0`); a
     *   card's is `/storage/<its id>`.
     * @param mayWriteAnywhere whether the app may make any file anywhere: "All files access", or
     *   Android 10 and earlier.
     * @param audioFolder the shared folder for recordings: Recordings, or Music before Android 12.
     * @param resolve a path's real form: shared storage is reached through links too
     *   (`/storage/self/primary`, `/sdcard`), which a path's text doesn't show.
     */
    fun wavDirectory(
        videoDir: File,
        storageRoot: File,
        mayWriteAnywhere: Boolean,
        audioFolder: String,
        resolve: (File) -> File = ::real,
    ): File {
        if (mayWriteAnywhere) return videoDir
        val dir = resolve(videoDir)
        val volume = volumeOf(dir, resolve(storageRoot)) ?: return videoDir
        val top = dir.toRelativeString(volume).substringBefore(File.separatorChar)
        if (PICTURE_FOLDERS.none { it.equals(top, ignoreCase = true) }) return videoDir
        return File(File(volume, audioFolder), dir.name)
    }

    private fun real(f: File): File = try {
        f.canonicalFile
    } catch (_: IOException) {
        f.absoluteFile
    }

    /** The shared volume [dir] is on: [storageRoot], or a card's `/storage/<id>`; null for neither. */
    private fun volumeOf(dir: File, storageRoot: File): File? {
        if (dir.startsWith(storageRoot)) return storageRoot
        val storage = storageRoot.parentFile?.parentFile ?: return null // /storage/emulated/0 -> /storage
        if (!dir.startsWith(storage) || dir == storage) return null
        return File(storage, dir.toRelativeString(storage).substringBefore(File.separatorChar))
    }
}
