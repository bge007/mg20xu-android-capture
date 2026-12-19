package com.bge.yamahaaudio.data

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** Parsed header of a linear-PCM WAV file (16- or 24-bit, mono or stereo). */
data class WavHeader(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    /** Byte offset of the first PCM sample in the file/stream. */
    val dataOffset: Long,
    /** Size of the data chunk in bytes; -1 when unknown until EOF. */
    val dataBytes: Long,
)

/** Raised when a file is not a supported PCM WAV stream. */
class WavFormatException(message: String) : Exception(message)

/**
 * Minimal RIFF/WAVE reader shared by the effects processor and the playback
 * player. Reads chunks sequentially up to (and positioning the stream at the
 * start of) the `data` chunk; never loads PCM into memory.
 */
object Wav {

    /**
     * Parses the header from [input], leaving it positioned exactly at the
     * first PCM byte. Validated: RIFF/WAVE container, format tag 1 (PCM),
     * 16 or 24 bits per sample, 1 or 2 channels.
     */
    fun readHeader(input: InputStream): WavHeader {
        val riff = input.readFully(12)
        if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(riff, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            throw WavFormatException("Not a WAV file (RIFF/WAVE markers missing).")
        }

        var fmt: FmtChunk? = null
        var dataOffset = -1L
        var dataBytes = -1L
        var offset = 12L

        while (dataOffset < 0) {
            val header = try {
                input.readFully(8)
            } catch (e: EOFException) {
                throw WavFormatException("WAV file truncated: no data chunk found.")
            }
            val id = String(header, 0, 4, Charsets.US_ASCII)
            val size = (header[4].toLong() and 0xFF) or
                ((header[5].toLong() and 0xFF) shl 8) or
                ((header[6].toLong() and 0xFF) shl 16) or
                ((header[7].toLong() and 0xFF) shl 24)
            offset += 8

            when (id) {
                "fmt " -> {
                    val payload = input.readFully(size.toInt())
                    offset += size
                    fmt = FmtChunk(
                        formatTag = le16(payload, 0),
                        channels = le16(payload, 2),
                        sampleRate = le32(payload, 4),
                        bitsPerSample = le16(payload, 14)
                    )
                    skipOdd(input, size)
                }
                "data" -> {
                    fmt ?: throw WavFormatException("WAV data chunk precedes fmt chunk.")
                    dataOffset = offset
                    dataBytes = size
                    // Stream is now positioned at the first PCM byte; do not skip.
                }
                else -> {
                    var skipped = 0L
                    val buf = ByteArray(8192)
                    while (skipped < size) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), size - skipped).toInt())
                        if (n < 0) throw WavFormatException("WAV file truncated inside '$id' chunk.")
                        skipped += n
                    }
                    offset += size
                    skipOdd(input, size)
                }
            }
        }

        val f = fmt ?: throw WavFormatException("fmt chunk missing.")
        if (f.formatTag != 1) {
            throw WavFormatException("Unsupported WAV format tag ${f.formatTag} (only linear PCM).")
        }
        if (f.bitsPerSample !in setOf(16, 24)) {
            throw WavFormatException("Unsupported bit depth ${f.bitsPerSample} (only 16 or 24).")
        }
        if (f.channels !in 1..2) {
            throw WavFormatException("Unsupported channel count ${f.channels} (only mono/stereo).")
        }
        if (f.sampleRate !in 8000..192000) {
            throw WavFormatException("Unsupported sample rate ${f.sampleRate} Hz.")
        }
        return WavHeader(f.sampleRate, f.channels, f.bitsPerSample, dataOffset, dataBytes)
    }

    /**
     * [readHeader] for a random-access file (data size clamped to the file length).
     * A zero data size - a capture interrupted before its header was patched - is
     * recovered as "everything to the end of the file".
     */
    fun readHeader(file: File): WavHeader = RandomAccessFile(file, "r").use { raf ->
        val header = readHeader(object : InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
        })
        val available = raf.length() - header.dataOffset
        header.copy(
            dataBytes = if (header.dataBytes <= 0) available else minOf(header.dataBytes, available)
        )
    }

    private class FmtChunk(
        val formatTag: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
    )

    private fun skipOdd(input: InputStream, size: Long) {
        if (size % 2 == 1L) {
            if (input.read() < 0) throw WavFormatException("WAV file truncated in padding byte.")
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun InputStream.readFully(n: Int): ByteArray {
        val out = ByteArray(n)
        var done = 0
        while (done < n) {
            val r = read(out, done, n - done)
            if (r < 0) throw EOFException("Unexpected end of WAV data.")
            done += r
        }
        return out
    }
}

/**
 * Streaming PCM WAV sink with selectable 16- or 24-bit depth. The RIFF header
 * is written up front with placeholder sizes and patched on [close].
 */
class WavWriter(file: File, private val sampleRate: Int, private val bitsPerSample: Int) :
    AutoCloseable {

    private val bytesPerSample = bitsPerSample / 8
    private var scratch = ByteArray(0)

    /** PCM bytes written so far (excludes the 44-byte header). */
    var dataBytes: Long = 0L
        private set
    private val fullScale = if (bitsPerSample == 16) 32767f else 8388607f
    private val byteRate: Long = sampleRate.toLong() * CHANNELS * bytesPerSample

    // Validate and create the parent directory before opening: property
    // initializers run in declaration order, so the file must be opened last.
    private val raf: RandomAccessFile = run {
        require(bitsPerSample == 16 || bitsPerSample == 24) {
            "WAV depth must be 16 or 24 bits, got $bitsPerSample"
        }
        file.parentFile?.let { dir ->
            if (!dir.isDirectory && !dir.mkdirs()) {
                throw IOException("Cannot create directory ${dir.absolutePath}")
            }
        }
        RandomAccessFile(file, "rw")
    }

    init {
        raf.setLength(0)
        writeHeader(totalAudioBytes = 0L)
    }

    /** Appends interleaved 16-bit samples ([readCount] shorts); depth must be 16. */
    fun writeShorts(data: ShortArray, readCount: Int) {
        check(bitsPerSample == 16) { "writeShorts requires a 16-bit WavWriter" }
        val bytes = buffer(readCount * 2)
        for (i in 0 until readCount) {
            val v = data[i].toInt()
            bytes[i * 2] = v.toByte()
            bytes[i * 2 + 1] = (v shr 8).toByte()
        }
        append(bytes, readCount * 2)
    }

    /**
     * Appends interleaved float samples in [-1, 1] ([readCount] floats),
     * quantised to the writer's depth (24-bit packed PCM for a 24-bit writer).
     */
    fun writeFloats(data: FloatArray, readCount: Int) {
        val bytes = buffer(readCount * bytesPerSample)
        for (i in 0 until readCount) {
            val v = (data[i].coerceIn(-1f, 1f) * fullScale).toInt()
            when (bitsPerSample) {
                16 -> {
                    bytes[i * 2] = v.toByte()
                    bytes[i * 2 + 1] = (v shr 8).toByte()
                }
                else -> {
                    val o = i * 3
                    bytes[o] = v.toByte()
                    bytes[o + 1] = (v shr 8).toByte()
                    bytes[o + 2] = (v shr 16).toByte()
                }
            }
        }
        append(bytes, readCount * bytesPerSample)
    }

    /**
     * Patches the header sizes for the audio written so far, so the file stays
     * playable if the app is killed or the phone dies before [close].
     */
    fun flushHeader() {
        writeHeader(totalAudioBytes = dataBytes)
        raf.seek(HEADER_SIZE + dataBytes)
    }

    override fun close() {
        writeHeader(totalAudioBytes = dataBytes)
        raf.close()
    }

    /** Reused write buffer; captures call this ~25 times a second. */
    private fun buffer(size: Int): ByteArray {
        if (scratch.size < size) scratch = ByteArray(size)
        return scratch
    }

    private fun append(bytes: ByteArray, count: Int) {
        raf.write(bytes, 0, count)
        dataBytes += count
    }

    private fun writeHeader(totalAudioBytes: Long) {
        fun le32(v: Long) = byteArrayOf(
            v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()
        )
        fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        raf.seek(0)
        raf.write("RIFF".toByteArray()); raf.write(le32(36 + totalAudioBytes)); raf.write("WAVE".toByteArray())
        raf.write("fmt ".toByteArray()); raf.write(le32(16))
        raf.write(le16(1)); raf.write(le16(CHANNELS))
        raf.write(le32(sampleRate.toLong())); raf.write(le32(byteRate))
        raf.write(le16(CHANNELS * bytesPerSample)); raf.write(le16(bitsPerSample))
        raf.write("data".toByteArray()); raf.write(le32(totalAudioBytes))
    }

    companion object {
        private const val HEADER_SIZE = 44L
        private const val CHANNELS = 2

        /**
         * Largest data chunk a classic RIFF header can describe (32-bit sizes),
         * rounded down with headroom. Longer captures continue in a new file.
         */
        const val MAX_DATA_BYTES = 4_000_000_000L
    }
}
