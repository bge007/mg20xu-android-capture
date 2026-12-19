package com.bge.yamahaaudio.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs

/** Raised for unrecoverable capture failures, with operator-facing wording. */
class CaptureException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Stereo capture from the USB mixer using the native [AudioRecord] API.
 *
 * 24-bit takes ([AudioFormat.ENCODING_PCM_FLOAT]) so the framework converts
 * the mixer's 24-bit USB stream losslessly; 16-bit captures directly. If a
 * device rejects float capture, [start] falls back to 16-bit and reports it
 * through [activeEncoding].
 */
class AudioCaptureEngine(private val context: Context) {

    interface Listener {
        /** Stereo linear peak level 0..1, emitted ~25 fps. */
        fun onLevel(leftPeak: Float, rightPeak: Float)
        fun onError(message: String)
        /** A new output file was opened: the first take, or a continuation part. */
        fun onFileStarted(file: File) {}
        fun onStopped()
    }

    @Volatile
    private var recording = false
    private var recordThread: Thread? = null

    val isRecording: Boolean get() = recording

    /** Encoding actually in use after [start]: [AudioFormat.ENCODING_PCM_FLOAT] or `_16BIT`. */
    var activeEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
        private set

    /** Starts capturing into [outputFile]. Throws [CaptureException] on init failure. */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested by the UI before start().
    fun start(sampleRate: Int, bitDepth: Int, outputFile: File, listener: Listener) {
        check(!recording) { "Capture already running" }
        require(sampleRate in SUPPORTED_SAMPLE_RATES) {
            "Unsupported sample rate $sampleRate - use one of $SUPPORTED_SAMPLE_RATES"
        }
        require(bitDepth == 16 || bitDepth == 24) { "Bit depth must be 16 or 24, got $bitDepth" }

        AppLog.i(TAG, "start: requested $sampleRate Hz / $bitDepth-bit -> ${outputFile.name}")
        val wantsFloat = bitDepth == 24
        var record = if (wantsFloat) buildRecord(sampleRate, AudioFormat.ENCODING_PCM_FLOAT) else null
        if (record == null) {
            record = buildRecord(sampleRate, AudioFormat.ENCODING_PCM_16BIT)
                ?: throw CaptureException(
                    "Device rejected $sampleRate Hz stereo capture. The MG20XU USB audio class " +
                        "or this Android device does not support that rate; try 48000 or 44100 Hz."
                )
            if (wantsFloat) {
                AppLog.w(TAG, "FLOAT capture rejected; falling back to PCM16")
                listener.onError(
                    "24-bit capture unavailable on this device - recording 16-bit instead."
                )
            }
        }
        activeEncoding = record.second

        val (audioRecord, encoding) = record
        val floatCapture = encoding == AudioFormat.ENCODING_PCM_FLOAT

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            throw CaptureException(
                "AudioRecord failed to initialize. Another app may be holding exclusive " +
                    "access to the USB audio device, or it is unplugged. Close other " +
                    "recorders (e.g. Zoom, DAW) and retry."
            )
        }

        val usbInput = preferUsbDevice(audioRecord)
        if (usbInput == null) {
            AppLog.e(TAG, "No USB input device to route to")
            audioRecord.release()
            throw CaptureException(
                "No USB audio input device found. Check the MG20XU is connected via OTG " +
                    "and recognized (USB control LED lit)."
            )
        }
        AppLog.i(
            TAG,
            "Routed to ${AppLog.describe(usbInput)}; record format " +
                "${audioRecord.sampleRate} Hz ch=${audioRecord.channelCount} " +
                "${AppLog.encodingName(audioRecord.audioFormat)} source=${audioRecord.audioSource} " +
                "buffer=${audioRecord.bufferSizeInFrames} frames"
        )
        // An empty list means the device accepts any rate.
        val nativeRates = usbInput.sampleRates
        if (nativeRates.isNotEmpty() && sampleRate !in nativeRates) {
            listener.onError(
                "The USB input reports ${nativeRates.sorted().joinToString()} Hz; Android will " +
                    "resample to $sampleRate Hz."
            )
        }
        // A 16-bit fallback for a 24-bit request must still write 16-bit PCM:
        // writeShorts() only works on a 16-bit writer.
        val fileBitDepth = if (floatCapture) bitDepth else 16

