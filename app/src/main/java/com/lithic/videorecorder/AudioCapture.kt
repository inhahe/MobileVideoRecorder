package com.lithic.videorecorder

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min

/**
 * The sound of a video, captured as the voice recorder captures it: one `AudioRecord` reading
 * 16-bit PCM from the chosen input (a USB mic, say) at the chosen rate, the gain applied in
 * software, clipping counted, the spectrum meter fed. Android's own video recording takes the
 * sound another way, which some USB mics give nothing to.
 *
 * The sound is laid against the picture by time: `AudioRecord.getTimestamp` says when the frames
 * were captured, on `CLOCK_MONOTONIC`, and the sound is held until the picture's first frame
 * exists ([AvMuxer.videoStartNanos], on the same clock); then whatever came before that frame is
 * dropped, or silence put first if the sound started after it, so that the file's time 0 is the
 * same moment in both. From there it is encoded to AAC into the MP4, and, if [wavFile] is given,
 * written to that WAV as well, from the same moment to the same end. Through the take a
 * timestamp is read after every buffer ([SoundClock]): sound the input loses on the way is
 * filled with silence, and the picture is placed on the sound's own timeline, so a microphone
 * whose clock runs a little fast or slow stays in step.
 *
 * @param spec the sound's format: AAC at a rate the device's encoder really does.
 * @param initialInput the input to record from, null for Android's choice ("Automatic").
 * @param audioSource the `MediaRecorder.AudioSource` ([CaptureSource]).
 * @param aacPrimingFrames how late the named AAC encoder's sound comes out ([AacPriming]): the
 *   track leaves that much of its start out of the encoder's input, so its sound is on time.
 *   Asked on the capture thread, when the first sound goes in.
 * @param pauses the take's pauses: the sound captured in one is left out.
 */
