package com.bge.yamahaaudio.data

import android.content.Context
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * On-device diagnostics for field testing, when adb is unavailable because the
 * phone's only USB port is occupied by the mixer. Writes three things under
 * `files/logs`, all of which survive a crash and are bundled by [exportZip]:
 *
 * - `app.log`: the app's own timestamped events ([i], [w], [e]) and crashes.
 * - `logcat.txt`: this process's logcat, captured live by a child `logcat`
 *   process - includes the framework's native AudioRecord/AudioTrack messages.
 * - a device/audio-routing snapshot generated at export time.
 */
object AppLog {

    private const val TAG = "YamahaAudio"
    private const val MAX_APP_LOG_BYTES = 1_000_000L

    private lateinit var appContext: Context
    private lateinit var dir: File
    private val lock = Any()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var logcatProcess: java.lang.Process? = null

    private val appLog: File get() = File(dir, "app.log")

    fun init(context: Context) {
        appContext = context.applicationContext
        dir = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "logs")
        dir.mkdirs()
        installCrashHandler()
        startLogcatCapture()
        i("App", "Started pid=${Process.myPid()} on ${deviceSummary()}")
    }

    fun i(tag: String, message: String) = write("I", tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) = write("W", tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = write("E", tag, message, t)

    /** Total size of the collected logs, for the UI. */
    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Deletes collected logs and restarts capture. */
    fun clear() {
        synchronized(lock) {
            stopLogcatCapture()
            dir.listFiles()?.forEach { it.delete() }
            startLogcatCapture()
        }
        i("App", "Logs cleared")
    }

    /**
     * Bundles all logs plus a fresh device/audio snapshot into a zip in the
     * cache directory, ready to share.
     */
    fun exportZip(): File {
        i("App", "Exporting logs")
        val name = "mg20xu-logs-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".zip"
        val out = File(File(appContext.cacheDir, "exports").apply { mkdirs() }, name)
        out.parentFile?.listFiles()?.forEach { it.delete() } // keep only the latest export
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("snapshot.txt"))
            zip.write(snapshot().toByteArray())
            zip.closeEntry()
            synchronized(lock) {
                dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return out
    }

    /** Phone, USB and audio-routing state: what the mixer looks like to Android right now. */
    fun snapshot(): String = buildString {
        appendLine("Generated: ${stamp.format(Date())}")
        appendLine("Device: ${deviceSummary()}")
        val pkg = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        appendLine("App: ${appContext.packageName} ${pkg.versionName}")
        appendLine()

        appendLine("== USB devices (UsbManager) ==")
        val usb = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
        if (usb.deviceList.isEmpty()) appendLine("(none)")
        usb.deviceList.values.forEach { d ->
            appendLine(
                "%s  VID 0x%04X PID 0x%04X  class %d  '%s' / '%s'  interfaces=%d".format(
                    d.deviceName, d.vendorId, d.productId, d.deviceClass,
                    d.manufacturerName, d.productName, d.interfaceCount
                )
            )
            for (n in 0 until d.interfaceCount) {
                val f = d.getInterface(n)
                appendLine(
                    "    if#${f.id} alt ${f.alternateSetting} class ${f.interfaceClass}/" +
                        "${f.interfaceSubclass} endpoints=${f.endpointCount}"
                )
            }
        }
        appendLine()

        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        appendLine("== Audio inputs ==")
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { appendLine(describe(it)) }
        appendLine()
        appendLine("== Audio outputs ==")
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { appendLine(describe(it)) }
        appendLine()
        appendLine("Native output rate: ${audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)}")
        appendLine("Unprocessed source supported: ${audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)}")
        val route = MediaRoute.current(appContext)
        appendLine(
            "Media route: ${route.label}" + (if (route.confirmed) "" else " (inferred)") +
                "; playing=${route.musicActive}"
        )
    }

    /** One line per audio device: type, name, and the formats it advertises. */
    fun describe(info: AudioDeviceInfo): String {
        val encodings = info.encodings.joinToString { encodingName(it) }
        return "id=${info.id} type=${info.type} '${info.productName}' " +
            "rates=${info.sampleRates.sorted().ifEmpty { listOf("any") }} " +
            "channels=${info.channelCounts.sorted().ifEmpty { listOf("any") }} " +
            "encodings=[${encodings.ifEmpty { "any" }}]"
    }

    fun encodingName(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
        AudioFormat.ENCODING_PCM_FLOAT -> "FLOAT"
        AudioFormat.ENCODING_PCM_8BIT -> "PCM8"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM24"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM32"
        else -> "enc$encoding"
    }

    private fun deviceSummary() =
        "${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    private fun write(level: String, tag: String, message: String, t: Throwable?) {
        when (level) {
            "E" -> Log.e(TAG, "[$tag] $message", t)
            "W" -> Log.w(TAG, "[$tag] $message", t)
            else -> Log.i(TAG, "[$tag] $message")
        }
        if (!::dir.isInitialized) return
        val line = buildString {
            append(stamp.format(Date())).append(' ').append(level).append(' ')
            append(Thread.currentThread().name).append(" [").append(tag).append("] ")
            append(message)
            if (t != null) append('\n').append(stackTrace(t))
        }
        synchronized(lock) {
            runCatching {
                if (appLog.length() > MAX_APP_LOG_BYTES) {
                    appLog.renameTo(File(dir, "app.1.log"))
                }
                FileWriter(appLog, true).use { it.write(line + "\n") }
            }
        }
    }

    private fun stackTrace(t: Throwable): String =
        StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString()

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            e("Crash", "Uncaught exception on ${thread.name}", t)
            previous?.uncaughtException(thread, t)
        }
    }

    /**
     * Streams this process's logcat to `logcat.txt` (rotated by logcat itself at
     * 1 MB, 2 old files kept). Apps may read their own process's log entries.
     */
    private fun startLogcatCapture() {
        runCatching {
            logcatProcess = ProcessBuilder(
                "logcat", "-v", "threadtime", "--pid=${Process.myPid()}",
                "-f", File(dir, "logcat.txt").absolutePath, "-r", "1024", "-n", "2"
            ).redirectErrorStream(true).start()
        }.onFailure { Log.w(TAG, "logcat capture unavailable", it) }
    }

    private fun stopLogcatCapture() {
        logcatProcess?.destroy()
        logcatProcess = null
    }
}
