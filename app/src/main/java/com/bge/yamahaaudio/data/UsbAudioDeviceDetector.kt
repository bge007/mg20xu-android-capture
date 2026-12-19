package com.bge.yamahaaudio.data

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * Detects the Yamaha MG20XU (or similar Yamaha/Steinberg class-compliant USB audio
 * interface) through [UsbManager.getDeviceList], per hardware guidance: verify the
 * vendor before initializing an audio stream.
 */
class UsbAudioDeviceDetector(context: Context) {

    private val usbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    /** First connected Yamaha/Steinberg USB device, or null. */
    fun findMixer(): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { isYamahaVendor(it) }

    fun describe(device: UsbDevice): String =
        "${device.productName ?: "USB audio"} (VID 0x%04X / PID 0x%04X)"
            .format(device.vendorId, device.productId)

    companion object {
        /** USB-IF vendor ID 0x0499 = Yamaha Corp.; Steinberg interfaces share it. */
        const val VENDOR_ID_YAMAHA = 0x0499

        private val VENDOR_NAME_MATCHES = listOf("yamaha", "steinberg")

        fun isYamahaVendor(device: UsbDevice): Boolean {
            if (device.vendorId == VENDOR_ID_YAMAHA) return true
            val names = listOfNotNull(device.manufacturerName, device.productName)
            val haystack = names.joinToString(" ").lowercase()
            return VENDOR_NAME_MATCHES.any { haystack.contains(it) }
        }
    }
}
