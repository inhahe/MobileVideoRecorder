package com.lithic.videorecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 * [AacPriming]'s measurements on this phone, one per encoder and format. Each is measured in the
 * background once in each run of the app, so an update to the encoder (which can come without one
 * to Android) or a bad measurement is put right by the next run, and remembered between runs, so a
 * take starts at once with the last value. Thread-safe.
 */
class AacPrimingStore(private val settings: Settings) {
    private val lock = Object()
    /** Formats measured, or being measured, in this run. */
    private val started = HashSet<String>()
    private val running = HashSet<String>()

    /** Starts measuring [spec]'s encoder in the background, unless that was done in this run. */
    fun refresh(spec: AudioFormatSpec) {
        val key = key(spec)
        synchronized(lock) {
            if (!started.add(key)) return
            running.add(key)
        }
        Thread({
            try {
                val format = aacFormat(spec)
                aacEncoderName(format)?.let { encoder ->
                    AacPriming.measure(encoder, format, spec.sampleRate, spec.channels)?.let { settings.setAacPriming(encoder, spec, it) }
                }
            } finally {
                synchronized(lock) {
                    running.remove(key)
                    lock.notifyAll()
                }
            }
        }, "aac-priming").start()
    }

    /**
     * The priming for [spec], in frames: waits up to [waitMs] for a measurement under way, then
     * takes the one remembered; 0 if there is none (as if there were no priming).
     */
    fun frames(spec: AudioFormatSpec, waitMs: Long): Int {
        val key = key(spec)
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + waitMs
            while (key in running) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
        }
        val encoder = aacEncoderName(aacFormat(spec)) ?: return 0
        return settings.aacPriming(encoder, spec) ?: 0
    }

    private fun key(spec: AudioFormatSpec) = "${spec.sampleRate}:${spec.channels}:${spec.bitrateKbps}"
}

/**
 * How late an AAC encoder's sound comes out. An encoder's first output holds priming, its own
 * frames from before the first input's sound (about 2000 frames at 48 kHz for Android's own
 * encoder), yet is stamped with the first input's time; players don't trim it unless the file
 * says to, which MediaMuxer can't. So the MP4's sound would play that much after the picture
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
    private const val DEADLINE_MS = 3_000L

    /**
     * The frames [encoderName] delays the sound by in [format] ([sampleRate], [channels]), as a
     * player hears it: how many frames to leave out of the encoder's input for its output to be
     * on time. Null if it can't be measured (the codecs failed, or no click came back).
     */
    fun measure(encoderName: String, format: MediaFormat, sampleRate: Int, channels: Int): Int? = try {
        val pcm = ByteBuffer.allocate(FRAMES * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (c in 0 until channels) pcm.putShort((CLICK_AT * channels + c) * 2, 30_000)
        val (config, frames) = encode(encoderName, format, pcm.array(), sampleRate, channels)
        val peakUs = decodePeakUs(config, frames, sampleRate, channels)
        if (peakUs == null) null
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
    ): Pair<ByteArray, List<Encoded>> {
        val codec = MediaCodec.createByCodecName(encoderName)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val frameBytes = 2 * channels
            val info = MediaCodec.BufferInfo()
            val out = ArrayList<Encoded>()
            var config: ByteArray? = null
            var fed = 0
            var inputDone = false
            val deadline = System.currentTimeMillis() + DEADLINE_MS
            while (System.currentTimeMillis() < deadline) {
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
    private fun decodePeakUs(config: ByteArray, frames: List<Encoded>, sampleRate: Int, channels: Int): Double? {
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
            val deadline = System.currentTimeMillis() + DEADLINE_MS
            while (System.currentTimeMillis() < deadline) {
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
