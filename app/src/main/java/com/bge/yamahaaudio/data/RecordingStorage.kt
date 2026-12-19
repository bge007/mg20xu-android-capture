package com.bge.yamahaaudio.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Where takes are saved: the phone's shared "Recordings" folder (the one
 * Samsung Voice Recorder and other recorder apps use), so files show up in
 * My Files, music players and cloud backup, and survive uninstalling the app.
 *
 * Captures are written directly by path - scoped storage (Android 11+) lets an
 * app create audio files in the standard media folders without any permission,
 * and a real file keeps [WavWriter]'s seek-to-patch-the-header working.
 * Android 10 and older need WRITE_EXTERNAL_STORAGE; without it, and on any
 * device where the shared folder is not writable, takes go to the app's own
 * folder instead.
 */
object RecordingStorage {

    const val FILE_PREFIX = "YMG"

    /** The folder new takes are written to; see [isShared]. */
    fun directory(context: Context): File =
        sharedDirectory()?.takeIf { canUseShared(context) && ensureDir(it) }
            ?: privateDirectory(context)

    /** True when [dir] is the shared media folder rather than the app-private fallback. */
    fun isShared(context: Context, dir: File): Boolean = dir != privateDirectory(context)

    /** E.g. `YMG_20261214-101500_48000Hz_24bit.wav`. */
    fun newTakeName(sampleRate: Int, bitDepth: Int): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "${FILE_PREFIX}_${stamp}_${sampleRate}Hz_${bitDepth}bit.wav"
    }

    /**
     * WAV takes in the save folder and the app-private fallback folder, newest
     * first. On Android 11+ only files this installation created are visible.
     */
    fun list(context: Context): List<File> =
        listOf(directory(context), privateDirectory(context)).distinct()
            .flatMap { dir -> dir.listFiles { f -> f.isFile && f.name.endsWith(".wav", true) }.orEmpty().asList() }
            .sortedByDescending { it.lastModified() }

    /** Adds finished files to the media index so other apps see them straight away. */
    fun publish(context: Context, files: List<File>) {
        val existing = files.filter { it.isFile }
        if (existing.isEmpty()) return
        MediaScannerConnection.scanFile(
            context.applicationContext,
            existing.map { it.absolutePath }.toTypedArray(),
            existing.map { "audio/wav" }.toTypedArray(),
            null
        )
    }

    /**
     * Deletes [file] and drops it from the media index (scanning a missing path
     * removes its entry). Returns false if the file could not be deleted.
     */
    fun delete(context: Context, file: File): Boolean {
        if (file.exists() && !file.delete()) return false
        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(file.absolutePath), null, null)
        return true
    }

    /** Android 10 and older: shared storage needs the legacy write permission. */
    fun needsStoragePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q && !canUseShared(context)

    private fun canUseShared(context: Context): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun sharedDirectory(): File? {
        // "Recordings" became a standard audio folder in Android 12; Android 11's
        // scoped storage only accepts audio under folders such as Music.
        val folder = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> Environment.DIRECTORY_RECORDINGS
            Build.VERSION.SDK_INT == Build.VERSION_CODES.R -> Environment.DIRECTORY_MUSIC
            else -> "Recordings"
        }
        @Suppress("DEPRECATION") // Direct paths are supported again from Android 11.
        return Environment.getExternalStoragePublicDirectory(folder)
    }

    private fun privateDirectory(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "captures")

    private fun ensureDir(dir: File): Boolean = dir.isDirectory || dir.mkdirs()
}
