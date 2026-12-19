package com.bge.yamahaaudio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bge.yamahaaudio.data.AudioCaptureEngine
import com.bge.yamahaaudio.data.EffectSettings
import com.bge.yamahaaudio.data.MediaRoute
import com.bge.yamahaaudio.data.AppLog
import com.bge.yamahaaudio.data.RecordingStorage
import com.bge.yamahaaudio.ui.AppMode
import com.bge.yamahaaudio.ui.AudioCaptureViewModel
import com.bge.yamahaaudio.ui.CaptureUiState
import com.bge.yamahaaudio.ui.RecordingItem
import kotlin.math.ln
import kotlin.math.max
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.os.Build
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: AudioCaptureViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { YamahaAudioTheme { CaptureScreen(viewModel) } }
    }
}

private val YamahaBlue = Color(0xFF1E88E5)
private val YamahaRed = Color(0xFFE53935)

@Composable
private fun YamahaAudioTheme(content: @Composable () -> Unit) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (dark) {
            darkColorScheme(primary = YamahaBlue)
        } else {
            lightColorScheme(primary = YamahaBlue, secondary = YamahaRed)
        },
        content = content
    )
}

@Composable
private fun CaptureScreen(vm: AudioCaptureViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        vm.refreshDevice()
        if (!granted) {
            scope.launch {
                snackbarHostState.showSnackbar("Microphone permission required to capture USB audio.")
            }
        }
    }

    // Startup asks for everything missing in one sequence (separate launches can drop
    // a dialog): the mic, the "Recording" notification on Android 13+, and on
    // Android 10 and older the storage access the shared Recordings folder needs.
    val startupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        vm.refreshDevice()
        if (results[Manifest.permission.RECORD_AUDIO] == false) {
            scope.launch {
                snackbarHostState.showSnackbar("Microphone permission required to capture USB audio.")
            }
        }
    }
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        vm.refreshDevice()
        val wanted = buildList {
            if (!vm.state.value.micPermissionGranted) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (RecordingStorage.needsStoragePermission(context)) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (wanted.isNotEmpty()) startupLauncher.launch(wanted.toTypedArray())
    }

    // Keep the display on during a take so the phone does not lock mid-performance.
    val view = LocalView.current
    androidx.compose.runtime.DisposableEffect(state.isRecording) {
        view.keepScreenOn = state.isRecording
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    "MG20XU Stereo Capture",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                ModeSelector(state, vm::setMode)
                StatusCard(state) { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                val records = state.mode != AppMode.PLAY
                val plays = state.mode != AppMode.RECORD
                if (state.mode == AppMode.BOTH) BothModeNote(state.sampleRate)
                if (plays) PlaybackCard(vm, state.mode)
                if (records) {
                    SampleRateSelector(
                        selected = state.sampleRate,
                        enabled = !state.isRecording,
                        onSelect = vm::setSampleRate
                    )
                    BitDepthSelector(
                        selected = state.bitDepth,
                        enabled = !state.isRecording,
                        onSelect = vm::setBitDepth
                    )
                    LevelMeter(state.leftPeak, state.rightPeak)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = vm::toggleRecording,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (state.isRecording) YamahaRed else YamahaBlue
                            )
                        ) {
                            Text(if (state.isRecording) "Stop" else "Record", fontSize = 18.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            state.lastSavedFile?.substringAfterLast('/') ?: "No recording yet",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    EffectsCard(
                        state = state,
                        onProcess = vm::processRecording
                    )
                }
                RecordingsCard(state, vm)
                DiagnosticsCard(state, vm)
                Text(
                    "Saved to: ${state.saveDir.removePrefix("/storage/emulated/0/")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SnackbarHost(hostState = snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
        }
}

@Composable
private fun StatusCard(state: CaptureUiState, onRequestPermission: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusRow(
                ok = state.hasUsbHostFeature,
                label = if (state.hasUsbHostFeature) "USB host (OTG) available" else "This device has no USB host - OTG capture impossible"
            )
            if (state.mixerDetected) {
                StatusRow(ok = true, label = state.mixerLabel ?: "USB mixer connected")
            } else {
                StatusRow(ok = false, label = "Connect the Yamaha MG20XU via USB OTG")
            }
            state.mediaRoute?.takeIf { state.mode != AppMode.RECORD }?.let { route ->
                // Other apps' audio (YouTube Music etc.) is routed by Android, not this app.
                val playing = if (route.musicActive) " · playing" else ""
                val inferred = if (route.confirmed) "" else " (probably)"
                val context = LocalContext.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        StatusRow(
                            ok = route.toUsb,
                            label = "Phone audio → ${route.label}$inferred$playing"
                        )
                    }
                    TextButton(onClick = {
                        val opened = MediaRoute.openOutputPicker(context)
                        AppLog.i("Route", "User opened $opened (route was ${route.label})")
                    }) {
                        Text("Change…")
                    }
                }
                if (state.mixerDetected && !route.toUsb) {
                    Text(
                        "Media is not going to the mixer. Tap Change… and pick the USB device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (state.mode == AppMode.PLAY) {
                // Playing needs no microphone permission.
            } else if (state.micPermissionGranted) {
                StatusRow(ok = true, label = "Microphone permission granted")
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "● ",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                    Text("Microphone permission missing. ", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = onRequestPermission) { Text("Grant") }
                }
            }
        }
    }
}

