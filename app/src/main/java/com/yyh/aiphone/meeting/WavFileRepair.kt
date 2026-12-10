package com.yyh.aiphone.meeting

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Repairs a WAV whose RIFF/data sizes are stale, typically because the recorder was killed
 * before [WavFileWriter.close] patched the header. The actual file length is authoritative.
 */
object WavFileRepair {

    /**
     * Rewrites the RIFF chunk size and `data` chunk size from the current file length.
     * Returns false when the file is too short, not RIFF/WAVE, or has no data chunk.
     */
    fun repair(file: File): Boolean {
        if (!file.isFile || file.length() < 12L) return false
        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val length = raf.length()
                raf.seek(0L)
                if (!readTag(raf).contentEquals(WavFileWriter.RIFF_TAG)) return false
                readIntLittleEndian(raf)
                if (!readTag(raf).contentEquals(WavFileWriter.WAVE_TAG)) return false

                var position = 12L
                var dataSizeOffset = -1L
                var dataOffset = -1L
                while (position + 8L <= length) {
                    raf.seek(position)
                    val tag = readTag(raf)
                    val declaredSize = readUnsignedIntLittleEndian(raf)
                    val payloadOffset = position + 8L
                    val available = length - payloadOffset
                    val size = if (declaredSize == UNSIGNED_INT_MAX) available else declaredSize
                    if (tag.contentEquals(WavFileWriter.DATA_TAG)) {
                        dataSizeOffset = position + 4L
                        dataOffset = payloadOffset
                        break
                    }
                    if (size < 0L || size > available) break
                    position = payloadOffset + size + (size % 2L)
                }

                if (dataSizeOffset < 0L || dataOffset < 0L) return false
                val actualDataBytes = (length - dataOffset).coerceAtLeast(0L)
                raf.seek(4L)
                writeIntLittleEndian(raf, (length - 8L).toInt())
                raf.seek(dataSizeOffset)
                writeIntLittleEndian(raf, actualDataBytes.toInt())
                raf.fd.sync()
                true
            }
        } catch (_: IOException) {
            false
        }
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

    private fun writeIntLittleEndian(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xFF)
        raf.write((value ushr 8) and 0xFF)
        raf.write((value ushr 16) and 0xFF)
        raf.write((value ushr 24) and 0xFF)
    }

    private const val UNSIGNED_INT_MAX: Long = 0xFFFF_FFFFL
}
