package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SaveFoldersTest {

    private val root = File("/storage/emulated/0")
    private fun wavDir(videoDir: File, mayWriteAnywhere: Boolean = false) =
        SaveFolders.wavDirectory(videoDir, root, mayWriteAnywhere, "Recordings")

    /** [path] as the File it is on this machine (the JVM's own drive prefix included). */
    private fun f(path: String) = File(path).absoluteFile

    @Test
    fun withAllFilesAccessTheWavGoesBesideTheVideo() {
        val movies = File(root, "Movies/VideoRecordings")
        assertEquals(movies, wavDir(movies, mayWriteAnywhere = true))
    }

    @Test
    fun withoutItAFolderForPicturesSendsTheWavToRecordings() {
        // The default folder: Android refuses a sound file under Movies to an app without the access.
        assertEquals(f("/storage/emulated/0/Recordings/VideoRecordings"), wavDir(File(root, "Movies/VideoRecordings")))
        assertEquals(f("/storage/emulated/0/Recordings/Camera"), wavDir(File(root, "DCIM/Camera")))
        assertEquals(f("/storage/emulated/0/Recordings/Shots"), wavDir(File(root, "pictures/Shots")))
    }

    @Test
    fun foldersThatTakeAnyFileKeepTheWav() {
        val documents = File(root, "Documents/Takes")
        assertEquals(documents, wavDir(documents))
        val download = File(root, "Download")
        assertEquals(download, wavDir(download))
    }

    @Test
    fun aCardFollowsTheSameRuleOnItsOwnVolume() {
        assertEquals(f("/storage/1234-5678/Recordings/Takes"), wavDir(File("/storage/1234-5678/Movies/Takes")))
        val documents = File("/storage/1234-5678/Documents")
        assertEquals(documents, wavDir(documents))
    }

    @Test
    fun aFolderReachedThroughALinkIsRecognised() {
        // /storage/self/primary is a link to /storage/emulated/0: resolved, it's Movies there.
        val alias = f("/storage/self/primary")
        val resolve = { file: File ->
            val path = file.absoluteFile
            if (path.startsWith(alias)) File(root.absoluteFile, path.toRelativeString(alias)) else path
        }
        val wav = SaveFolders.wavDirectory(File("/storage/self/primary/Movies/Takes"), root, false, "Recordings", resolve)
        assertEquals(f("/storage/emulated/0/Recordings/Takes"), wav)
    }

    @Test
    fun aFolderOutsideSharedStorageKeepsTheWav() {
        val elsewhere = File("/data/media/takes")
        assertEquals(elsewhere, wavDir(elsewhere))
    }
}
