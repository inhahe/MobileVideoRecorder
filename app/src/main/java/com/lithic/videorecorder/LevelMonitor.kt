package com.lithic.videorecorder

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * The sound before a take: the chosen input, read as the take would read it (rate, channels,
 * processing, gain), into the meter and the clip lights, so the gain can be set before Record and
 * the right microphone seen to be in use. Nothing is kept. It runs on a thread of its own and is
 * stopped before the take's own capture starts: some inputs take one reader at a time.
 *
 * @param input the input to listen to, null for Android's choice ("Automatic").
 * @param audioSource the `MediaRecorder.AudioSource` ([CaptureSource]).
 */
class LevelMonitor(
    private val spec: AudioFormatSpec,
    private val input: AudioDeviceInfo?,
    private val audioSource: Int,
    private val analyzer: SpectrumAnalyzer,
    initialGainDb: Int,
) {
    @Volatile private var gainLinear: Float = Gain.linear(initialGainDb)

    /** The gain the take would apply, in dB: the meter and the lights show the sound after it. */
    @Volatile var gainDb: Int = initialGainDb
        set(value) {
            val clamped = value.coerceIn(Gain.MIN_DB, Gain.MAX_DB)
            field = clamped
            gainLinear = Gain.linear(clamped)
        }

    /** How the sound has clipped since listening began. Written only by the listening thread. */
    @Volatile var clips: ClipRecord = ClipRecord.NONE
        private set

    /** Called (on the main thread) when Android settles or moves the listening onto an input. */
    @Volatile var onRoutingChanged: (() -> Unit)? = null
    private val routingListener = AudioRouting.OnRoutingChangedListener { onRoutingChanged?.invoke() }

    @Volatile private var listening = false
    private var worker: Thread? = null
    private var audioRecord: AudioRecord? = null

    /** Label of the device the sound really comes from, or null when not listening. */
    val routedInputLabel: String?
        get() = audioRecord?.routedDevice?.let { InputDevices.optionFor(it).label }

    /** Starts listening. Returns false if the input can't be opened (or the permission is missing). */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller.
    fun start(): Boolean {
        val channelMask = if (spec.channels >= 2) AndroidAudioFormat.CHANNEL_IN_STEREO else AndroidAudioFormat.CHANNEL_IN_MONO
        val minBuffer = AudioRecord.getMinBufferSize(spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return false
        val bufferSize = minBuffer * 2
        val ar = try {
            AudioRecord(audioSource, spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT, bufferSize)
        } catch (_: RuntimeException) {
            return false
        }
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            return false
        }
        input?.let { ar.setPreferredDevice(it) }
        ar.addOnRoutingChangedListener(routingListener, null)
        try {
            ar.startRecording()
        } catch (_: RuntimeException) {
            ar.removeOnRoutingChangedListener(routingListener)
            ar.release()
            return false
        }
        audioRecord = ar
        analyzer.reset()
        listening = true
        val loop = CaptureLoop(
            buffer = ByteArray(CaptureLoop.readBytes(spec.sampleRate, spec.channels, bufferSize)),
            read = { ar.read(it, 0, it.size) },
            deliver = { buffer, read ->
                val clipped = Gain.apply(buffer, read, gainLinear)
                if (clipped.any) clips = clips.add(clipped, SystemClock.elapsedRealtime())
                analyzer.push(buffer, read, spec.channels, spec.sampleRate)
            },
            clearMeter = { analyzer.reset() },
            isRecording = { listening },
            isPaused = { false },
        )
        worker = thread(name = "level-monitor") {
            try {
                loop.run()
            } catch (_: Throwable) {
                // The input went away or failed: the meter just goes still.
            }
        }
        return true
    }

    /** Stops listening and lets go of the input; returns once it has. */
    fun stop() {
        listening = false
        worker?.join()
        worker = null
        audioRecord?.let { ar ->
            ar.removeOnRoutingChangedListener(routingListener)
            try { ar.stop() } catch (_: Throwable) {}
            ar.release()
        }
        audioRecord = null
        analyzer.reset()
    }
}
