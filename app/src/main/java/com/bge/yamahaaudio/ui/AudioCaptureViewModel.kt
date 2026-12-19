package com.bge.yamahaaudio.ui

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bge.yamahaaudio.data.AppLog
import com.bge.yamahaaudio.data.AudioCaptureEngine
import com.bge.yamahaaudio.data.CaptureException
import com.bge.yamahaaudio.data.CaptureService
import com.bge.yamahaaudio.data.EffectSettings
import com.bge.yamahaaudio.data.MediaRoute
import com.bge.yamahaaudio.data.UsbAudioDeviceDetector
import com.bge.yamahaaudio.data.UsbPlaybackPlayer
import com.bge.yamahaaudio.data.Wav
import com.bge.yamahaaudio.data.WavProcessor
import com.bge.yamahaaudio.data.RecordingStorage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What the app is set up to do with the mixer; chosen on the main screen. */
enum class AppMode(val label: String) {
    /** Capture the mixer's stereo bus to WAV. */
    RECORD("Record"),
    /** Send audio (backing tracks, saved takes, other apps) to the mixer. */
    PLAY("Play"),
    /** Play to the mixer while recording from it, e.g. overdubs. */
    BOTH("Record + Play"),
}

/** One saved take in the recordings list. */
data class RecordingItem(
    val path: String,
    val name: String,
    val bytes: Long,
    /** Length in seconds from the WAV header; null if the file is unreadable. */
    val seconds: Double?,
)

data class CaptureUiState(
    val mode: AppMode = AppMode.RECORD,
    val hasUsbHostFeature: Boolean = true,
    val micPermissionGranted: Boolean = false,
    val mixerDetected: Boolean = false,
    val mixerLabel: String? = null,
    val sampleRate: Int = 48000,
    val bitDepth: Int = 16,
    val isRecording: Boolean = false,
    val leftPeak: Float = 0f,
    val rightPeak: Float = 0f,
    val message: String? = null,
    val lastSavedFile: String? = null,
    val processing: Boolean = false,
    val processProgress: Float = 0f,
    val processedFile: String? = null,
    val isPlaying: Boolean = false,
    val playbackLabel: String? = null,
    val logBytes: Long = 0L,
    /** Folder new takes are saved to, shown in the UI. */
    val saveDir: String = "",
    val recordings: List<RecordingItem> = emptyList(),
    /** Where Android sends other apps' media (YouTube Music etc.); null until first poll. */
    val mediaRoute: MediaRoute? = null,
)

