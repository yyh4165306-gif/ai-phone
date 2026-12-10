package com.yyh.aiphone.meeting

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WavFileTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `writer emits canonical 16k mono pcm16 header`() {
        val file = temporaryFolder.newFile("audio.wav")
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 1f, -1f)

        WavFileWriter(file).use { writer ->
            writer.writeFloats(samples)
            writer.flush()
            assertEquals(samples.size * 2L, writer.audioBytes)
            assertEquals(WavFileWriter.HEADER_BYTES + samples.size * 2L, writer.bytesWritten)
            assertEquals(0L, writer.durationMs)
        }

        val bytes = file.readBytes()
        assertEquals(44 + samples.size * 2, bytes.size)
        assertArrayEquals("RIFF".toByteArray(), bytes.copyOfRange(0, 4))
        assertEquals(44 + samples.size * 2 - 8, readIntLe(bytes, 4))
        assertArrayEquals("WAVE".toByteArray(), bytes.copyOfRange(8, 12))
        assertArrayEquals("fmt ".toByteArray(), bytes.copyOfRange(12, 16))
        assertEquals(16, readIntLe(bytes, 16))
        assertEquals(1, readShortLe(bytes, 20))
        assertEquals(1, readShortLe(bytes, 22))
        assertEquals(16_000, readIntLe(bytes, 24))
        assertEquals(32_000, readIntLe(bytes, 28))
        assertEquals(2, readShortLe(bytes, 32))
        assertEquals(16, readShortLe(bytes, 34))
        assertArrayEquals("data".toByteArray(), bytes.copyOfRange(36, 40))
        assertEquals(samples.size * 2, readIntLe(bytes, 40))
    }

    @Test
    fun `float roundtrip stays within pcm16 precision`() {
        val file = temporaryFolder.newFile("roundtrip.wav")
        val input = FloatArray(4_000) { index ->
            (kotlin.math.sin(index / 20.0) * 0.8).toFloat()
        }

        WavFileWriter(file).use { writer ->
            writer.writeFloats(input)
        }

        val info = WavFileReader(file).readInfo()
        assertEquals(16_000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(input.size * 2L, info.dataBytes)
        assertEquals(250L, info.durationMs)

        val output = WavFileReader(file).read()
        assertEquals(input.size, output.size)
        input.indices.forEach { index ->
            assertEquals(input[index], output[index], 0.0001f)
        }
    }

    @Test
    fun `short writes and multiple flushes keep the header current`() {
        val file = temporaryFolder.newFile("shorts.wav")
        WavFileWriter(file).use { writer ->
            writer.writeShorts(shortArrayOf(0, 1000, -1000))
            writer.flush()
            assertEquals(3L * 2L, writer.audioBytes)
            writer.writeShorts(shortArrayOf(Short.MAX_VALUE))
        }

        val bytes = file.readBytes()
        assertEquals(44 + 8, bytes.size)
        assertEquals(8, readIntLe(bytes, 40))
        assertEquals(8, readIntLe(bytes, 4) - 36)
    }

    @Test
    fun `reader skips unknown chunks before data`() {
        val file = temporaryFolder.newFile("extra-chunk.wav")
        WavFileWriter(file).use { writer ->
            writer.writeFloats(floatArrayOf(0.25f, -0.25f))
        }
        val original = file.readBytes()
        val listChunk = "LIST".toByteArray() +
            intLe(4) +
            "INFO".toByteArray()
        val rewritten = original.copyOfRange(0, 36) +
            listChunk +
            original.copyOfRange(36, original.size)
        file.writeBytes(rewritten)
        // The RIFF size must include the inserted chunk for the reader to be strict about it.
        val riffSize = intLe(rewritten.size - 8)
        rewritten[4] = riffSize[0]
        rewritten[5] = riffSize[1]
        rewritten[6] = riffSize[2]
        rewritten[7] = riffSize[3]
        file.writeBytes(rewritten)

        val output = WavFileReader(file).read()
        assertEquals(2, output.size)
        assertEquals(0.25f, output[0], 0.0001f)
        assertEquals(-0.25f, output[1], 0.0001f)
    }

    @Test(expected = IOException::class)
    fun `reader rejects a different sample rate`() {
        val file = temporaryFolder.newFile("8k.wav")
        WavFileWriter(file, sampleRate = 8_000).use { writer ->
            writer.writeFloats(floatArrayOf(0.1f))
        }
        WavFileReader(file).read()
    }

    @Test(expected = IOException::class)
    fun `reader rejects stereo audio`() {
        val file = temporaryFolder.newFile("stereo.wav")
        WavFileWriter(file, channels = 2).use { writer ->
            writer.writeFloats(floatArrayOf(0.1f, 0.2f))
        }
        WavFileReader(file).read()
    }

    @Test
    fun `repair rewrites header from actual truncated length`() {
        val file = temporaryFolder.newFile("truncated.wav")
        WavFileWriter(file).use { writer ->
            writer.writeFloats(FloatArray(16_000) { 0.5f })
        }
        val originalLength = file.length()
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(originalLength - 100)
        }
        // The header still advertises the pre-truncation size.
        assertEquals(originalLength - 8, readIntLe(file.readBytes(), 4).toLong())

        assertTrue(WavFileRepair.repair(file))

        val bytes = file.readBytes()
        assertEquals(file.length() - 8, readIntLe(bytes, 4).toLong())
        assertEquals(file.length() - 44, readIntLe(bytes, 40).toLong())
        val samples = WavFileReader(file).read()
        assertEquals(((file.length() - 44) / 2).toInt(), samples.size)
        samples.forEach { assertEquals(0.5f, it, 0.0001f) }
    }

    @Test
    fun `repair rejects a non-riff file`() {
        val file = temporaryFolder.newFile("bad.wav")
        file.writeBytes(ByteArray(100))
        assertFalse(WavFileRepair.repair(file))
    }

    @Test
    fun `empty wav roundtrips`() {
        val file = temporaryFolder.newFile("empty.wav")
        WavFileWriter(file).use { }
        assertEquals(0, WavFileReader(file).read().size)
        assertEquals(44L, file.length())
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readShortLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun intLe(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )
}
