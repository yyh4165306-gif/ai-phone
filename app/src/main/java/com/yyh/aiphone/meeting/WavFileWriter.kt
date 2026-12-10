package com.yyh.aiphone.meeting

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/**
 * Streaming writer for the meeting recording format: 16 kHz mono little-endian PCM16 with a
 * canonical 44-byte RIFF/WAVE header.
 *
 * The header is initially written with a zero data size and patched on [flush]/[close], so a
 * process death can leave a valid header followed by unaccounted audio. [WavFileRepair] can
 * rewrite the header from the actual file length in that case.
 */
class WavFileWriter(
    private val file: File,
    val sampleRate: Int = SAMPLE_RATE,
    val channels: Int = CHANNELS,
) : Closeable {

    private val lock = Any()
    private val raf: RandomAccessFile

    private var dataBytes: Long = 0L
    private var closed = false

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels > 0) { "channels must be positive" }
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0L)
        writeHeader()
    }

    /** Number of PCM bytes written after the 44-byte header. */
    val audioBytes: Long
        get() = synchronized(lock) { dataBytes }

    /** Total file size including the header. */
    val bytesWritten: Long
        get() = synchronized(lock) { HEADER_BYTES + dataBytes }

    /** Duration of the written audio in milliseconds. */
    val durationMs: Long
        get() = synchronized(lock) {
            val bytesPerMs = sampleRate.toLong() * channels * BYTES_PER_SAMPLE / 1000L
            if (bytesPerMs <= 0L) 0L else dataBytes / bytesPerMs
        }

    /** Converts and writes mono float samples in the range -1..1. */
    fun writeFloats(samples: FloatArray, offset: Int = 0, count: Int = samples.size - offset) {
        checkBounds(samples.size, offset, count)
        val shorts = ShortArray(count)
        for (index in 0 until count) {
            val sample = samples[offset + index]
            val normalized = when {
                sample.isNaN() -> 0f
                else -> sample.coerceIn(-1f, 1f)
            }
            shorts[index] = (normalized * Short.MAX_VALUE).roundToInt().toShort()
        }
        writeShorts(shorts, 0, count)
    }

    /** Writes already-quantized little-endian PCM16 samples. */
    fun writeShorts(samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset) {
        checkBounds(samples.size, offset, count)
        if (count == 0) return
        synchronized(lock) {
            ensureOpen()
            val buffer = ByteArray(count * BYTES_PER_SAMPLE)
            var cursor = 0
            for (index in offset until offset + count) {
                val value = samples[index].toInt()
                buffer[cursor++] = (value and 0xFF).toByte()
                buffer[cursor++] = ((value ushr 8) and 0xFF).toByte()
            }
            raf.seek(HEADER_BYTES + dataBytes)
            raf.write(buffer)
            dataBytes += buffer.size
        }
    }

    /** Patches the header from the current data length and fsyncs the file. */
    fun flush() {
        synchronized(lock) {
            ensureOpen()
            writeHeader()
            raf.fd.sync()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            try {
                writeHeader()
                raf.fd.sync()
            } finally {
                closed = true
                raf.close()
            }
        }
    }

    private fun ensureOpen() {
        if (closed) throw IOException("WAV writer is closed: ${file.absolutePath}")
    }

    private fun checkBounds(size: Int, offset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size || offset + count > size) {
            throw IndexOutOfBoundsException(
                "offset=$offset count=$count size=$size",
            )
        }
    }

    private fun writeHeader() {
        raf.seek(0L)
        raf.write(RIFF_TAG)
        raf.writeIntLittleEndian((36L + dataBytes).toInt())
        raf.write(WAVE_TAG)
        raf.write(FMT_TAG)
        raf.writeIntLittleEndian(16)
        raf.writeShortLittleEndian(AUDIO_FORMAT_PCM)
        raf.writeShortLittleEndian(channels)
        raf.writeIntLittleEndian(sampleRate)
        raf.writeIntLittleEndian(sampleRate * channels * BYTES_PER_SAMPLE)
        raf.writeShortLittleEndian(channels * BYTES_PER_SAMPLE)
        raf.writeShortLittleEndian(BITS_PER_SAMPLE)
        raf.write(DATA_TAG)
        raf.writeIntLittleEndian(dataBytes.toInt())
        raf.seek(HEADER_BYTES + dataBytes)
    }

    private fun RandomAccessFile.writeIntLittleEndian(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private fun RandomAccessFile.writeShortLittleEndian(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    companion object {
        const val SAMPLE_RATE: Int = 16_000
        const val CHANNELS: Int = 1
        const val BITS_PER_SAMPLE: Int = 16
        const val BYTES_PER_SAMPLE: Int = BITS_PER_SAMPLE / 8
        const val HEADER_BYTES: Long = 44L
        const val AUDIO_FORMAT_PCM: Int = 1

        internal val RIFF_TAG = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
        internal val WAVE_TAG = byteArrayOf('W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte())
        internal val FMT_TAG = byteArrayOf('f'.code.toByte(), 'm'.code.toByte(), 't'.code.toByte(), ' '.code.toByte())
        internal val DATA_TAG = byteArrayOf('d'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte())
    }
}
