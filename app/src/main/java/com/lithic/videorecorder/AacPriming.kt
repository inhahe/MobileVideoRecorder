package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/** The AAC format the sound is encoded in, for [spec]: the track's and the measurement's. */
fun aacFormat(spec: AudioFormatSpec): MediaFormat =
    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, spec.sampleRate, spec.channels).apply {
        setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateKbps * 1000)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_MAX_INPUT_SIZE)
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
    }

/**
 * The encoder for [format]: the one SampleRateSupport probed, so the rate offered and the rate
 * encoded agree. Null if none takes it, or the list can't be read.
 */
fun aacEncoderName(format: MediaFormat): String? = try {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
} catch (_: Throwable) {
    null
}

private const val AAC_MAX_INPUT_SIZE = 1 shl 16

/**
 * [AacPriming]'s measurements on this phone, one per encoder and format, for the whole process.
 * Each format is measured in the background once in each run of the app (an encoder can be
 * updated without Android, and a bad measurement is put right by the next run) and remembered in
 * [Settings] between runs. A take reads what is remembered, at once; it cancels a measurement
 * still under way first ([cancelRunning]), since a phone may run only so many codecs at a time.
 */
object AacPrimingStore {

    private class Measuring {
        val done = CountDownLatch(1)

        @Volatile
        var cancelled = false
    }

    /** Formats measured, or being measured, in this run. */
    private val measuring = ConcurrentHashMap<String, Measuring>()

    /** Starts measuring [spec]'s encoder in the background, unless that was done in this run. */
    fun refresh(settings: Settings, spec: AudioFormatSpec) {
        val key = "${spec.sampleRate}:${spec.channels}:${spec.bitrateKbps}"
        val m = Measuring()
        if (measuring.putIfAbsent(key, m) != null) return
        Thread({
            try {
                val format = aacFormat(spec)
                aacEncoderName(format)?.let { encoder ->
                    AacPriming.measure(encoder, format, spec.sampleRate, spec.channels) { m.cancelled }
                        ?.let { settings.setAacPriming(encoder, spec, it) }
                }
            } finally {
                if (m.cancelled) measuring.remove(key, m) // measured again when next asked
                m.done.countDown()
            }
        }, "aac-priming").start()
    }

    /**
     * Stops the measurements under way, waiting up to [waitMs] for them to let go of their codecs:
     * a take is about to start its own.
     */
    fun cancelRunning(waitMs: Long) {
        val running = measuring.values.filter { it.done.count > 0 }
        running.forEach { it.cancelled = true }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        for (m in running) m.done.await(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
    }

    /** How late [encoder] puts out its sound in [spec], in frames: as remembered, or 0 if not yet measured. */
    fun frames(settings: Settings, spec: AudioFormatSpec, encoder: String): Int = settings.aacPriming(encoder, spec) ?: 0
}

/**
 * How late an AAC encoder's sound comes out. An encoder's first output holds priming, its own
 * frames from before the first input's sound (about 2000 frames at 48 kHz for Android's own
 * encoder), yet is stamped with the first input's time; players don't trim it unless the file
 * says to, and not every player heeds it when it does. So the MP4's sound would play that much after the picture
 * (and the WAV). The delay depends on the encoder, so it is measured on the phone: a click goes
 * through the encoder and back through a decoder, and comes out that much later.
 */
object AacPriming {

    /** Frames measured with. */
    private const val FRAMES = 16_384

    /** Where the click is, in frames: not on a 1024-frame AAC frame's edge. */
    private const val CLICK_AT = 3_001

    /** The most priming believed: more is a measurement gone wrong. */
    private const val MAX_FRAMES = 8_192

    private const val TIMEOUT_US = 10_000L
    private const val DEADLINE_NS = 3_000_000_000L