        recording = true
        recordThread = thread(name = "yamaha-capture") {
            var wav: WavWriter? = null
            var failure: String? = null
            var part = 1
            var lastFlush = System.currentTimeMillis()

            // Flushes the header every few seconds and continues in a new
            // "-partN" file before the 4 GB WAV limit (~58 min at 192k/24-bit).
            fun maintain(writer: WavWriter): WavWriter {
                if (writer.dataBytes >= WavWriter.MAX_DATA_BYTES) {
                    AppLog.i(TAG, "4 GB limit reached; continuing in part ${part + 1}")
                    writer.close()
                    part++
                    val next = File(
                        outputFile.parentFile,
                        "${outputFile.nameWithoutExtension}-part$part.wav"
                    )
                    return WavWriter(next, sampleRate, fileBitDepth).also {
                        wav = it
                        listener.onFileStarted(next)
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastFlush >= HEADER_FLUSH_MS) {
                    lastFlush = now
                    writer.flushHeader()
                }
                return writer
            }

            try {
                wav = WavWriter(outputFile, sampleRate, fileBitDepth)
                listener.onFileStarted(outputFile)
                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw CaptureException("startRecording() did not enter RECORDING state.")
                }
                // Reports which device the framework actually opened (API 24+).
                AppLog.i(TAG, "Recording; routed device: ${audioRecord.routedDevice?.let(AppLog::describe)}")
                // 40 ms of stereo frames.
                val frames = sampleRate / 25
                var lastEmit = 0L
                if (floatCapture) {
                    val floats = FloatArray(frames * 2)
                    while (recording) {
                        val read = audioRecord.read(floats, 0, floats.size, AudioRecord.READ_BLOCKING)
                        when {
                            read > 0 -> {
                                maintain(wav!!).writeFloats(floats, read)
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 40L) {
                                    lastEmit = now
                                    listener.onLevel(peakOfFloats(floats, read, 0), peakOfFloats(floats, read, 1))
                                }
                            }
                            read < 0 -> throw CaptureException(
                                "AudioRecord.read() returned error $read " +
                                    "(device disconnected or buffer overrun)."
                            )
                        }
                    }
                } else {
                    val shorts = ShortArray(frames * 2)
                    while (recording) {
                        val read = audioRecord.read(shorts, 0, shorts.size)
                        when {
                            read > 0 -> {
                                maintain(wav!!).writeShorts(shorts, read)
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 40L) {
                                    lastEmit = now
                                    listener.onLevel(peakOfShorts(shorts, read, 0), peakOfShorts(shorts, read, 1))
                                }
                            }
                            read < 0 -> throw CaptureException(
                                "AudioRecord.read() returned error $read " +
                                    "(device disconnected or buffer overrun)."
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "Capture failed", t)
                failure = (t as? CaptureException)?.message
                    ?: "Capture aborted: ${t.message}"
            } finally {
                AppLog.i(TAG, "Capture stopped; ${wav?.dataBytes ?: 0} bytes in last file")
                runCatching { audioRecord.stop() }
                audioRecord.release()
                runCatching { wav?.close() }
                recording = false
                failure?.let { listener.onError(it) }
                listener.onStopped()
            }
        }
    }

    fun stop() {
        recording = false
        recordThread?.join(2000)
        recordThread = null
    }

    /** Builds an [AudioRecord] for [encoding], or null when unsupported. */
    private fun buildRecord(sampleRate: Int, encoding: Int): Pair<AudioRecord, Int>? {
        val bytesPerFrame = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 8 else 4
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
        if (minBuffer <= 0) {
            AppLog.w(TAG, "getMinBufferSize=$minBuffer for ${AppLog.encodingName(encoding)} $sampleRate Hz")
            return null
        }
        val bufferBytes = maxOf(minBuffer * 2, sampleRate * bytesPerFrame) // >= 1 s of stereo audio
        // UNPROCESSED bypasses device DSP/AGC; fall back to MIC where it is unsupported.
        for (source in listOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)) {
            val record = try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .setEncoding(encoding)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            } catch (e: Exception) {
                AppLog.w(TAG, "AudioRecord build failed: source=$source ${AppLog.encodingName(encoding)} $sampleRate Hz", e)
                continue
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) return record to encoding
            AppLog.w(TAG, "AudioRecord not initialized: source=$source ${AppLog.encodingName(encoding)} $sampleRate Hz")
            record.release()
        }
        return null
    }

    /** Routes AudioRecord to the USB mixer input; returns the chosen device, or null. */
    private fun preferUsbDevice(record: AudioRecord): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbTypes = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY
        )
        val usbInputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type in usbTypes }
        if (usbInputs.isEmpty()) return null
        val yamaha = usbInputs.firstOrNull { info ->
            val name = info.productName?.toString()?.lowercase().orEmpty()
            name.contains("yamaha") || name.contains("steinberg") ||
                name.contains("mg20xu") || name.contains("usb audio")
        }
        val device = yamaha ?: usbInputs.first()
        return device.takeIf { record.setPreferredDevice(it) }
    }

    private fun peakOfFloats(samples: FloatArray, readCount: Int, channel: Int): Float {
        var peak = 0f
        var i = channel
        while (i < readCount) {
            val v = abs(samples[i])
            if (v > peak) peak = v
            i += 2
        }
        return peak.coerceIn(0f, 1f)
    }

    private fun peakOfShorts(samples: ShortArray, readCount: Int, channel: Int): Float {
        var peak = 0
        var i = channel
        while (i < readCount) {
            val v = abs(samples[i].toInt())
            if (v > peak) peak = v
            i += 2
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    companion object {
        /** Sample rates offered for MG20XU capture (44.1 kHz .. 192 kHz). */
        val SUPPORTED_SAMPLE_RATES = listOf(44100, 48000, 88200, 96000, 176400, 192000)

        private const val HEADER_FLUSH_MS = 2000L
        private const val TAG = "Capture"
    }
}
