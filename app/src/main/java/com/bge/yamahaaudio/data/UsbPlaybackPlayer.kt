package com.bge.yamahaaudio.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import kotlin.concurrent.thread

/**
 * Plays a PCM WAV file through the MG20XU's USB playback path (2-out), e.g. a
 * backing track through the mixer's PA while recording the live take.
 *
 * 16-bit files stream directly; 24-bit files are converted to float for
 * [AudioTrack] (float output is supported since API 21, avoiding the
 * API-31-only 24-bit-packed output encoding).
 */
class UsbPlaybackPlayer(context: Context) {

    interface Listener {
        fun onStateChanged(playing: Boolean, label: String?)
        fun onError(message: String)
    }

    private val appContext = context.applicationContext

    @Volatile
    private var running = false
    private var playThread: Thread? = null

    val isPlaying: Boolean get() = running

    fun start(uri: Uri, label: String, listener: Listener) {
        check(!running) { "Playback already running" }
        running = true
        playThread = thread(name = "yamaha-playback") {
            var track: AudioTrack? = null
            var failure: String? = null
            try {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    // A zero/unknown size (e.g. an interrupted capture) streams to the end of file.
                    val header = Wav.readHeader(stream).let {
                        if (it.dataBytes <= 0) it.copy(dataBytes = Long.MAX_VALUE) else it
                    }

                    AppLog.i(
                        TAG,
                        "Playing '$label': ${header.sampleRate} Hz ${header.channels}ch " +
                            "${header.bitsPerSample}-bit, ${header.dataBytes} bytes"
                    )
                    val encoding = if (header.bitsPerSample == 16) {
                        AudioFormat.ENCODING_PCM_16BIT
                    } else {
                        AudioFormat.ENCODING_PCM_FLOAT
                    }
                    val outFormat = AudioFormat.Builder()
                        .setSampleRate(header.sampleRate)
                        .setChannelMask(
                            if (header.channels == 1) AudioFormat.CHANNEL_OUT_MONO
                            else AudioFormat.CHANNEL_OUT_STEREO
                        )
                        .setEncoding(encoding)
                        .build()
                    val minBuffer = AudioTrack.getMinBufferSize(
                        header.sampleRate,
                        if (header.channels == 1) AudioFormat.CHANNEL_OUT_MONO
                        else AudioFormat.CHANNEL_OUT_STEREO,
                        encoding
                    )
                    if (minBuffer <= 0) {
                        throw CaptureException(
                            "Device rejected playback at ${header.sampleRate} Hz."
                        )
                    }
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(outFormat)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(minBuffer * 2)
                        .build()
                    routeToUsbOutput(track)
                    AppLog.i(TAG, "Output routed to ${track.routedDevice?.let(AppLog::describe)}")

                    track.play()
                    listener.onStateChanged(playing = true, label = label)

                    // 100 ms of frames per chunk.
                    val bytesPerFrame = if (header.bitsPerSample == 16) 2 else 4
                    val framesPerChunk = header.sampleRate / 10
                    if (header.bitsPerSample == 16) {
                        val written = streamPcm(
                            stream, header, bytesPerFrame * header.channels,
                            framesPerChunk
                        ) { buf, count -> checkWrite(track.write(buf, 0, count)) }
                        drain(track, written)
                    } else {
                        val written = streamPcm(
                            stream, header, 3 * header.channels, framesPerChunk
                        ) { buf, count ->
                            val floats = FloatArray(count / 3)
                            decode24ToFloat(count / 3, buf, floats)
                            checkWrite(track.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING))
                        }
                        drain(track, written)
                    }
                } ?: throw CaptureException("Cannot open the selected file.")
            } catch (t: Throwable) {
                AppLog.e(TAG, "Playback failed", t)
                failure = (t as? WavFormatException)?.message
                    ?: (t as? CaptureException)?.message
                    ?: "Playback failed: ${t.message}"
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
                running = false
                failure?.let { listener.onError(it) }
                listener.onStateChanged(playing = false, label = null)
            }
        }
    }

    fun stop() {
        running = false
        playThread?.join(2000)
        playThread = null
    }

    /**
     * Reads PCM frames until EOF or [stop], handing each chunk to [sink].
     * Chunk sizes are frame-aligned to [frameBytes]. Returns frames handed to
     * the track.
     */
    private inline fun streamPcm(
        stream: java.io.InputStream,
        header: WavHeader,
        frameBytes: Int,
        framesPerChunk: Int,
        sink: (ByteArray, Int) -> Unit,
    ): Long {
        var remaining = header.dataBytes - (header.dataBytes % frameBytes)
        val buf = ByteArray(framesPerChunk * frameBytes)
        var framesWritten = 0L
        while (running && remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            var done = 0
            while (done < want && running) {
                val n = stream.read(buf, done, want - done)
                if (n < 0) return framesWritten
                done += n
            }
            sink(buf, want)
            framesWritten += want / frameBytes
            remaining -= want
        }
        return framesWritten
    }

    /** AudioTrack.write() reports a lost output (e.g. USB unplugged) as a negative code. */
    private fun checkWrite(result: Int) {
        if (result < 0) {
            throw CaptureException("Playback output lost (error $result) - is the mixer still connected?")
        }
    }

    /**
     * Waits until the buffered audio has played out (or [stop] was called).
     * Gives up if the playback head stops moving, e.g. when the output disappears.
     */
    private fun drain(track: AudioTrack, framesWritten: Long) {
        var lastHead = -1
        var stalledMs = 0L
        while (running && track.playState == AudioTrack.PLAYSTATE_PLAYING &&
            track.playbackHeadPosition.toLong() < framesWritten
        ) {
            Thread.sleep(50)
            val head = track.playbackHeadPosition
            stalledMs = if (head == lastHead) stalledMs + 50 else 0
            if (stalledMs >= 2000) {
                AppLog.w(TAG, "Playback head stalled at $head of $framesWritten frames")
                return
            }
            lastHead = head
        }
    }

    private fun decode24ToFloat(sampleCount: Int, buf: ByteArray, out: FloatArray) {
        for (i in 0 until sampleCount) {
            val o = i * 3
            val v = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8) or
                ((buf[o + 2].toInt() and 0xFF) shl 16)
            out[i] = (v shl 8) / (1L shl 31).toFloat()
        }
    }

    private companion object {
        const val TAG = "Playback"
    }

    /** Prefer the Yamaha/Steinberg USB output; fall back to any USB output. */
    private fun routeToUsbOutput(track: AudioTrack) {
        val audioManager =
            appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbTypes = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY
        )
        val usbOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in usbTypes }
        if (usbOutputs.isEmpty()) return // falls back to the default output
        val yamaha = usbOutputs.firstOrNull { info ->
            val name = info.productName?.toString()?.lowercase().orEmpty()
            name.contains("yamaha") || name.contains("steinberg") ||
                name.contains("mg20xu") || name.contains("usb audio")
        }
        track.setPreferredDevice(yamaha ?: usbOutputs.first())
    }
}