    /**
     * The frames [encoderName] delays the sound by in [format] ([sampleRate], [channels]), as a
     * player hears it: how many frames to leave out of the encoder's input for its output to be
     * on time. Null if it can't be measured (the codecs failed, or no click came back) or was
     * [cancelled] (asked between codec steps).
     */
    fun measure(encoderName: String, format: MediaFormat, sampleRate: Int, channels: Int, cancelled: () -> Boolean = { false }): Int? = try {
        val pcm = ByteBuffer.allocate(FRAMES * AudioFormatSpec.frameBytes(channels)).order(ByteOrder.LITTLE_ENDIAN)
        for (c in 0 until channels) pcm.putShort(CLICK_AT * AudioFormatSpec.frameBytes(channels) + c * AudioFormatSpec.BYTES_PER_SAMPLE, 30_000)
        val (config, frames) = encode(encoderName, format, pcm.array(), sampleRate, channels, cancelled)
        val peakUs = if (cancelled()) null else decodePeakUs(config, frames, sampleRate, channels, cancelled)
        if (peakUs == null || cancelled()) null
        else {
            val delay = ((peakUs - CLICK_AT * 1_000_000.0 / sampleRate) * sampleRate / 1_000_000.0).roundToInt()
            delay.takeIf { it in 0..MAX_FRAMES }
        }
    } catch (_: Throwable) {
        null
    }

    /** One encoded frame and its time. */
    private class Encoded(val data: ByteArray, val ptsUs: Long)

    /** Encodes [pcm] with [encoderName]; returns its codec config (csd-0) and its frames. */
    private fun encode(
        encoderName: String,
        format: MediaFormat,
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        cancelled: () -> Boolean,
    ): Pair<ByteArray, List<Encoded>> {
        val codec = MediaCodec.createByCodecName(encoderName)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val frameBytes = AudioFormatSpec.frameBytes(channels)
            val info = MediaCodec.BufferInfo()
            val out = ArrayList<Encoded>()
            var config: ByteArray? = null
            var fed = 0
            var inputDone = false
            val deadline = System.nanoTime() + DEADLINE_NS
            while (System.nanoTime() < deadline && !cancelled()) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)!!
                        input.clear()
                        val n = minOf(input.remaining() / frameBytes * frameBytes, pcm.size - fed)
                        val pts = (fed / frameBytes).toLong() * 1_000_000L / sampleRate
                        if (n > 0) {
                            input.put(pcm, fed, n)
                            codec.queueInputBuffer(index, 0, n, pts, 0)
                            fed += n
                        } else {
                            codec.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    codec.outputFormat.getByteBuffer("csd-0")?.let { config = bytesOf(it) }
                } else if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        if (config == null) config = bytesOf(buffer)
                    } else if (info.size > 0) {
                        out.add(Encoded(bytesOf(buffer), info.presentationTimeUs))
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            return (config ?: error("no codec config")) to out
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
        }
    }

    /** Decodes [frames] and returns when the loudest sample plays, in microseconds; null if none came out. */
    private fun decodePeakUs(
        config: ByteArray,
        frames: List<Encoded>,
        sampleRate: Int,
        channels: Int,
        cancelled: () -> Boolean,
    ): Double? {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(config))
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var outChannels = channels
            var outRate = sampleRate
            var next = 0
            var inputDone = false
            var peak = -1
            var peakUs: Double? = null
            val deadline = System.nanoTime() + DEADLINE_NS
            while (System.nanoTime() < deadline && !cancelled()) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)!!
                        input.clear()
                        if (next < frames.size) {
                            val f = frames[next++]
                            input.put(f.data)
                            codec.queueInputBuffer(index, 0, f.data.size, f.ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outChannels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    outRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                } else if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val samples = ShortArray(info.size / 2)
                    buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    val frame = peakFrame(samples, outChannels)
                    if (frame >= 0) {
                        val level = abs(samples[frame * outChannels].toInt())
                        if (level > peak) {
                            peak = level
                            peakUs = info.presentationTimeUs + frame * 1_000_000.0 / outRate
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            return peakUs
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
        }
    }

    /**
     * The frame at which interleaved 16-bit [samples] of [channels] channels peak, by the first
     * channel; -1 if there are none.
     */
    fun peakFrame(samples: ShortArray, channels: Int): Int {
        var best = -1
        var level = -1
        var frame = 0
        while (frame * channels < samples.size) {
            val v = abs(samples[frame * channels].toInt())
            if (v > level) {
                level = v
                best = frame
            }
            frame++
        }
        return best
    }

    private fun bytesOf(buffer: ByteBuffer): ByteArray {
        val bytes = ByteArray(buffer.remaining())
        buffer.duplicate().get(bytes)
        return bytes
    }
}
