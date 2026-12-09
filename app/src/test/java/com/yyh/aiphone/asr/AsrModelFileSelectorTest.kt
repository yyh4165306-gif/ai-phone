package com.yyh.aiphone.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AsrModelFileSelectorTest {

    private val encoderInt8 = "encoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx"
    private val encoderFp32 = "encoder-epoch-20-avg-1-chunk-16-left-128.onnx"
    private val decoderFp32 = "decoder-epoch-20-avg-1-chunk-16-left-128.onnx"
    private val decoderInt8 = "decoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx"
    private val joinerInt8 = "joiner-epoch-20-avg-1-chunk-16-left-128.int8.onnx"
    private val joinerFp32 = "joiner-epoch-20-avg-1-chunk-16-left-128.onnx"

    @Test
    fun `selects the real archive files by role`() {
        val files = listOf(encoderInt8, decoderFp32, joinerInt8, "tokens.txt")

        assertEquals(encoderInt8, AsrModelFileSelector.select(files, "encoder"))
        assertEquals(decoderFp32, AsrModelFileSelector.select(files, "decoder"))
        assertEquals(joinerInt8, AsrModelFileSelector.select(files, "joiner"))
    }

    @Test
    fun `prefers int8 when both variants are present`() {
        val files = listOf(encoderFp32, encoderInt8, decoderFp32, decoderInt8, joinerFp32, joinerInt8)

        assertEquals(encoderInt8, AsrModelFileSelector.select(files, "encoder"))
        assertEquals(decoderInt8, AsrModelFileSelector.select(files, "decoder"))
        assertEquals(joinerInt8, AsrModelFileSelector.select(files, "joiner"))
    }

    @Test
    fun `falls back to plain onnx when int8 is absent`() {
        val files = listOf(encoderFp32, decoderFp32, joinerFp32)

        assertEquals(encoderFp32, AsrModelFileSelector.select(files, "encoder"))
        assertEquals(decoderFp32, AsrModelFileSelector.select(files, "decoder"))
        assertEquals(joinerFp32, AsrModelFileSelector.select(files, "joiner"))
    }

    @Test
    fun `does not cross match other roles`() {
        val files = listOf(decoderFp32, joinerInt8, "tokens.txt")

        assertNull(AsrModelFileSelector.select(files, "encoder"))
        assertEquals(decoderFp32, AsrModelFileSelector.select(files, "decoder"))
        assertEquals(joinerInt8, AsrModelFileSelector.select(files, "joiner"))
    }

    @Test
    fun `returns null when no candidate exists`() {
        assertNull(AsrModelFileSelector.select(emptyList(), "encoder"))
        assertNull(AsrModelFileSelector.select(listOf("tokens.txt", "bpe.model"), "decoder"))
    }
}