class AudioCaptureViewModel(app: Application) : AndroidViewModel(app),
    AudioCaptureEngine.Listener,
    UsbPlaybackPlayer.Listener {

    private val detector = UsbAudioDeviceDetector(app)
    private val engine = AudioCaptureEngine(app)
    private val processor = WavProcessor()
    private val player = UsbPlaybackPlayer(app)

    private val _state = MutableStateFlow(CaptureUiState())
    val state: StateFlow<CaptureUiState> = _state.asStateFlow()

    @Volatile
    private var outputFile: File? = null

    /** Every file of the current take (continuation parts included), indexed on stop. */
    private val takeFiles = java.util.concurrent.CopyOnWriteArrayList<File>()

    private val prefs = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)

    init {
        val saved = prefs.getString(KEY_MODE, null)
        _state.update { it.copy(mode = AppMode.entries.firstOrNull { m -> m.name == saved } ?: AppMode.RECORD) }
        refreshRecordings()
        viewModelScope.launch {
            while (isActive) {
                refreshDevice()
                delay(1000)
            }
        }
    }

    fun refreshDevice() {
        val pm = getApplication<Application>().packageManager
        val device = detector.findMixer()
        val label = device?.let(detector::describe)
        if (label != _state.value.mixerLabel) {
            if (label != null) {
                AppLog.i("USB", "Mixer attached: $label")
                AppLog.i("USB", AppLog.snapshot())
            } else {
                AppLog.w("USB", "Mixer detached (was ${_state.value.mixerLabel})")
            }
        }
        val route = MediaRoute.current(getApplication())
        val previous = _state.value.mediaRoute
        if (route.label != previous?.label || route.musicActive != previous.musicActive) {
            AppLog.i(
                "Route",
                "Media -> ${route.label}" + (if (route.confirmed) "" else " (inferred)") +
                    "; playing=${route.musicActive}"
            )
        }
        _state.update { s ->
            s.copy(
                mediaRoute = route,
                logBytes = AppLog.sizeBytes(),
                saveDir = RecordingStorage.directory(getApplication()).absolutePath,
                hasUsbHostFeature = pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST),
                micPermissionGranted = pm.checkPermission(
                    android.Manifest.permission.RECORD_AUDIO,
                    getApplication<Application>().packageName
                ) == PackageManager.PERMISSION_GRANTED,
                mixerDetected = device != null,
                mixerLabel = label
            )
        }
    }

    /**
     * Switches mode; ignored mid-take. Leaving a playing mode for Record stops
     * playback so the mixer only carries the live signal.
     */
    fun setMode(mode: AppMode) {
        if (engine.isRecording || mode == _state.value.mode) return
        if (mode == AppMode.RECORD && player.isPlaying) player.stop()
        prefs.edit().putString(KEY_MODE, mode.name).apply()
        AppLog.i("App", "Mode -> ${mode.name}")
        _state.update { it.copy(mode = mode, message = null) }
    }

    fun setSampleRate(rate: Int) {
        check(!engine.isRecording) { "Stop recording before changing sample rate." }
        require(rate in AudioCaptureEngine.SUPPORTED_SAMPLE_RATES)
        _state.update { it.copy(sampleRate = rate, message = null) }
    }

    fun setBitDepth(depth: Int) {
        check(!engine.isRecording) { "Stop recording before changing bit depth." }
        require(depth == 16 || depth == 24)
        _state.update { it.copy(bitDepth = depth, message = null) }
    }

    /** Bundles the diagnostics logs into a zip for the share sheet; null on failure. */
    fun exportLogs(): File? = try {
        AppLog.exportZip()
    } catch (e: Exception) {
        AppLog.e("App", "Log export failed", e)
        _state.update { it.copy(message = "Could not export logs: ${e.message}") }
        null
    }

    fun clearLogs() {
        AppLog.clear()
        _state.update { it.copy(logBytes = AppLog.sizeBytes()) }
    }

    /** Clears [CaptureUiState.message] once the UI has shown it. */
    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun toggleRecording() {
        if (engine.isRecording) {
            engine.stop()
            return
        }
        val s = _state.value
        when {
            !s.micPermissionGranted ->
                _state.update { it.copy(message = "Grant the microphone permission first.") }
            !s.mixerDetected ->
                _state.update { it.copy(message = "No Yamaha/Steinberg USB mixer detected.") }
            else -> {
                val app = getApplication<Application>()
                val dir = RecordingStorage.directory(app)
                if (!RecordingStorage.isShared(app, dir)) {
                    AppLog.w("Storage", "Shared Recordings folder unavailable; saving to $dir")
                }
                val target = File(dir, RecordingStorage.newTakeName(s.sampleRate, s.bitDepth))
                takeFiles.clear()
                // Set state before start(): the capture thread can fail and call
                // onStopped() before start() returns, which must not be overwritten.
                outputFile = target
                _state.update {
                    it.copy(
                        isRecording = true,
                        message = null,
                        leftPeak = 0f,
                        rightPeak = 0f,
                        processedFile = null
                    )
                }
                // Started before the engine, while the app is certainly in the foreground.
                CaptureService.start(app, target.name)
                try {
                    engine.start(s.sampleRate, s.bitDepth, target, this)
                } catch (e: CaptureException) {
                    AppLog.e("Capture", "Start failed: ${e.message}")
                    CaptureService.stop(app)
                    outputFile = null
                    _state.update { it.copy(isRecording = false, message = e.message) }
                    return
                }
            }
        }
    }

    /** Applies the clean-up chain to the last capture on a background thread. */
    fun processRecording(settings: EffectSettings) {
        val source = _state.value.lastSavedFile ?: return
        if (_state.value.processing) return
        val sourceFile = File(source)
        if (!sourceFile.exists()) {
            _state.update { it.copy(message = "Recording file is missing: ${sourceFile.name}") }
            return
        }
        val target = File(
            sourceFile.parentFile,
            sourceFile.nameWithoutExtension + "-processed.wav"
        )
        _state.update {
            it.copy(processing = true, processProgress = 0f, processedFile = null, message = null)
        }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                processor.process(sourceFile, target, settings) { progress ->
                    _state.update { it.copy(processProgress = progress) }
                }
                RecordingStorage.publish(getApplication(), listOf(target))
                refreshRecordings()
                _state.update {
                    it.copy(processing = false, processProgress = 1f, processedFile = target.absolutePath)
                }
            } catch (e: Exception) {
                AppLog.e("Effects", "Processing failed", e)
                _state.update {
                    it.copy(
                        processing = false,
                        message = "Processing failed: ${e.message}"
                    )
                }
            }
        }
    }

    /** Plays the picked audio file through the mixer's USB output. */
    fun startPlayback(uri: Uri, label: String) {
        if (player.isPlaying) return
        try {
            player.start(uri, label, this)
        } catch (e: IllegalStateException) {
            _state.update { it.copy(message = "Playback failed: ${e.message}") }
        }
    }

    /** Plays a saved take (through the mixer when connected, else the phone's output). */
    fun playRecording(item: RecordingItem) {
        if (player.isPlaying) player.stop()
        startPlayback(Uri.fromFile(File(item.path)), item.name)
    }

    /** Permanently deletes a saved take (stopping it first if it is playing). */
    fun deleteRecording(item: RecordingItem) {
        if (_state.value.isRecording || _state.value.processing) return
        if (player.isPlaying && _state.value.playbackLabel == item.name) player.stop()
        val file = File(item.path)
        if (RecordingStorage.delete(getApplication(), file)) {
            AppLog.i("Storage", "Deleted $file")
            _state.update {
                it.copy(
                    recordings = it.recordings - item,
                    lastSavedFile = it.lastSavedFile.takeUnless { p -> p == item.path },
                    processedFile = it.processedFile.takeUnless { p -> p == item.path },
                    message = "Deleted ${item.name}"
                )
            }
        } else {
            AppLog.w("Storage", "Delete failed: $file")
            _state.update { it.copy(message = "Could not delete ${item.name}") }
        }
        refreshRecordings()
    }

    /** Re-reads the recordings list off the main thread. */
    fun refreshRecordings() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = RecordingStorage.list(getApplication()).map { file ->
                val seconds = runCatching {
                    val h = Wav.readHeader(file)
                    h.dataBytes.toDouble() / (h.sampleRate.toLong() * h.channels * h.bitsPerSample / 8)
                }.getOrNull()
                RecordingItem(file.absolutePath, file.name, file.length(), seconds)
            }
            _state.update { it.copy(recordings = items) }
        }
    }

    fun stopPlayback() {
        player.stop()
    }

    // --- AudioCaptureEngine.Listener (capture thread) ---

    override fun onLevel(leftPeak: Float, rightPeak: Float) {
        _state.update { it.copy(leftPeak = leftPeak, rightPeak = rightPeak) }
    }

    override fun onError(message: String) {
        AppLog.w("UI", "Shown to user: $message")
        _state.update { it.copy(message = message) }
    }

    override fun onFileStarted(file: File) {
        AppLog.i("Storage", "Writing $file")
        outputFile = file
        takeFiles.add(file)
    }

    override fun onStopped() {
        CaptureService.stop(getApplication())
        // Drop a header-only file left by a take that failed before any audio.
        takeFiles.filter { it.length() <= 44L }.forEach { it.delete() }
        RecordingStorage.publish(getApplication(), takeFiles.toList())
        _state.update {
            it.copy(
                isRecording = false,
                leftPeak = 0f,
                rightPeak = 0f,
                // Keep the previous take if this one produced no audio (44-byte header only).
                lastSavedFile = outputFile?.takeIf { f -> f.length() > 44L }?.absolutePath
                    ?: it.lastSavedFile
            )
        }
        refreshRecordings()
    }

    // --- UsbPlaybackPlayer.Listener (playback thread) ---

    override fun onStateChanged(playing: Boolean, label: String?) {
        _state.update { it.copy(isPlaying = playing, playbackLabel = label) }
    }

    override fun onCleared() {
        engine.stop()
        player.stop()
    }

    private companion object {
        const val KEY_MODE = "mode"
    }
}
