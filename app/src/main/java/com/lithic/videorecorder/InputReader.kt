package com.lithic.videorecorder

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * One input read as a take reads it: an `AudioRecord` of 16-bit PCM at the spec's rate and
 * channels, from the chosen input, the gain applied in software, clipping counted and the
 * spectrum meter fed, on a thread of its own. A take's [AudioCapture] records what it reads; the
 * screen reads the same way before a take, keeping nothing, for the meter and the clip lights
 * (`MainActivity.refreshMonitor`): one reader for both, so the level shown before Record is the
 * level the take gets. Android's own video recording takes its sound another way, which some USB
 * mics give nothing to.
 *
 * Used in order: [open], [start], [stop], [release]; [release] alone after a failed [open]. Each
 * from any thread, one at a time.
 *
 * @param input the input to read from, null for Android's choice ("Automatic").
 * @param audioSource the `MediaRecorder.AudioSource` ([CaptureSource]).
 * @param threadName the reading thread's name.
 */
class InputReader(
    private val spec: AudioFormatSpec,
    input: AudioDeviceInfo?,
    private val audioSource: Int,
    private val analyzer: SpectrumAnalyzer?,
    initialGainDb: Int,
    private val threadName: String,
) {
    /** Cached linear multiplier so the reading loop never does a pow() per buffer. */
    @Volatile private var gainLinear: Float = Gain.linear(initialGainDb)

    /** Digital input gain in dB; safe to change while reading (the next buffer takes it). */
    @Volatile var gainDb: Int = initialGainDb
        set(value) {
            val clamped = value.coerceIn(Gain.MIN_DB, Gain.MAX_DB)
            field = clamped
            gainLinear = Gain.linear(clamped)
        }

    /**
     * The input to read from (a hint: see [routedInputLabel] for where it really is). Changing it
     * while reading re-routes the running stream.
     */
    @Volatile var preferredInput: AudioDeviceInfo? = input
        set(value) {
            field = value
            try { record?.setPreferredDevice(value) } catch (_: Throwable) {}
        }

    /** Label of the device the sound really comes from, or null when the input isn't open. */
    val routedInputLabel: String?
        get() = record?.routedDevice?.let { InputDevices.optionFor(it).label }

    /**
     * Called (on the main thread) when Android settles or moves the reading onto an input, so
     * [routedInputLabel] is worth reading again; it asks Android for its devices.
     */
    @Volatile var onRoutingChanged: (() -> Unit)? = null
    private val routingListener = AudioRouting.OnRoutingChangedListener { onRoutingChanged?.invoke() }

    /**
     * How the input has clipped so far, in every buffer read: what the clip lights show. Written
     * only by the reading thread, a whole record at a time.
     */
    @Volatile var clips: ClipRecord = ClipRecord.NONE
        private set

    /** What ended the reading by itself, if anything did: read once [stop] has returned. */
    @Volatile var failure: Throwable? = null
        private set

    @Volatile private var reading = false
    // Read on other threads (the routing label on the main thread, say) than the one that opens it.
    @Volatile private var record: AudioRecord? = null
    @Volatile private var worker: Thread? = null
    private var bufferBytes = 0

    /** Opens the input, not yet reading it; throws if it can't. */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before any reading starts.
    fun open() {
        check(record == null) { "opened twice" }
        val channelMask = if (spec.channels >= 2) AndroidAudioFormat.CHANNEL_IN_STEREO else AndroidAudioFormat.CHANNEL_IN_MONO
        val minBuffer = AudioRecord.getMinBufferSize(spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer == AudioRecord.ERROR || minBuffer == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalStateException("Sample rate ${spec.sampleRate} not supported for capture")
        }
        // A second of buffer at least: the input must outlast a stall of the thread that reads it
        // (in a take it also encodes and writes the WAV), or the sound it loses comes out as a gap.
        bufferBytes = maxOf(minBuffer * 2, spec.sampleRate * 2 * spec.channels)
        val ar = AudioRecord(audioSource, spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT, bufferBytes)
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            throw IllegalStateException("AudioRecord failed to initialise")
        }
        preferredInput?.let { ar.setPreferredDevice(it) }
        ar.addOnRoutingChangedListener(routingListener, null)
        record = ar
    }

    /**
     * Starts reading the input [open]ed, on a thread of its own: each buffer, the gain applied,
     * goes to [deliver], with how it clipped, and to the meter. [onFailed] is called on that
     * thread if the reading ends by itself with an error ([failure] says what). Throws if the
     * input won't start: another app holding it, say, which on some Android versions
     * `startRecording` doesn't throw for.
     */
    fun start(
        deliver: (buffer: ByteArray, read: Int, clipped: ClipCount) -> Unit = { _, _, _ -> },
        onFailed: () -> Unit,
    ) {
        val ar = checkNotNull(record) { "started without being opened" }
        analyzer?.reset()
        ar.startRecording()
        // Not recording now means it never will: its reads would return nothing, at once, for ever.
        check(ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The input didn't start: another app may be using it" }
        reading = true
        val loop = CaptureLoop(
            buffer = ByteArray(CaptureLoop.readBytes(spec.sampleRate, spec.channels, bufferBytes)),
            read = { ar.read(it, 0, it.size) },
            deliver = { buffer, read ->
                // Gain first, so the file, the meter and the clip warnings all agree.
                val clipped = Gain.apply(buffer, read, gainLinear)
                if (clipped.any) clips = clips.add(clipped, SystemClock.elapsedRealtime())
                analyzer?.push(buffer, read, spec.channels, spec.sampleRate)
                deliver(buffer, read, clipped)
            },
            clearMeter = { analyzer?.reset() },
            isRecording = { reading },
            isPaused = { false },
        )
        worker = thread(name = threadName) {
            try {
                loop.run()
            } catch (t: Throwable) {
                // A read cut short by [stop] is no failure.
                if (reading) failure = t
            }
            if (failure != null) onFailed()
        }
    }

    /**
     * When the frames were captured, on `CLOCK_MONOTONIC`, into [out]: false if the input says
     * nothing now (some never do).
     */
    fun timestamp(out: AudioTimestamp): Boolean = try {
        record?.getTimestamp(out, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && out.nanoTime > 0
    } catch (_: Throwable) {
        false
    }

    /** Whether [t] is the reading thread. */
    fun runsOn(t: Thread): Boolean = t === worker

    /**
     * Stops reading and waits for the thread to end; the input stays open until [release]. The
     * input is stopped first, which ends a read waiting on it: an input that has stopped giving
     * sound would otherwise hold the thread, and this, for ever.
     */
    fun stop() {
        reading = false
        try { record?.stop() } catch (_: Throwable) {}
        worker?.join()
        worker = null
        analyzer?.reset()
    }

    /** Lets go of the input. Does nothing once let go of. */
    fun release() {
        val ar = record ?: return
        record = null
        ar.removeOnRoutingChangedListener(routingListener)
        ar.release()
    }
}
