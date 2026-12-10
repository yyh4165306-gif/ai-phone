package com.yyh.aiphone.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrTextNormalizerTest {

    @Test
    fun `removes spaces between chinese characters`() {
        assertEquals("你好世界", AsrTextNormalizer.normalize(" 你 好 世 界 "))
    }

    @Test
    fun `removes spaces around chinese punctuation`() {
        assertEquals("你好，世界！", AsrTextNormalizer.normalize("你 好 ， 世 界 ！"))
    }

    @Test
    fun `preserves spaces between latin words and numbers`() {
        assertEquals(
            "打开 WeChat 8.0 并发送 123",
            AsrTextNormalizer.normalize("打开  WeChat  8.0 并 发送 123"),
        )
    }

    @Test
    fun `collapses all whitespace`() {
        assertEquals("a b c", AsrTextNormalizer.normalize("a   b\tc\n"))
    }

    @Test
    fun `truncates to max length`() {
        val text = "中".repeat(250)
        val normalized = AsrTextNormalizer.normalize(text)
        assertEquals(AsrTextNormalizer.MAX_LENGTH, normalized.length)
        assertEquals(
            AsrTextNormalizer.MAX_LENGTH,
            normalized.codePointCount(0, normalized.length),
        )
    }

    @Test
    fun `meeting overload keeps long utterances past the default cap`() {
        val text = "中".repeat(1_500)
        val normalized = AsrTextNormalizer.normalize(text, 4_000)
        assertEquals(1_500, normalized.length)
        assertEquals(1_500, normalized.codePointCount(0, normalized.length))
        assertEquals(AsrTextNormalizer.MAX_LENGTH, AsrTextNormalizer.normalize(text).length)
    }

    @Test
    fun `custom max length still truncates and respects code points`() {
        val text = "😀".repeat(20)
        val normalized = AsrTextNormalizer.normalize(text, 5)
        assertEquals(5, normalized.codePointCount(0, normalized.length))
        assertEquals("😀".repeat(5), normalized)
    }

    @Test
    fun `blank and punctuation only are unusable`() {
        assertFalse(AsrTextNormalizer.isUsable(""))
        assertFalse(AsrTextNormalizer.isUsable("   "))
        assertFalse(AsrTextNormalizer.isUsable("，。！？…"))
        assertFalse(AsrTextNormalizer.isUsable("..."))
        assertFalse(AsrTextNormalizer.isUsable(" \n\t"))
    }

    @Test
    fun `pure interjections are unusable`() {
        assertFalse(AsrTextNormalizer.isUsable("嗯"))
        assertFalse(AsrTextNormalizer.isUsable("嗯嗯 啊"))
        assertFalse(AsrTextNormalizer.isUsable("啊？"))
        assertFalse(AsrTextNormalizer.isUsable("额，"))
    }

    @Test
    fun `interjection mixed with a command is usable`() {
        assertTrue(AsrTextNormalizer.isUsable("嗯，打开微信"))
        assertEquals("嗯，打开微信", AsrTextNormalizer.normalize("嗯 ， 打开 微信"))
    }

    @Test
    fun `english and digits remain usable`() {
        assertTrue(AsrTextNormalizer.isUsable("open WeChat"))
        assertTrue(AsrTextNormalizer.isUsable("12345"))
        assertEquals("open WeChat 123", AsrTextNormalizer.normalize(" open   WeChat  123 "))
    }

    @Test
    fun `single meaningful chinese character is usable`() {
        assertTrue(AsrTextNormalizer.isUsable("好"))
        assertEquals("好", AsrTextNormalizer.normalize(" 好 "))
    }
}
