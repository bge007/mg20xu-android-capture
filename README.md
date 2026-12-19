# MG20XU Android Capture

> Independent project — not affiliated with, endorsed by or sponsored by
> Yamaha Corporation or Steinberg. Yamaha, MG20XU and Steinberg are
> trademarks of Yamaha Corporation, used here only to name compatible hardware.

Records stereo PCM (16- or 24-bit, 44.1–192 kHz) from a Yamaha MG20XU (or
any Yamaha/Steinberg USB Class Compliant mixer) connected through USB OTG,
applies a post-record clean-up chain (gain, high-pass, soft limiter), and
plays WAV files back through the mixer's USB outputs. Kotlin + Jetpack
Compose, MVVM, native `AudioRecord` capture path.

## Hardware path

- MG20XU is USB Class Compliant; Android handles it natively via USB Host
  Mode (USB OTG), Android 5.0+ (this app sets `minSdk 24`). No custom drivers.
- The app captures the main stereo master bus routed into the mixer's USB
  return. If you also need playback through the mixer, set the physical
  LINE/USB stereo channel strip (Channels 19/20) source switch to `[USB]`.

## Capture capabilities

| Setting    | Value                                            |
|------------|--------------------------------------------------|
| Sample rate| 44100 / 48000 / 88200 / 96000 / 176400 / 192000 Hz — offered per mixer capability; if the device rejects a rate, drop to 44.1/48 kHz |
| Channels   | `AudioFormat.CHANNEL_IN_STEREO` (2) — mixer output is a stereo pair |
| Encoding   | `ENCODING_PCM_FLOAT` for 24-bit mode (captured at the device's native float path, quantised to packed 24-bit WAV), `ENCODING_PCM_16BIT` fallback when the device rejects float input |
| API        | `AudioRecord` (streaming WAV); use **Oboe** (C++) instead if you need ultra-low-latency monitoring |

Device selection: `UsbAudioDeviceDetector` verifies the vendor (USB VID
`0x0499` = Yamaha Corp., shared by Steinberg, or a "Yamaha"/"Steinberg"
manufacturer/product string) before any stream is opened, and
`AudioRecord.setPreferredDevice()` routes capture to the USB input instead
of the built-in mic.

## Modes

Pick a mode at the top of the screen (remembered between launches; locked
while recording):

| Mode | What it shows | Use it for |
|------|---------------|------------|
| **Record** | Sample rate, bit depth, level meters, Record, clean-up effects | Capturing the mixer's stereo bus to WAV |
| **Play** | Backing-track player, **Phone audio →** route with **Change…** | Sending WAV files, saved takes or other apps (YouTube Music) to the mixer |
| **Record + Play** | Both of the above; saved takes stay playable while recording | Overdubbing over a backing track or an earlier take |

In **Record + Play**, the MG20XU may need one sample rate for both
directions while Android usually plays at 48 kHz, so the app warns when
recording above 48 kHz. Switching to **Record** stops any playback.

## Build & install

```powershell
.\gradlew assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Requires JDK 17 and an Android SDK (`local.properties` → `sdk.dir`).

## Usage

1. Connect the MG20XU over OTG. The app auto-launches (USB attach intent
   filter on vendor `0x0499`) — or open it manually.
2. Grant the microphone permission when prompted.
3. Pick sample rate (44.1k–192k) and bit depth (16/24; locked while
   recording). If 24-bit is unavailable on the device, capture silently
   falls back to 16-bit and reports it.
4. **Record** → live L/R peak meter (dBFS); **Stop** writes
   `Recordings/YMG_<date-time>_<rate>Hz_<bits>bit.wav` in the phone's shared
   storage (Music/ on Android 11; the app's own `Android/data/.../captures`
   folder if shared storage is unavailable). Takes over ~4 GB continue in
   `-part2.wav`, `-part3.wav`, ….
5. **Clean-up effects** — on the last recording, apply ±12 dB gain, an
   80 Hz high-pass (rumble removal) and a soft limiter, then render a
   `*-processed.wav` alongside the original.
6. **Playback → mixer (2-out)** — pick any 16/24-bit PCM WAV (backing
   track) and it plays through the MG20XU's USB outputs; recording can
   run at the same time for overdubs.
7. **Recordings** — list of saved takes with **Play**, **Share** and
   **Delete** (with confirmation).
8. **Phone audio →** status row — shows where Android sends other apps'
   media (e.g. YouTube Music); **Change…** opens Android's output picker.
9. **Diagnostics logs** — always-on app log, live logcat and a device/audio
   snapshot; **Share logs…** exports a zip for field testing without adb.
   Recording keeps running with the screen off (microphone foreground
   service).

## Troubleshooting

- **AudioRecord init failure** — another app (Zoom, a DAW, the Yamaha
  Steinberg driver tools) is holding exclusive access to the USB audio
  device. Close it and retry.
- **Sample-rate rejection** — the USB audio class is set to something
  other than 44.1/48 kHz; fix the mixer/host setting.
- **No device found** — check the OTG cable and the mixer's USB LED;
  some phones need OTG enabled in developer options.

## Layout

```
app/src/main/java/com/bge/yamahaaudio/
├── MainActivity.kt                  # Compose UI (MVVM View)
├── YamahaAudioApp.kt                # Application: starts diagnostics logging
├── data/
│   ├── AppLog.kt                    # On-device logs, crash capture, export zip
│   ├── AudioCaptureEngine.kt        # AudioRecord capture thread, float/16-bit path
│   ├── CaptureService.kt            # Microphone foreground service during takes
│   ├── MediaRoute.kt                # Where phone media is routed; output picker
│   ├── RecordingStorage.kt          # Shared Recordings folder, YMG_ naming
│   ├── UsbAudioDeviceDetector.kt    # UsbManager Yamaha/Steinberg vendor check
│   ├── UsbPlaybackPlayer.kt         # AudioTrack WAV player → mixer USB output
│   ├── Wav.kt                       # RIFF/WAVE reader + 16/24-bit streaming writer
│   └── WavProcessor.kt              # Gain + 80 Hz high-pass + soft limiter render
└── ui/
    └── AudioCaptureViewModel.kt     # StateFlow<CaptureUiState>
```

## License

Copyright 2026 Benoy George. Licensed under the
[Apache License 2.0](LICENSE). Third-party notices are in [NOTICE](NOTICE).
