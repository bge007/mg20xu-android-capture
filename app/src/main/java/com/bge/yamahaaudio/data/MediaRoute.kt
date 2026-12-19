package com.bge.yamahaaudio.data

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings

/**
 * Where Android currently sends media audio (YouTube Music, Spotify, ...) and
 * whether anything is playing. Other apps' audio is routed by Android itself;
 * this only observes the route so the UI and logs can show it.
 */
data class MediaRoute(
    /** Human-readable output, e.g. "MG-XU (USB)" or "Phone speaker". */
    val label: String,
    /** True when media goes to a USB audio device (the mixer). */
    val toUsb: Boolean,
    /** False on Android 12 and older, where the route is inferred, not queried. */
    val confirmed: Boolean,
    /** True while any app is playing media. */
    val musicActive: Boolean,
) {
    companion object {
        private val USB_TYPES = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY
        )

        private val MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        fun current(context: Context): MediaRoute {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val playing = audio.isMusicActive

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val routed = audio.getAudioDevicesForAttributes(MEDIA)
                val usb = routed.firstOrNull { it.type in USB_TYPES }
                val primary = usb ?: routed.firstOrNull()
                    ?: return MediaRoute("Unknown", toUsb = false, confirmed = true, musicActive = playing)
                // Match the routed device to an output for its product name.
                val info = outputs.firstOrNull { it.type == primary.type && it.address == primary.address }
                    ?: outputs.firstOrNull { it.type == primary.type }
                val label = buildString {
                    append(deviceLabel(primary.type, info))
                    if (routed.size > 1) append(" + ${routed.size - 1} more")
                }
                return MediaRoute(label, toUsb = usb != null, confirmed = true, musicActive = playing)
            }

            // Android 12 and older cannot query the route; Android's policy
            // sends media to a connected USB audio device ahead of the speaker.
            val usbOut = outputs.firstOrNull { it.type in USB_TYPES }
            return if (usbOut != null) {
                MediaRoute(deviceLabel(usbOut.type, usbOut), toUsb = true, confirmed = false, musicActive = playing)
            } else {
                MediaRoute("Phone speaker or headset", toUsb = false, confirmed = false, musicActive = playing)
            }
        }

        /**
         * Opens Android's own output picker so the user can move media between
         * the mixer, the phone speaker and Bluetooth. Apps cannot switch other
         * apps' media output themselves; only this system UI can. Returns what
         * was opened, for the log.
         */
        fun openOutputPicker(context: Context): String {
            // Android 14+: the system "Media output" switcher.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                runCatching { MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)
            ) {
                return "system output switcher"
            }
            // Android 10-13: the Settings "Media output" panel.
            val panel = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
                .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(panel) }.isSuccess) return "media output panel"
            context.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "sound settings"
        }

        private fun deviceLabel(type: Int, info: AudioDeviceInfo?): String = when (type) {
            in USB_TYPES -> "${info?.productName ?: "USB audio"} (USB)"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER ->
                "${info?.productName ?: "Bluetooth"} (Bluetooth)"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            else -> info?.productName?.toString() ?: "Output type $type"
        }
    }
}
