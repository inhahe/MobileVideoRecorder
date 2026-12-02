package com.lithic.videorecorder

import android.media.AudioDeviceInfo
import java.io.File

/**
 * One video being recorded: the camera drawing into the [VideoEncoder], the [AudioCapture] taking
 * the sound, both into one [AvMuxer].
 *
 * The sound starts first, so that the picture's first frame is never earlier than the earliest
 * sound held: what came before that frame is dropped, and the file starts with both together.
 *
 * @param file the MP4 to write.
 * @param wavFile where to keep the sound as WAV too, or null.
 * @param orientationHint how far players should turn the picture (`AvTiming.orientationHint`).
 * @param aacPrimingFrames how late the named AAC encoder puts out its sound ([AacPriming]);
 *   asked on the capture thread when the first sound goes in.
 * @param card what is known of whether the take's card holds files of 4 GiB, which its MP4 and
 *   WAV share and add to ([CardFiles]); null for storage that isn't a removable card. Asked for,
 *   not defaulted: a take on a card left without it would fail at 4 GiB on FAT32.
 * @param onFileMade told of every file the take is about to make (its MP4s and WAVs, parts
 *   included), on whichever thread makes it: what a take the app dies during leaves behind.
 */
class VideoRecording(
    private val camera: CameraController,
    val format: PictureFormat,
    val audioSpec: AudioFormatSpec,
    val file: File,
    val wavFile: File?,
    analyzer: SpectrumAnalyzer?,
    gainDb: Int,
    input: AudioDeviceInfo?,
    audioSource: Int,
    orientationHint: Int,
    aacPrimingFrames: (encoder: String) -> Int,
    private val card: CardAnswer?,
    private val onFileMade: (File) -> Unit = {},
) {
    /** The files this take has made, or was about to: what [onFileMade] was told. */
    private val noted = java.util.Collections.synchronizedList(ArrayList<File>())

    /**
     * Every file [onFileMade] was told of: the take's MP4s and WAVs, parts included, deleted ones
     * too. (Not [AvMuxer.madeFiles], the MP4s alone.)
     */
    val notedFiles: List<File> get() = synchronized(noted) { noted.toList() }

    private fun noteMade(file: File) {
        noted.add(file)
        onFileMade(file)
    }

    private val pauses = Pauses()
    // After a pause the picture may need a keyframe asked for again (PictureGate).
    private val muxer = AvMuxer(file, orientationHint, format.fps, pauses, requestKeyframe = { video?.requestKeyframe() }, card = card, onPartMade = ::noteMade)
    @Volatile private var video: VideoEncoder? = null
    private val audio = AudioCapture(audioSpec, muxer, wavFile, analyzer, gainDb, input, audioSource, aacPrimingFrames, pauses, card = card, onPartMade = ::noteMade)

    /** What a finished recording came to. */
    class Report(
        /**
         * The video's files, in order: one, unless the take outgrew what a file can hold here and
         * went on in parts. Empty if nothing was recorded (the files are then deleted).
         */
        val files: List<File>,
        /**
         * The WAV copy of the sound, in order: one, unless it outgrew what a WAV holds (4 GiB) and
         * went on in parts. Empty when not kept, or when nothing was recorded.
         */
        val wavFiles: List<File>,
        /** What ended the WAV before the take did (the take went on), if anything did. */
        val wavError: Throwable?,
        /** How much of the WAV is silence where the card fell behind with it, in µs (the video's sound is whole). */
        val wavSilencedUs: Long,
        val durationUs: Long,
        /** How the take's sound clipped (not counting what clipped while paused, which isn't in it). */
        val clips: ClipRecord,
        /** What ended the recording early or spoiled part of it, if anything did. */
        val error: Throwable?,
        /** False when the sound or the picture was placed by an estimate, not its own timestamps. */
        val timedExactly: Boolean,
    )

    var gainDb: Int
        get() = audio.gainDb
        set(value) { audio.gainDb = value }

    var preferredInput: AudioDeviceInfo?
        get() = audio.preferredInput
        set(value) { audio.preferredInput = value }

    val routedInputLabel: String? get() = audio.routedInputLabel

    /** Called when Android settles or moves the capture's input ([routedInputLabel] has changed). */
    var onRoutingChanged: (() -> Unit)?
        get() = audio.onRoutingChanged
        set(value) { audio.onRoutingChanged = value }

    /** How the input has clipped so far, paused or not: what the clip lights show. */
    val clips: ClipRecord get() = audio.clips

    /** Whether the picture has started (its first frame is in). */
    val pictureStarted: Boolean get() = muxer.hasVideo

    /** Whether the take is paused. */
    val paused: Boolean get() = pauses.paused

    /** How long the take has been paused, in all, in milliseconds. */
    fun pausedMs(): Long = pauses.pausedNanos(System.nanoTime()) / 1_000_000L

    /**
     * Pauses the take: the camera stops drawing into the encoder, and the sound captured from now
     * on is left out, until [resume]; the file closes the gap, in step. Returns false if it can't
     * yet: the picture and the sound must both have started.
     */
    fun pause(): Boolean {
        if (pauses.paused || !muxer.hasVideo) return false
        val now = System.nanoTime()
        val frame = audio.captureFrameAt(now) ?: return false
        pauses.begin(now, frame)
        camera.setDrawing(false)
        return true
    }

    /**
     * Goes on with the take after [pause], from a fresh keyframe. Once the sound has stopped (the
     * take is ending) there is nothing to go on with, and the pause stays.
     */
    fun resume() {
        if (!pauses.paused) return
        val now = System.nanoTime()
        pauses.end(now, audio.captureFrameAt(now) ?: return)
        video?.requestKeyframe()
        camera.setDrawing(true)
    }

    /**
     * Called (on a background thread) when the sound or the picture stops by itself with an error:
     * the owner should then [stop], which keeps what was recorded and reports the error.
     */
    var onFailed: (() -> Unit)? = null

    /**
     * Starts the sound, the encoder and the camera's drawing into it. Throws if the MP4 can't be
     * made, or the sound or the encoder can't start (nothing is kept then); [onCameraFailed] runs (on the camera's thread)
     * if the camera can't record.
     */
    fun start(onCameraFailed: (String) -> Unit) {
        audio.onCaptureFailed = { onFailed?.invoke() }
        noteMade(file)
        wavFile?.let { noteMade(it) }
        val encoder = try {
            muxer.checkWritable()
            audio.start()
            VideoEncoder(format.size, format.fps, format.bitrateMbps, muxer).also { v ->
                video = v
                v.onFailed = { onFailed?.invoke() }
                v.start()
            }
        } catch (t: Throwable) {
            discard()
            throw t
        }
        camera.startRecording(encoder.inputSurface, onFailed = onCameraFailed)
        active = this
    }

    /**
     * Stops the camera's drawing into the encoder, then the encoder and the sound, and finishes the
     * file. Blocks for up to a few seconds: call it off the main thread. The sound, which runs on
     * until then, is cut where the picture ends, in the MP4 and the WAV. Keeps what was recorded
     * even after an error; a file with no picture in it is deleted, with its WAV. Calls after
     * the first wait for it and return its report.
     */
    @Synchronized
    fun stop(): Report {
        report?.let { return it }
        stopping = true
        try {
            return stopNow().also { report = it }
        } finally {
            if (active === this) active = null
        }
    }

    /** Set once [stop] has begun: a crash inside it must not start it again. */
    private var stopping = false
    private var report: Report? = null

    private fun stopNow(): Report {
        val errors = ArrayList<Throwable>()
        camera.stopRecording()
        try { video?.finish() } catch (t: Throwable) { errors.add(t) }
        try { audio.stop(muxer.pictureEndUs) } catch (t: Throwable) { errors.add(t) }
        if (muxer.soundAbandoned) errors.add(IllegalStateException("the sound never started, so the video has none"))
        val kept = try {
            muxer.finish()
        } catch (t: Throwable) {
            // A file whose index couldn't be written can still be repaired; a deleted one can't.
            // Only a take with no file started at all goes.
            errors.add(t)
            muxer.files.isNotEmpty()
        }
        if (!kept) {
            muxer.madeFiles.forEach { it.delete() }
            deleteWav()
        }
        // A card believed to hold big files whose MP4 was refused past FAT32's size: it doesn't
        // (its later takes split). The WAV, which goes on in parts, has said so already.
        card?.let { c -> errors.forEach { c.refutedBy(it) } }
        return Report(
            files = if (kept) muxer.files else emptyList(),
            wavFiles = if (kept) audio.wavFiles.toList() else emptyList(),
            wavError = audio.wavError,
            wavSilencedUs = audio.wavSilencedUs,
            durationUs = muxer.videoEndUs,
            clips = audio.takeClips,
            error = errors.firstOrNull(),
            timedExactly = audio.timedExactly && muxer.pictureTimedExactly,
        )
    }

    /** After a failed start: ends everything and deletes the files. */
    private fun discard() {
        try { video?.finish() } catch (_: Throwable) {}
        try { audio.stop(pictureEndUs = -1L) } catch (_: Throwable) {}
        try { muxer.finish() } catch (_: Throwable) {}
        muxer.madeFiles.forEach { it.delete() }
        deleteWav()
    }

    /** Whether [stop] waits for thread [t] to end: one of the take's own. */
    private fun waitsOn(t: Thread): Boolean = audio.runsOn(t) || video?.runsOn(t) == true || camera.runsOn(t)

    private fun deleteWav() {
        audio.wavFiles.forEach { it.delete() }
        wavFile?.delete()
    }

    companion object {
        /** The take being recorded, if one is: what a crash must finish. */
        @Volatile
        private var active: VideoRecording? = null

        /** Whether a take is under way, from its start until its stop is done, in any screen. */
        val underWay: Boolean get() = active != null

        private var guarded = false

        /**
         * Finishes the take in progress when the app is about to die of an uncaught exception,
         * on any thread, before Android's own handler ends the process. A take cut off plays up
         * to its last whole fragment ([Mp4Writer]), but loses the fragment being gathered and
         * the sound held back, and stays a fragmented MP4, which not every editor or player
         * takes (some can't seek in it); finished, it is whole and ordinary. (The WAV is
         * readable either way.) Installed once.
         *
         * Where the crashed thread is one [stop] waits for (capture, the encoder, the camera's),
         * the take is finished on a thread of its own, and the crashed one let end. Anywhere else
         * (the main thread, above all) it is finished right there: once the handler returns from
         * a main-thread crash, the runtime begins shutting down, which the finishing must not race.
         * A crash while another thread is in [stop] waits for it; one inside it (the monitor let
         * go as that thread unwound) leaves it alone. Android's own handler runs in the end,
         * always.
         */
        @Synchronized
        fun guardAgainstCrashes() {
            if (guarded) return
            guarded = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                val take = active
                val finish = {
                    try {
                        if (take != null) synchronized(take) { if (!take.stopping) take.stop() }
                    } catch (_: Throwable) {
                    }
                }
                if (take != null && take.waitsOn(thread)) {
                    val handedOver = try {
                        Thread({
                            finish()
                            previous?.uncaughtException(thread, error)
                        }, "finish-on-crash").start()
                        true
                    } catch (_: Throwable) {
                        false // no thread to be had: the take can't be finished without this one
                    }
                    if (!handedOver) previous?.uncaughtException(thread, error)
                } else {
                    finish()
                    previous?.uncaughtException(thread, error)
                }
            }
        }
    }
}
