package com.lithic.videorecorder

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.os.Environment
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent user preferences backed by SharedPreferences: the picture's settings (camera, size,
 * frame rate, bitrate), the sound's (the voice recorder's: input, sample rate, channels, gain,
 * processing), the save folder and the file names.
 */
class Settings(context: Context) {

    private val prefs = context.getSharedPreferences("video_recorder", Context.MODE_PRIVATE)

    var firstRunComplete: Boolean
        get() = prefs.getBoolean(KEY_FIRST_RUN_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_FIRST_RUN_DONE, value).apply()

    // --- picture --------------------------------------------------------------

    /** `CameraCharacteristics.LENS_FACING_BACK` or `_FRONT`. */
    var lensFacing: Int
        get() = prefs.getInt(KEY_LENS_FACING, CameraCharacteristics.LENS_FACING_BACK)
        set(value) = prefs.edit().putInt(KEY_LENS_FACING, value).apply()

    /** The video's size as asked for; [CameraCatalog] snaps it to what the camera can record. */
    var videoSize: VideoSize
        get() = VideoSize.parse(prefs.getString(KEY_VIDEO_SIZE, null)) ?: VideoFormats.DEFAULT_SIZE
        set(value) = prefs.edit().putString(KEY_VIDEO_SIZE, value.key).apply()

    var fps: Int
        get() = prefs.getInt(KEY_FPS, VideoFormats.DEFAULT_FPS)
        set(value) = prefs.edit().putInt(KEY_FPS, value).apply()

    /** Video bitrate in Mbit/s, or 0 for the default for the size and frame rate. */
    var videoBitrateMbps: Int
        get() = prefs.getInt(KEY_VIDEO_BITRATE, 0)
        set(value) = prefs.edit().putInt(KEY_VIDEO_BITRATE, value).apply()

    fun effectiveVideoBitrateMbps(size: VideoSize, fps: Int): Int =
        videoBitrateMbps.takeIf { it > 0 } ?: VideoFormats.defaultBitrateMbps(size, fps)

    /** The camera's video stabilization, where it has it. Off by default: a tripod needs none. */
    var stabilization: Boolean
        get() = prefs.getBoolean(KEY_STABILIZATION, false)
        set(value) = prefs.edit().putBoolean(KEY_STABILIZATION, value).apply()

    /**
     * Whether the front camera's preview is mirrored, as a mirror shows one (and phones' camera
     * apps do), rather than as the video records it. Off by default: the preview looks as the
     * video will. Android 13 and later ([CameraController]).
     */
    var mirrorFrontPreview: Boolean
        get() = prefs.getBoolean(KEY_MIRROR_FRONT_PREVIEW, false)
        set(value) = prefs.edit().putBoolean(KEY_MIRROR_FRONT_PREVIEW, value).apply()

    // --- sound (as the voice recorder records it) -----------------------------

    /** Sample rate of the sound; snapped to what this device's AAC encoder really does ([audioSpec]). */
    var sampleRate: Int
        get() = prefs.getInt(KEY_SAMPLE_RATE, 48000)
        set(value) = prefs.edit().putInt(KEY_SAMPLE_RATE, value).apply()

    /** 1 = mono, 2 = stereo. */
    var channels: Int
        get() = prefs.getInt(KEY_CHANNELS, 1).coerceIn(1, 2)
        set(value) = prefs.edit().putInt(KEY_CHANNELS, value.coerceIn(1, 2)).apply()

    /** The sound's AAC bitrate in kbit/s. */
    var audioBitrateKbps: Int
        get() = prefs.getInt(KEY_AUDIO_BITRATE, 192)
        set(value) = prefs.edit().putInt(KEY_AUDIO_BITRATE, value).apply()

    /** Digital input gain in dB (see [Gain]); the home-screen slider writes it live. */
    var gainDb: Int
        get() = prefs.getInt(KEY_GAIN_DB, 0).coerceIn(Gain.MIN_DB, Gain.MAX_DB)
        set(value) = prefs.edit().putInt(KEY_GAIN_DB, value.coerceIn(Gain.MIN_DB, Gain.MAX_DB)).apply()

    /**
     * Which microphone to record from, as an [InputDevices.InputOption.key] — a *type + product
     * name* pair rather than an `AudioDeviceInfo` id, because ids are reassigned on every unplug.
     * [InputDevices.AUTOMATIC] (the default) lets Android choose.
     */
    var inputDeviceKey: String
        get() = prefs.getString(KEY_INPUT_DEVICE, InputDevices.AUTOMATIC) ?: InputDevices.AUTOMATIC
        set(value) = prefs.edit().putString(KEY_INPUT_DEVICE, value).apply()