class AudioCapture(
    private val spec: AudioFormatSpec,
    private val muxer: AvMuxer,
    private val wavFile: File?,
    private val analyzer: SpectrumAnalyzer?,
    initialGainDb: Int,
    initialInput: AudioDeviceInfo?,
    private val audioSource: Int,
    private val aacPrimingFrames: (encoder: String) -> Int,
    private val pauses: Pauses,
) {
    /** Cached linear multiplier so the capture loop never does a pow() per buffer. */
    @Volatile private var gainLinear: Float = Gain.linear(initialGainDb)

    /** Digital input gain in dB; safe to change while recording (the next buffer takes it). */
    @Volatile var gainDb: Int = initialGainDb
        set(value) {
            val clamped = value.coerceIn(Gain.MIN_DB, Gain.MAX_DB)
            field = clamped
            gainLinear = Gain.linear(clamped)
        }

    /**
     * The input to record from (a hint: see [routedInputLabel] for where capture really is).
     * Changing it mid-recording re-routes the running stream.
     */
    @Volatile var preferredInput: AudioDeviceInfo? = initialInput
        set(value) {
            field = value
            try { audioRecord?.setPreferredDevice(value) } catch (_: Throwable) {}
        }

    /** Label of the device the sound is really coming from, or null when not capturing. */
    val routedInputLabel: String?
        get() = audioRecord?.routedDevice?.let { InputDevices.optionFor(it).label }

    /**
     * Called (on the main thread) when Android settles or moves capture onto an input, so
     * [routedInputLabel] is worth reading again; it asks Android for its devices.
     */
    @Volatile var onRoutingChanged: (() -> Unit)? = null
    private val routingListener = AudioRouting.OnRoutingChangedListener { onRoutingChanged?.invoke() }

    /**
     * How the input has clipped so far, in every buffer read: what the clip lights show. Written
     * only by the capture thread, a whole record at a time.
     */
    @Volatile var clips: ClipRecord = ClipRecord.NONE
        private set

    /**
     * How the take's own sound has clipped: [clips] less what clipped in a pause, which the take
     * leaves out. What the message after the take goes by. Written as [clips] is.
     */
    @Volatile var takeClips: ClipRecord = ClipRecord.NONE
        private set

    /**
     * False when the device gave no capture timestamps and the sound's start was placed by when
     * its buffers arrived instead: in step with the picture to within some tens of milliseconds,
     * not exactly.
     */
    @Volatile var timedExactly = true
        private set

    /** Called on the capture thread when capture ends by itself with an error. */
    @Volatile var onCaptureFailed: (() -> Unit)? = null

    @Volatile private var recording = false
    private var worker: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var aac: AacTrack? = null
    private var wav: WavTrack? = null
    private var aligner: Aligner? = null
    @Volatile private var failure: Throwable? = null

    /** The WAV's files, in order ([wavFile], then any parts after it); read after [stop]. */
    val wavFiles = ArrayList<File>()

    /** What ended the WAV before the take did, if anything did; read after [stop]. */
    @Volatile var wavError: Throwable? = null
        private set

    private val frameBytes = 2 * spec.channels
    private val channelMask =
        if (spec.channels >= 2) AndroidAudioFormat.CHANNEL_IN_STEREO else AndroidAudioFormat.CHANNEL_IN_MONO

    /**
     * The sound's capture frame at [nanos], for a pause to begin or end at; null until the sound
     * has been laid against the picture (pauses can't come before).
     */
    fun captureFrameAt(nanos: Long): Long? = aligner?.clock?.captureFrameAt(nanos)

    /** Whether [t] is capture's own thread. */
    fun runsOn(t: Thread): Boolean = t === worker

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before recording starts.
    fun start() {
        val minBuffer = AudioRecord.getMinBufferSize(spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer == AudioRecord.ERROR || minBuffer == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalStateException("Sample rate ${spec.sampleRate} not supported for capture")
        }
        // A second of buffer at least: capture must outlast a stall of the thread that reads it
        // (it also encodes and writes the WAV), or the sound it loses comes out as a gap.
        val bufferSize = maxOf(minBuffer * 2, spec.sampleRate * frameBytes)
        val ar = AudioRecord(audioSource, spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT, bufferSize)
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            throw IllegalStateException("AudioRecord failed to initialise")
        }
        preferredInput?.let { ar.setPreferredDevice(it) }
        ar.addOnRoutingChangedListener(routingListener, null)
        audioRecord = ar
        try {
            aac = AacTrack(spec, muxer, aacPrimingFrames).also { it.start() }
            wav = wavFile?.let { file ->
                val dir = file.absoluteFile.parentFile ?: file
                val partBytes = if (SaveFolders.onRemovableStorage(dir)) WavTrack.FAT32_PART_BYTES else Long.MAX_VALUE
                WavTrack(open = { n -> openWavPart(file, n) }, frameBytes = frameBytes, partBytes = partBytes).also { it.start() }
            }
        } catch (t: Throwable) {
            releaseAll()
            throw t
        }

        analyzer?.reset()
        recording = true
        ar.startRecording()
        val aligner = Aligner(ar).also { this.aligner = it }
        muxer.soundClock = aligner.clock
        val loop = CaptureLoop(
            buffer = ByteArray(CaptureLoop.readBytes(spec.sampleRate, spec.channels, bufferSize)),
            read = { ar.read(it, 0, it.size) },
            deliver = { buffer, read ->
                // Gain first, so the file, the meter and the clip warnings all agree.
                val clipped = Gain.apply(buffer, read, gainLinear)
                if (clipped.any) clips = clips.add(clipped, SystemClock.elapsedRealtime())
                analyzer?.push(buffer, read, spec.channels, spec.sampleRate)
                aligner.deliver(buffer, read, clipped)
            },
            clearMeter = { analyzer?.reset() },
            isRecording = { recording },
            isPaused = { false },
        )
        worker = thread(name = "audio-capture") {
            try {
                loop.run()
            } catch (t: Throwable) {
                failure = t
            }
            if (failure != null) onCaptureFailed?.invoke()
        }
    }

    /**
     * Stops capture and finishes the sound: the AAC track's last frames into the muxer, and the
     * WAV, cut where the picture ends ([pictureEndUs], in the file's time; negative for no cut),
     * as the muxer cuts the AAC track; a WAV that got no sound at all is deleted. Throws what
     * stopped capture, if it failed; what was captured before is kept either way.
     */
    fun stop(pictureEndUs: Long) {
        recording = false
        worker?.join()
        worker = null
        var error = failure
        fun keep(t: Throwable) {
            if (error == null) error = t
        }
        try {
            try { audioRecord?.stop() } catch (_: Throwable) {}
            try {
                // The capture thread has ended: what it held back goes in now.
                aligner?.flush()
                aligner?.aacFailure?.let { keep(it) }
                if (aac?.finish() != true) muxer.noAudio()
            } catch (t: Throwable) {
                keep(t)
                // No sound will come: the file goes on without it, which may fail in its turn.
                try { muxer.noAudio() } catch (t2: Throwable) { keep(t2) }
            }
            try {
                wav?.let { w ->
                    w.finish(if (pictureEndUs >= 0) pictureEndUs * spec.sampleRate / 1_000_000L else -1L)
                    wavError = w.error
                }
            } catch (t: Throwable) {
                keep(t)
            }
            wavFiles.retainAll { it.exists() }
        } finally {
            releaseAll()
            analyzer?.reset()
        }
        error?.let { throw it }
    }

    /**
     * Part [n] of the WAV that starts as [first]: [first] itself, then `<name>_part<n+1>.wav`,
     * never one that exists. Each is listed in [wavFiles] once made.
     */
    private fun openWavPart(first: File, n: Int): WavPart {
        val file = if (n == 0) first
        else StorageUtil.uniqueFile(first.absoluteFile.parentFile ?: first, "${first.nameWithoutExtension}_part${n + 1}", "wav")
        val part = WavPcmEncoder(spec, file)
        try {
            part.start()
        } catch (t: Throwable) {
            part.abort() // a file made but not started holds nothing
            throw t
        }
        wavFiles.add(file)
        return part
    }

    /** Lets go of everything capture holds, finished or not: the microphone, the encoder. */
    private fun releaseAll() {
        audioRecord?.removeOnRoutingChangedListener(routingListener)
        audioRecord?.release()
        audioRecord = null
        aac?.release()
        aac = null
        wav = null
        aligner = null
    }

    /**
     * Lays the captured sound against the picture: times it ([SoundClock], from a capture
     * timestamp read after every buffer), holds it until the picture's first frame is known, then
     * drops what came before that frame (or pads silence) and passes everything on, filling with
     * silence the sound the input loses on the way (or dropping what it delivers too much). The
     * sound goes on [HOLD_BACK_SECONDS] late ([SoundDelay]), so that silence can go where the
     * sound was lost, which is known only a second or so after; the pauses are left out as it
     * comes out of that ([PauseCut]), where every frame's place is known. Used on the capture
     * thread, and by [flush] once it has ended.
     */
    private inner class Aligner(private val ar: AudioRecord) {
        val clock = SoundClock(spec.sampleRate)
        private val stamp = AudioTimestamp()
        private val held = ArrayDeque<Chunk>()
        private var heldBytes = 0L
        private var framesRead = 0L
        private var aligned = false
        /** Frames delivered before the picture's first, still to leave out. */
        private var skipFrames = 0L

        private val maxHeldBytes = spec.sampleRate.toLong() * frameBytes * MAX_HOLD_SECONDS
        private val delay = SoundDelay(
            frameBytes,
            holdFrames = spec.sampleRate.toLong() * HOLD_BACK_SECONDS,
            // Enough for the encoder's priming and first frames: the MP4 starts with them.
            startFrames = spec.sampleRate.toLong() / 4,
            // Nothing comes out before the first sound goes in, by which time [align] has made it.
            out = { data, offset, length -> cut.sound(data, offset, length) },
            silence = { frames -> cut.silence(frames) },
        )

        /** The pauses left out of what the hold-back passes on; made by [align]. */
        private lateinit var cut: PauseCut

        private inner class Chunk(val startFrame: Long, val data: ByteArray)

        /** Takes [read] bytes of [buffer], the gain applied, which clipped as [clipped] says. */
        fun deliver(buffer: ByteArray, read: Int, clipped: ClipCount) {
            val startFrame = framesRead
            val frames = (read / frameBytes).toLong()
            framesRead += frames
            if (clipped.any) {
                // Roughly placed (a gap not yet confirmed moves it): enough to say whether it was paused.
                val first = clock.captureFrameOf(startFrame)
                if (pauses.keptFrames(first, first + frames).isNotEmpty()) {
                    takeClips = takeClips.add(clipped, SystemClock.elapsedRealtime())
                }
            }
            val gap = readTimestamp()
            pollAac()
            if (aligned) {
                gap?.let { correct(it) }
                hold(startFrame, buffer.copyOf(read))
                // The video has no sound any more: end the take, as any capture failure does.
                aacFailure?.let { throw it }
                return
            }
            held.addLast(Chunk(startFrame, buffer.copyOf(read)))
            heldBytes += read
            // The picture is slow to start: keep only the last few seconds, which is all it can need.
            while (heldBytes > maxHeldBytes && held.size > 1) heldBytes -= held.removeFirst().data.size
            val videoStart = muxer.videoStartNanos
            if (clock.anchored && videoStart >= 0) align(videoStart)
        }

        /**
         * Gives the clock a capture timestamp, if the device has one; returns the gap it found, if
         * it found one. A device that gives none within a second is timed by an estimate instead:
         * the buffer just read ended about now.
         */
        private fun readTimestamp(): SoundClock.Gap? {
            val ok = try {
                ar.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && stamp.nanoTime > 0
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                timedExactly = true
                return clock.observe(stamp.framePosition, stamp.nanoTime)
            }
            if (!clock.anchored && framesRead >= spec.sampleRate) {
                clock.observe(framesRead, System.nanoTime())
                timedExactly = false
            }
            return null
        }

        /** Passes on the sound still held back: capture has ended. */
        fun flush() = delay.flush()

        private fun align(videoStartNanos: Long) {
            val first = held.first()
            // Positive: frames captured before the picture's first frame, to leave out; negative:
            // the sound started after it, by that many frames of silence.
            val offset = clock.start(videoStartNanos) - first.startFrame
            // The sound starts before the picture and is held at most MAX_HOLD_SECONDS, so the two
            // can be no further apart than that. More means their clocks don't match: say so,
            // rather than fill the track with hours of silence.
            val apart = abs(offset) / spec.sampleRate
            check(apart <= MAX_HOLD_SECONDS) { "The sound's and the picture's clocks are $apart s apart" }
            // The hold-back's first frame is the one captured with the picture's first frame, or,
            // when the sound started after that, the sound's own first, after the silence put first.
            cut = PauseCut(
                frameBytes, pauses,
                next = clock.captureFrameAt(videoStartNanos)!! + maxOf(0L, -offset),
                out = { data, from, length -> put(data, from, length) },
                outSilence = { frames -> feedSilence(frames) },
            )
            if (offset < 0) feedSilence(-offset) else skipFrames = offset
            aligned = true
            for (chunk in held) hold(chunk.startFrame, chunk.data)
            held.clear()
            heldBytes = 0
        }

        /**
         * Delivered sound from [start] into the hold-back, less what came before the picture's first
         * frame ([skipFrames]): left out here, not after it, so the sound [SoundDelay] lets through
         * at once is sound the track keeps.
         */
        private fun hold(start: Long, data: ByteArray) {
            val skip = min(skipFrames, (data.size / frameBytes).toLong())
            if (skip == 0L) return delay.add(start, data)
            skipFrames -= skip
            val bytes = (skip * frameBytes).toInt()
            if (bytes < data.size) delay.add(start + skip, data.copyOfRange(bytes, data.size))
        }

        /**
         * Collects what the AAC encoder has put out. Called for every buffer read, not only when
         * sound goes in: after the start, the hold-back lets nothing through for two seconds,
         * and the MP4 can't start until the first encoded sample reaches it.
         */
        private fun pollAac() {
            val track = aac ?: return
            try {
                track.poll()
            } catch (t: Throwable) {
                aacFailure = t
                track.release()
                aac = null
            }
        }

        /** Puts silence in for [gap] where the sound was lost (or leaves frames out, the other way). */
        private fun correct(gap: SoundClock.Gap) {
            // A gap longer than the hold isn't sound lost on the way: the timing has gone wrong.
            check(abs(gap.frames) / spec.sampleRate <= MAX_HOLD_SECONDS) {
                "The sound's timing jumped by ${abs(gap.frames) / spec.sampleRate} s"
            }
            delay.gap(gap.atDelivered, gap.frames)
        }

        private fun feedSilence(frames: Long) {
            val silence = ByteArray(SILENCE_CHUNK_FRAMES * frameBytes)
            var left = frames
            while (left > 0) {
                val n = min(left, SILENCE_CHUNK_FRAMES.toLong()).toInt()
                put(silence, 0, n * frameBytes)
                left -= n
            }
        }


        /** Why the AAC track failed, if it did: the WAV goes on regardless. */
        var aacFailure: Throwable? = null
            private set

        /**
         * Sound into the WAV, then the AAC track. The WAV first, and a failing encoder dropped, not
         * thrown: the WAV is the copy that outlives the video's sound, and at the end it must get
         * all the sound held back, whatever the encoder did with it.
         */
        private fun put(data: ByteArray, offset: Int, length: Int) {
            wav?.write(data, offset, length)
            val track = aac ?: return
            try {
                track.encode(data, offset, length)
            } catch (t: Throwable) {
                aacFailure = t
                track.release()
                aac = null
            }
        }
    }

    companion object {
        /** Seconds of sound held while waiting for the picture's first frame. */
        private const val MAX_HOLD_SECONDS = 10

        /**
         * How far behind capture the sound goes into the track: longer than a gap takes to be
         * confirmed (two half-second windows, and the one it fell in).
         */
        private const val HOLD_BACK_SECONDS = 2L
        private const val SILENCE_CHUNK_FRAMES = 4096
    }
}

