package com.bge.yamahaaudio.data

import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** User-selectable clean-up chain applied after a capture finishes. */
data class EffectSettings(
    /** Input gain in dB, -12..+12. */
    val gainDb: Float = 0f,
    /** Removes rumble/stage noise below the cut frequency. */
    val highPassOn: Boolean = true,
    val highPassHz: Float = 80f,
    /** Transparent soft clip above -0.45 dBFS to catch stray peaks. */
    val limiterOn: Boolean = true,
)

/**
 * Offline "clean-up essentials" processor: gain → 2nd-order Butterworth
 * high-pass (80 Hz) → soft limiter. Streams block-by-block from the source
 * WAV to the processed WAV, never holding the whole recording in memory.
 * Depth and sample rate of the output match the input.
 */
class WavProcessor {

    fun process(
        input: File,
        output: File,
        settings: EffectSettings,
        onProgress: (Float) -> Unit,
    ) {
        val header = Wav.readHeader(input)
        require(header.channels == 2) {
            "Processor expects stereo input, got ${header.channels} channel(s)."
        }
        val bytesPerSample = header.bitsPerSample / 8
        val frameBytes = bytesPerSample * 2
        val totalFrames = header.dataBytes / frameBytes
        require(totalFrames > 0) { "Recording contains no audio data." }

        val gain = 10.0.pow(settings.gainDb / 20.0).toFloat()
        val hp = if (settings.highPassOn) {
            HighPassBiquad(settings.highPassHz.toDouble(), header.sampleRate.toDouble())
        } else null
        val limiter = settings.limiterOn

        val writer = WavWriter(output, header.sampleRate, header.bitsPerSample)
        try {
            val floats = FloatArray(BLOCK_FRAMES * 2)
            var framesDone = 0L
            input.inputStream().use { stream ->
                var skipped = 0L
                val skipBuf = ByteArray(8192)
                while (skipped < header.dataOffset) {
                    val n = stream.read(
                        skipBuf, 0, minOf(skipBuf.size.toLong(), header.dataOffset - skipped).toInt()
                    )
                    if (n < 0) throw WavFormatException("WAV file truncated before data chunk.")
                    skipped += n
                }

                val frameBuf = ByteArray(BLOCK_FRAMES * frameBytes)
                while (framesDone < totalFrames) {
                    val frames = minOf(BLOCK_FRAMES.toLong(), totalFrames - framesDone).toInt()
                    readFully(stream, frameBuf, frames * frameBytes)
                    decode(frameBuf, floats, frames, header.bitsPerSample)

                    for (i in 0 until frames) {
                        val l = floats[i * 2] * gain
                        val r = floats[i * 2 + 1] * gain
                        floats[i * 2] = if (hp != null) limiterClip(hp.process(0, l), limiter) else limiterClip(l, limiter)
                        floats[i * 2 + 1] = if (hp != null) limiterClip(hp.process(1, r), limiter) else limiterClip(r, limiter)
                    }
                    writer.writeFloats(floats, frames * 2)
                    framesDone += frames
                    onProgress(framesDone.toFloat() / totalFrames)
                }
            }
            writer.close()
        } catch (t: Throwable) {
            runCatching { writer.close() }
            output.delete()
            throw t
        }
    }

    private fun readFully(stream: java.io.InputStream, buf: ByteArray, count: Int) {
        var done = 0
        while (done < count) {
            val n = stream.read(buf, done, count - done)
            if (n < 0) throw WavFormatException("WAV file truncated inside data chunk.")
            done += n
        }
    }

    private fun decode(buf: ByteArray, out: FloatArray, frames: Int, bits: Int) {
        if (bits == 16) {
            for (i in 0 until frames * 2) {
                val v = (buf[i * 2].toInt() and 0xFF) or ((buf[i * 2 + 1].toInt() and 0xFF) shl 8)
                out[i] = v.toShort().toInt() / 32768f
            }
        } else {
            for (i in 0 until frames * 2) {
                val o = i * 3
                val v = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8) or
                    ((buf[o + 2].toInt() and 0xFF) shl 16)
                out[i] = (v shl 8) / (1L shl 31).toFloat()
            }
        }
    }

    /** Transparent below [THRESHOLD]; tanh soft-knee above it. */
    private fun limiterClip(x: Float, enabled: Boolean): Float {
        if (!enabled) return x
        if (x > THRESHOLD) return THRESHOLD + (1f - THRESHOLD) * tanh((x - THRESHOLD) / (1f - THRESHOLD))
        if (x < -THRESHOLD) return -THRESHOLD - (1f - THRESHOLD) * tanh((-x - THRESHOLD) / (1f - THRESHOLD))
        return x
    }

    /**
     * 2nd-order Butterworth high-pass biquad (Q = 1/√2), one state set per
     * channel, double-precision coefficients and state for stability at the
     * very low normalised cutoff (80 Hz / 192 kHz ≈ 0.00042).
     */
    private class HighPassBiquad(f0: Double, fs: Double) {
        private val w0 = 2.0 * PI * f0 / fs
        private val cosW = cos(w0)
        private val sinW = sin(w0)
        private val alpha = sinW / (2.0 * Q)

        private val a0 = 1.0 + alpha
        private val b0 = ((1.0 + cosW) / 2.0) / a0
        private val b1 = (-(1.0 + cosW)) / a0
        private val b2 = ((1.0 + cosW) / 2.0) / a0
        private val a1 = (-2.0 * cosW) / a0
        private val a2 = (1.0 - alpha) / a0

        // Direct Form I state: x[n-1], x[n-2], y[n-1], y[n-2] per channel.
        private val x1 = DoubleArray(2)
        private val x2 = DoubleArray(2)
        private val y1 = DoubleArray(2)
        private val y2 = DoubleArray(2)

        fun process(channel: Int, x: Float): Float {
            val xn = x.toDouble()
            val yn = b0 * xn + b1 * x1[channel] + b2 * x2[channel] -
                a1 * y1[channel] - a2 * y2[channel]
            x2[channel] = x1[channel]
            x1[channel] = xn
            y2[channel] = y1[channel]
            y1[channel] = yn
            return yn.toFloat()
        }

        private companion object {
            const val Q = 0.7071067811865476 // Butterworth
        }
    }

    private companion object {
        /** ~64 kB of stereo 16-bit source per block, aligned to whole frames. */
        const val BLOCK_FRAMES = 16384
        const val THRESHOLD = 0.95f
    }
}