    /** Whether the platform's voice processing is applied to captured audio (see [CaptureSource]). */
    var captureSource: CaptureSource
        get() = CaptureSource.fromId(prefs.getString(KEY_CAPTURE_SOURCE, null))
        set(value) = prefs.edit().putString(KEY_CAPTURE_SOURCE, value.id).apply()

    /** Show the sound's level, and its clipping, before recording too: the input listened to meanwhile. */
    var monitorLevel: Boolean
        get() = prefs.getBoolean(KEY_MONITOR_LEVEL, true)
        set(value) = prefs.edit().putBoolean(KEY_MONITOR_LEVEL, value).apply()

    /** Also keep the sound, uncompressed, as a WAV of the same name beside the video. */
    var saveWav: Boolean
        get() = prefs.getBoolean(KEY_SAVE_WAV, false)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_WAV, value).apply()

    /**
     * The sound's resolved spec: AAC, as an MP4's sound must be, at a rate this device's AAC encoder
     * really records ([SampleRateSupport] probes it: some claim 96 kHz and quietly run at 44.1).
     */
    fun audioSpec(): AudioFormatSpec {
        val ch = channels
        return AudioFormatSpec(
            format = AudioFormat.M4A,
            sampleRate = AudioFormatSpec.snap(sampleRate, SampleRateSupport.supported(AudioFormat.M4A, ch)),
            bitrateKbps = audioBitrateKbps,
            channels = ch
        )
    }

    /**
     * How late [encoder]'s sound comes out in [spec] ([AacPriming]), in frames; null until it has
     * been measured on this phone.
     */
    fun aacPriming(encoder: String, spec: AudioFormatSpec): Int? =
        prefs.getInt(primingKey(encoder, spec), -1).takeIf { it >= 0 }

    fun setAacPriming(encoder: String, spec: AudioFormatSpec, frames: Int) =
        prefs.edit().putInt(primingKey(encoder, spec), frames).apply()

    private fun primingKey(encoder: String, spec: AudioFormatSpec) =
        "aac_priming:$encoder:${spec.sampleRate}:${spec.channels}:${spec.bitrateKbps}"

    // --- files ----------------------------------------------------------------

    /** Absolute path of the directory new videos are saved into (null before first-run setup). */
    var saveDirectory: String?
        get() = prefs.getString(KEY_SAVE_DIR, null)
        set(value) = prefs.edit().putString(KEY_SAVE_DIR, value).apply()

    /** SimpleDateFormat pattern for a fresh file name (without extension). */
    var filenamePattern: String
        get() = prefs.getString(KEY_FILENAME_PATTERN, DEFAULT_FILENAME_PATTERN) ?: DEFAULT_FILENAME_PATTERN
        set(value) = prefs.edit().putString(KEY_FILENAME_PATTERN, value).apply()

    /**
     * When true, a new video starts with the previous one's file name instead of a fresh
     * timestamp: for several takes of one thing (the `_2`, `_3`, … suffix keeps each a separate file).
     */
    var reuseLastFilename: Boolean
        get() = prefs.getBoolean(KEY_REUSE_LAST_NAME, true)
        set(value) = prefs.edit().putBoolean(KEY_REUSE_LAST_NAME, value).apply()

    /** The name the next video will be given (without extension); null for the default. */
    var nextBaseName: String?
        get() = prefs.getString(KEY_NEXT_NAME, null)
        set(value) = prefs.edit().putString(KEY_NEXT_NAME, value).apply()

    /** Most-recently-used base names (no extension), newest first. */
    var recentBaseNames: List<String>
        get() {
            val raw = prefs.getString(KEY_RECENT_NAMES, null) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotEmpty() } }
            } catch (_: JSONException) {
                emptyList()
            }
        }
        set(value) {
            val arr = JSONArray()
            value.take(MAX_RECENT_NAMES).forEach { arr.put(it) }
            prefs.edit().putString(KEY_RECENT_NAMES, arr.toString()).apply()
        }

    /** Record [name] as the most recently used base name. */
    fun rememberBaseName(name: String) {
        recentBaseNames = mergeRecent(recentBaseNames, name)
    }

    fun clearRecentBaseNames() = prefs.edit().remove(KEY_RECENT_NAMES).apply()

    /** A fresh name from the timestamp pattern. */
    fun suggestedBaseName(now: Date = Date()): String =
        SimpleDateFormat(filenamePattern, Locale.US).format(now)

    /**
     * The name the next video gets: the one chosen for it, else the previous video's (when
     * [reuseLastFilename] is on), else a fresh timestamp.
     */
    fun startingBaseName(now: Date = Date()): String =
        nextBaseName?.takeIf { it.isNotBlank() }
            ?: (if (reuseLastFilename) recentBaseNames.firstOrNull() else null)
            ?: suggestedBaseName(now)

    /** The effective save directory as a File, falling back to the default location. */
    fun saveDirectoryFile(): File = saveDirectory?.let { File(it) } ?: defaultSaveDirectory()

    /**
     * The files of takes under way, each from the moment it is made until its take ends (paths):
     * what a take the app died during left behind, which the next start offers to finish
     * ([TakeRepair]).
     */
    val unfinishedFiles: Set<String>
        get() = prefs.getStringSet(KEY_UNFINISHED, null)?.toSet() ?: emptySet()

    /** Adds [file] to [unfinishedFiles]. From any thread. */
    fun addUnfinished(file: File) = synchronized(UNFINISHED_LOCK) {
        prefs.edit().putStringSet(KEY_UNFINISHED, unfinishedFiles + file.absolutePath).apply()
    }

    /** Takes [files] out of [unfinishedFiles]: finished, or let be. From any thread. */
    fun forgetUnfinished(files: Collection<File>) = synchronized(UNFINISHED_LOCK) {
        val left = unfinishedFiles - files.map { it.absolutePath }.toSet()
        prefs.edit().putStringSet(KEY_UNFINISHED, left).apply()
    }

    /** Whether the card kept under [key] ([CardFiles.memoryKey]) holds files of 4 GiB, as a take found out; null if none has. */
    fun cardBigFiles(key: String): Boolean? =
        if (prefs.contains(KEY_CARD_PREFIX + key)) prefs.getBoolean(KEY_CARD_PREFIX + key, false) else null

    /** Keeps what a take found out about the card [key] ([cardBigFiles]). */
    fun rememberCard(key: String, bigFiles: Boolean) = prefs.edit().putBoolean(KEY_CARD_PREFIX + key, bigFiles).apply()

    /** Forgets what takes found out about the card [key]: the next to reach 4 GiB finds out again. */
    fun forgetCard(key: String) = prefs.edit().remove(KEY_CARD_PREFIX + key).apply()

    companion object {
        private const val KEY_CARD_PREFIX = "card_big_files_"
        /** Every [Settings]' changes to [unfinishedFiles] one at a time: each reads, then writes the set. */
        private val UNFINISHED_LOCK = Any()
        private const val KEY_UNFINISHED = "unfinished_files"
        private const val KEY_FIRST_RUN_DONE = "first_run_done"
        private const val KEY_LENS_FACING = "lens_facing"
        private const val KEY_VIDEO_SIZE = "video_size"
        private const val KEY_FPS = "fps"
        private const val KEY_VIDEO_BITRATE = "video_bitrate_mbps"
        private const val KEY_STABILIZATION = "stabilization"
        private const val KEY_MIRROR_FRONT_PREVIEW = "mirror_front_preview"
        private const val KEY_SAMPLE_RATE = "sample_rate"
        private const val KEY_CHANNELS = "channels"
        private const val KEY_AUDIO_BITRATE = "audio_bitrate_kbps"
        private const val KEY_GAIN_DB = "gain_db"
        private const val KEY_INPUT_DEVICE = "input_device_key"
        private const val KEY_CAPTURE_SOURCE = "capture_source"
        private const val KEY_SAVE_WAV = "save_wav"
        private const val KEY_MONITOR_LEVEL = "monitor_level"
        private const val KEY_SAVE_DIR = "save_dir"
        private const val KEY_FILENAME_PATTERN = "filename_pattern"
        private const val KEY_REUSE_LAST_NAME = "reuse_last_filename"
        private const val KEY_NEXT_NAME = "next_base_name"
        private const val KEY_RECENT_NAMES = "recent_base_names"

        const val DEFAULT_FILENAME_PATTERN = "'Video_'yyyyMMdd_HHmmss"

        /** How many previously-used file names are remembered. */
        const val MAX_RECENT_NAMES = 12

        /** AAC bitrates offered, in kbit/s. */
        val AUDIO_BITRATES_KBPS = listOf(96, 128, 160, 192, 256, 320)

        /**
         * Put [name] at the front of [existing], removing any earlier (case-insensitive) copy and
         * capping the list at [max]. Blank names are ignored. Pure, so it's unit-testable.
         */
        fun mergeRecent(existing: List<String>, name: String, max: Int = MAX_RECENT_NAMES): List<String> {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return existing
            val rest = existing.filterNot { it.equals(trimmed, ignoreCase = true) || it.isBlank() }
            return (listOf(trimmed) + rest).take(max)
        }

        /** A reasonable default target: <shared storage>/Movies/VideoRecordings. */
        fun defaultSaveDirectory(): File =
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VideoRecordings")
    }
}
