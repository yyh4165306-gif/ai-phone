package com.yyh.aiphone.meeting

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Parsed WAV metadata, including the byte offset/length of the `data` chunk. */
data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataBytes: Long,
) {
    val durationMs: Long
        get() {
            val bytesPerMs = sampleRate.toLong() * channels * (bitsPerSample / 8) / 1000L
            return if (bytesPerMs <= 0L) 0L else dataBytes / bytesPerMs
        }
}

/**
 * Reads a PCM16 WAV file into mono float samples.
 *
 * Only the `data` chunk is loaded; `fmt ` is validated (PCM, sample rate, channel count and
 * bit depth) and unknown chunks are skipped. A data chunk whose declared size exceeds the file
 * is read up to the available bytes, which makes partially flushed recordings still readable.
 */
class WavFileReader(
    private val file: File,
    private val expectedSampleRate: Int = WavFileWriter.SAMPLE_RATE,
    private val expectedChannels: Int = WavFileWriter.CHANNELS,
) {

    fun readInfo(): WavInfo = RandomAccessFile(file, "r").use { raf -> parse(raf) }

    /** Reads the data chunk as normalized mono floats. */
    fun read(): FloatArray {
        RandomAccessFile(file, "r").use { raf ->
            val info = parse(raf)
            val sampleCount = (info.dataBytes / WavFileWriter.BYTES_PER_SAMPLE).toInt()
            val samples = FloatArray(sampleCount)
            raf.seek(info.dataOffset)
            val buffer = ByteArray(64 * 1024)
            var sampleIndex = 0
            var remaining = info.dataBytes
            var pendingLowByte = -1
            while (remaining > 0 && sampleIndex < sampleCount) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = raf.read(buffer, 0, toRead)
                if (read < 0) break
                var offset = 0
                if (pendingLowByte >= 0 && read > 0) {
                    val value = (buffer[0].toInt() shl 8) or pendingLowByte
                    samples[sampleIndex++] = value.toShort() / 32768f
                    pendingLowByte = -1
                    offset = 1
                }
                while (offset + 1 < read && sampleIndex < sampleCount) {
                    val low = buffer[offset].toInt() and 0xFF
                    val high = buffer[offset + 1].toInt()
                    val value = (high shl 8) or low
                    samples[sampleIndex++] = value.toShort() / 32768f
                    offset += 2
                }
                if (offset < read) {
                    pendingLowByte = buffer[offset].toInt() and 0xFF
                }
                remaining -= read
            }
            return if (sampleIndex == samples.size) {
                samples
            } else {
                samples.copyOf(sampleIndex)
            }
        }
    }

    private fun parse(raf: RandomAccessFile): WavInfo {
        val length = raf.length()
        if (length < 12L) throw IOException("WAV 文件过短")
        raf.seek(0L)
        if (!readTag(raf).contentEquals(WavFileWriter.RIFF_TAG)) {
            throw IOException("不是 RIFF 文件")
        }
        readIntLittleEndian(raf) // RIFF chunk size; may be stale after a crash.
        if (!readTag(raf).contentEquals(WavFileWriter.WAVE_TAG)) {
            throw IOException("不是 WAVE 文件")
        }

        var position = 12L
        var format: Int? = null
        var channels: Int? = null
        var sampleRate: Int? = null
        var bitsPerSample: Int? = null
        var dataOffset = -1L
        var dataBytes = -1L

        while (position + 8L <= length) {
            raf.seek(position)
            val tag = readTag(raf)
            val declaredSize = readUnsignedIntLittleEndian(raf)
            val payloadOffset = position + 8L
            val available = length - payloadOffset
            val size = if (declaredSize == UNSIGNED_INT_MAX) available else declaredSize
            if (size < 0L) throw IOException("WAV chunk 长度非法")

            when {
                tag.contentEquals(WavFileWriter.FMT_TAG) -> {
                    if (size < 16L) throw IOException("WAV fmt chunk 过短")
                    format = readUnsignedShortLittleEndian(raf)
                    channels = readUnsignedShortLittleEndian(raf)
                    sampleRate = readIntLittleEndian(raf)
                    readIntLittleEndian(raf) // byte rate
                    val blockAlign = readUnsignedShortLittleEndian(raf)
                    bitsPerSample = readUnsignedShortLittleEndian(raf)
                    if (format != WavFileWriter.AUDIO_FORMAT_PCM) {
                        throw IOException("仅支持 PCM WAV，实际格式 $format")
                    }
                    if (channels != expectedChannels) {
                        throw IOException("WAV 声道数不符：期望 $expectedChannels，实际 $channels")
                    }
                    if (sampleRate != expectedSampleRate) {
                        throw IOException("WAV 采样率不符：期望 $expectedSampleRate，实际 $sampleRate")
                    }
                    if (bitsPerSample != WavFileWriter.BITS_PER_SAMPLE) {
                        throw IOException("WAV 位深不符：期望 16，实际 $bitsPerSample")
                    }
                    val expectedBlockAlign = channels * WavFileWriter.BYTES_PER_SAMPLE
                    if (blockAlign != expectedBlockAlign) {
                        throw IOException(
                            "WAV blockAlign 不符：期望 $expectedBlockAlign，实际 $blockAlign",
                        )
                    }
                }

                tag.contentEquals(WavFileWriter.DATA_TAG) -> {
                    if (format == null || channels == null || sampleRate == null ||
                        bitsPerSample == null
                    ) {
                        throw IOException("WAV data chunk 出现在 fmt chunk 之前")
                    }
                    dataOffset = payloadOffset
                    dataBytes = minOf(size, available).let { bytes ->
                        // Never expose a partial sample frame.
                        val frameBytes = channels * WavFileWriter.BYTES_PER_SAMPLE
                        if (frameBytes > 0) bytes - (bytes % frameBytes) else bytes
                    }
                    break
                }
            }

            if (size > available) break
            position = payloadOffset + size + (size % 2L)
        }

        if (format == null) throw IOException("WAV 缺少 fmt chunk")
        if (dataOffset < 0L || dataBytes < 0L) throw IOException("WAV 缺少 data chunk")
        return WavInfo(
            sampleRate = sampleRate ?: throw IOException("WAV 缺少采样率"),
            channels = channels ?: throw IOException("WAV 缺少声道数"),
            bitsPerSample = bitsPerSample ?: throw IOException("WAV 缺少位深"),
            dataOffset = dataOffset,
            dataBytes = dataBytes,
        )
    }

    private fun readTag(raf: RandomAccessFile): ByteArray {
        val bytes = ByteArray(4)
        raf.readFully(bytes)
        return bytes
    }

    private fun readIntLittleEndian(raf: RandomAccessFile): Int {
        val b0 = raf.read()
        val b1 = raf.read()
        val b2 = raf.read()
        val b3 = raf.read()
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) throw IOException("WAV 文件意外结束")
        return (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or
            ((b2 and 0xFF) shl 16) or ((b3 and 0xFF) shl 24)
    }

    private fun readUnsignedIntLittleEndian(raf: RandomAccessFile): Long =
        readIntLittleEndian(raf).toLong() and 0xFFFF_FFFFL

    private fun readUnsignedShortLittleEndian(raf: RandomAccessFile): Int {
        val b0 = raf.read()
        val b1 = raf.read()
        if (b0 < 0 || b1 < 0) throw IOException("WAV 文件意外结束")
        return (b0 and 0xFF) or ((b1 and 0xFF) shl 8)
    }

    private companion object {
        const val UNSIGNED_INT_MAX: Long = 0xFFFF_FFFFL
    }
}