@Composable
private fun StatusRow(ok: Boolean, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "● ",
            color = if (ok) Color(0xFF43A047) else MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.Bold
        )
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SampleRateSelector(selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Sample rate", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(end = 8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            AudioCaptureEngine.SUPPORTED_SAMPLE_RATES.forEach { rate ->
                FilterChip(
                    selected = selected == rate,
                    onClick = { onSelect(rate) },
                    enabled = enabled,
                    label = { Text(rateLabel(rate)) },
                    modifier = Modifier.padding(horizontal = 2.dp)
                )
            }
        }
    }
}

private fun rateLabel(rate: Int): String = when (rate) {
    44100 -> "44.1k"
    48000 -> "48k"
    88200 -> "88.2k"
    96000 -> "96k"
    176400 -> "176.4k"
    192000 -> "192k"
    else -> "$rate Hz"
}

@Composable
private fun BitDepthSelector(selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Bit depth", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(end = 8.dp))
        listOf(16, 24).forEach { depth ->
            FilterChip(
                selected = selected == depth,
                onClick = { onSelect(depth) },
                enabled = enabled,
                label = { Text("$depth-bit") },
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        if (selected == 24) {
            Text(
                "via float capture · falls back to 16-bit",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}

@Composable
private fun EffectsCard(state: CaptureUiState, onProcess: (EffectSettings) -> Unit) {
    if (state.lastSavedFile == null) return
    var gainDb by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var highPass by remember { androidx.compose.runtime.mutableStateOf(true) }
    var limiter by remember { androidx.compose.runtime.mutableStateOf(true) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Clean-up effects (post-record)", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Gain", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                Slider(
                    value = gainDb,
                    onValueChange = { gainDb = it },
                    valueRange = -12f..12f,
                    steps = 23,
                    enabled = !state.processing,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "%+.1f dB".format(gainDb),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.width(64.dp)
                )
            }
            ToggleRow("High-pass 80 Hz (rumble removal)", highPass, state.processing) { highPass = it }
            ToggleRow("Soft limiter (peak protection)", limiter, state.processing) { limiter = it }
            Button(
                onClick = { onProcess(EffectSettings(gainDb, highPass, 80f, limiter)) },
                enabled = !state.processing
            ) {
                Text(if (state.processing) "Processing…" else "Render processed WAV")
            }
            if (state.processing) {
                LinearProgressIndicator(
                    progress = { state.processProgress },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            state.processedFile?.let {
                Text(
                    "Saved: ${it.substringAfterLast('/')}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModeSelector(state: CaptureUiState, onSelect: (AppMode) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.mode == mode,
                    onClick = { onSelect(mode) },
                    // Locked mid-take so a mode change cannot cut a recording.
                    enabled = !state.isRecording,
                    label = { Text(mode.label) }
                )
            }
        }
        Text(
            when (state.mode) {
                AppMode.RECORD -> "Record the mixer's stereo output to WAV."
                AppMode.PLAY -> "Play audio to the mixer: backing tracks, saved takes, or other apps like YouTube Music."
                AppMode.BOTH -> "Play to the mixer while recording from it, e.g. to overdub over a backing track."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Record + Play guidance: one USB device usually runs both directions at one rate. */
@Composable
private fun BothModeNote(sampleRate: Int) {
    if (sampleRate <= 48000) return
    Text(
        "Recording at ${rateLabel(sampleRate)} while playing: the MG20XU may need the same rate in both " +
            "directions, and Android usually plays at 48 kHz. If playback or recording fails, use 48k.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

@Composable
private fun PlaybackCard(vm: AudioCaptureViewModel, mode: AppMode) {
    val state by vm.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            val label = it.lastPathSegment?.substringAfterLast('/') ?: "backing track"
            vm.startPlayback(it, label)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Playback → mixer (2-out)", style = MaterialTheme.typography.titleSmall)
            Text(
                if (mode == AppMode.BOTH) {
                    "Start a backing track, then press Record to capture the mix. 16- or 24-bit PCM WAV."
                } else {
                    "Play a 16- or 24-bit PCM WAV through the MG20XU outputs. For YouTube Music " +
                        "and other apps, set Phone audio to the mixer above."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.isPlaying) {
                    Button(onClick = vm::stopPlayback, colors = ButtonDefaults.buttonColors(containerColor = YamahaRed)) {
                        Text("Stop playback")
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        state.playbackLabel ?: "playing",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Button(onClick = { picker.launch(arrayOf("audio/*", "application/wav")) }) {
                        Text("Choose backing track…")
                    }
                }
            }
        }
    }
}

/** Opens the share sheet for [file] (served through the app's FileProvider). */
private fun shareFile(context: android.content.Context, file: java.io.File, mime: String, title: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType(mime)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, title))
}

@Composable
private fun RecordingsCard(state: CaptureUiState, vm: AudioCaptureViewModel) {
    val context = LocalContext.current
    /** The take awaiting delete confirmation, if any. */
    var pendingDelete by remember { mutableStateOf<RecordingItem?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Recordings (${state.recordings.size})",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = vm::refreshRecordings) { Text("Refresh") }
            }
            if (state.recordings.isEmpty()) {
                Text(
                    "No recordings yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            state.recordings.forEach { item ->
                val playingThis = state.isPlaying && state.playbackLabel == item.name
                Column {
                    Text(
                        item.name,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            recordingInfo(item),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { if (playingThis) vm.stopPlayback() else vm.playRecording(item) },
                            enabled = !state.isRecording || state.mode == AppMode.BOTH
                        ) {
                            Text(if (playingThis) "Stop" else "Play")
                        }
                        TextButton(onClick = {
                            shareFile(context, java.io.File(item.path), "audio/wav", "Share recording")
                        }) {
                            Text("Share")
                        }
                        // Disabled mid-take: the list may include the file being written.
                        TextButton(
                            onClick = { pendingDelete = item },
                            enabled = !state.isRecording && !state.processing
                        ) {
                            Text("Delete", color = if (state.isRecording || state.processing) {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            } else {
                                MaterialTheme.colorScheme.error
                            })
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete recording?") },
            text = {
                Text(
                    "${item.name} (${recordingInfo(item)}) will be permanently deleted " +
                        "from the phone. This cannot be undone."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteRecording(item)
                    pendingDelete = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            }
        )
    }
}

/** E.g. "3:07 · 34.2 MB". */
private fun recordingInfo(item: RecordingItem): String {
    val size = "%.1f MB".format(item.bytes / 1_048_576.0)
    val secs = item.seconds?.toLong() ?: return size
    return "%d:%02d · %s".format(secs / 60, secs % 60, size)
}

@Composable
private fun DiagnosticsCard(state: CaptureUiState, vm: AudioCaptureViewModel) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Diagnostics logs", style = MaterialTheme.typography.titleSmall)
            Text(
                "Always recording USB, audio-routing and error events (%.1f kB). ".format(state.logBytes / 1024f) +
                    "After unplugging the mixer, share them for analysis.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    val zip = vm.exportLogs() ?: return@Button
                    shareFile(context, zip, "application/zip", "Share logs")
                }) {
                    Text("Share logs…")
                }
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = vm::clearLogs) { Text("Clear") }
            }
        }
    }
}

@Composable
private fun LevelMeter(leftPeak: Float, rightPeak: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LevelBar("L", leftPeak)
        LevelBar("R", rightPeak)
    }
}

@Composable
private fun LevelBar(channel: String, peak: Float) {
    val db = if (peak <= 0.0001f) -60f else max(-60f, 20f * ln(peak) / ln(10f))
    val fraction = ((db + 60f) / 60f).coerceIn(0f, 1f)
    val color = when {
        db > -1f -> YamahaRed
        db > -12f -> Color(0xFFFFA000)
        else -> Color(0xFF43A047)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(channel, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(18.dp))
        Box(
            Modifier
                .weight(1f)
                .height(14.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp))
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction)
                    .background(color, RoundedCornerShape(7.dp))
            )
        }
        Text(
            if (db <= -60f) "-inf" else "%.1f dB".format(db),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            modifier = Modifier.width(56.dp)
        )
    }
}