/**
 * The sound's AAC encoder, writing into the shared [AvMuxer]. Fed on the capture thread, with
 * each buffer's time in the file; drained there too.
 */
private class AacTrack(
    private val spec: AudioFormatSpec,
    private val muxer: AvMuxer,
    private val primingFrames: (encoder: String) -> Int,
) {
    private val info = MediaCodec.BufferInfo()
    private var codec: MediaCodec? = null
    private var samplesWritten = 0L
    private var sawOutputEos = false
    private var lastPtsUs = 0L
    /** Frames of the start still to leave out, so the encoder's priming makes up for them; -1 until asked. */
    private var skipFrames = -1L
    /** Frames queued into the encoder: its input's time. */
    private var inputFrames = 0L

    fun start() {
        val format = aacFormat(spec)
        val name = aacEncoderName(format)
        val c = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (t: Throwable) {
            c.release()
            throw t
        }
        codec = c
    }

    /**
     * Encodes [length] bytes of [data] from [offset], the track's next frames. The first
     * `primingFrames` of the track go in only as the encoder's priming does: left out, and the
     * frames after them stamped from 0, so what the encoder puts out plays at the track's times.
     */
    fun encode(data: ByteArray, offset: Int, length: Int) {
        val c = codec ?: return
        val frameBytes = 2 * spec.channels
        var done = 0
        // The priming of the encoder that is really in use, by its own name.
        if (skipFrames < 0) skipFrames = primingFrames(c.name).toLong()
        if (skipFrames > 0) {
            val skip = min(skipFrames * frameBytes, length.toLong()).toInt()
            skipFrames -= skip / frameBytes
            done = skip
        }
        while (done < length) {
            drain(endOfStream = false)
            val index = c.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) continue
            val input = c.getInputBuffer(index) ?: continue
            input.clear()
            val chunk = min(input.remaining() / frameBytes * frameBytes, length - done)
            input.put(data, offset + done, chunk)
            val at = inputFrames * 1_000_000L / spec.sampleRate
            c.queueInputBuffer(index, 0, chunk, at, 0)
            lastPtsUs = at
            inputFrames += chunk / frameBytes
            done += chunk
        }
    }

    /**
     * Lets go of the encoder, without ending its stream if [finish] hasn't: after a failed start,
     * say. Does nothing once released.
     */
    fun release() {
        val c = codec ?: return
        codec = null
        try { c.stop() } catch (_: Throwable) {}
        try { c.release() } catch (_: Throwable) {}
    }

    /**
     * Ends the stream and waits for its last frames to reach the muxer. Returns whether any sound
     * sample reached it (false: the file has no sound track).
     */
    fun finish(): Boolean {
        val c = codec ?: return samplesWritten > 0
        try {
            var queued = false
            val deadline = System.currentTimeMillis() + FINISH_TIMEOUT_MS
            while (!queued && System.currentTimeMillis() < deadline) {
                val index = c.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    c.queueInputBuffer(index, 0, 0, lastPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    queued = true
                } else {
                    drain(endOfStream = false)
                }
            }
            while (!sawOutputEos && System.currentTimeMillis() < deadline) drain(endOfStream = true)
        } finally {
            release()
        }
        return samplesWritten > 0
    }

    /** Moves what the encoder has put out into the muxer, without waiting. */
    fun poll() = drain(endOfStream = false)

    private fun drain(endOfStream: Boolean) {
        val c = codec ?: return
        val timeout = if (endOfStream) TIMEOUT_US else 0L
        while (true) {
            val index = c.dequeueOutputBuffer(info, timeout)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> muxer.setAudioFormat(c.outputFormat)
                index >= 0 -> {
                    val buffer = c.getOutputBuffer(index)
                    if (buffer != null && muxer.writeAudio(buffer, info)) samplesWritten++
                    c.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        sawOutputEos = true
                        return
                    }
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val FINISH_TIMEOUT_MS = 5_000L
    }
}
