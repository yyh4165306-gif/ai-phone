package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PinyinSearchTest {

    @Test
    fun `normalizes tones spaces and punctuation into continuous pinyin`() {
        assertEquals(
            "wenshuipingzouzou",
            PinyinSearch.convert("温水瓶奏奏") { "wēn shuǐ píng zòu zòu" },
        )
        assertEquals(
            "nver",
            PinyinSearch.convert("女儿") { "nǚ ér" },
        )
        assertEquals(
            "lvxing",
            PinyinSearch.convert("旅行") { "lü xíng" },
        )
        assertEquals(
            "zhangsan123",
            PinyinSearch.convert("张三123") { "zhāng sān 123" },
        )
    }

    @Test
    fun `conversion failure and empty results return null`() {
        assertNull(PinyinSearch.convert("温水瓶奏奏") { null })
        assertNull(PinyinSearch.convert("温水瓶奏奏") { "" })
        assertNull(PinyinSearch.convert("   ") { "wen" })
        assertNull(PinyinSearch.normalize(" ,.!?'"))
    }

    @Test
    fun `search inputs in whitelisted apps are detected`() {
        assertTrue(
            PinyinSearch.isSearchInput(
                packageName = "com.tencent.mm",
                viewId = "com.tencent.mm:id/search_input",
                nodeText = "",
                hint = "搜索",
                contentDescription = "",
            ),
        )
        assertTrue(
            PinyinSearch.isSearchInput(
                packageName = "com.autonavi.minimap",
                viewId = "",
                nodeText = "",
                hint = "搜索地点",
                contentDescription = "",
            ),
        )
        assertTrue(
            PinyinSearch.isSearchInput(
                packageName = "com.google.android.apps.maps",
                viewId = "",
                nodeText = "",
                hint = "",
                contentDescription = "Query",
            ),
        )
        assertFalse(
            PinyinSearch.isSearchInput(
                packageName = "com.example.app",
                viewId = "search_input",
                nodeText = "",
                hint = "搜索",
                contentDescription = "",
            ),
        )
    }

    @Test
    fun `chat labels suppress conversion without a strong search resource id`() {
        assertFalse(
            PinyinSearch.isSearchInput(
                packageName = "com.tencent.mm",
                viewId = "com.tencent.mm:id/chat_input",
                nodeText = "",
                hint = "发送消息",
                contentDescription = "",
            ),
        )
        assertFalse(
            PinyinSearch.isSearchInput(
                packageName = "com.tencent.mm",
                viewId = "",
                nodeText = "搜索消息",
                hint = "",
                contentDescription = "回复",
            ),
        )
        // A search resource id is strong evidence even when the hint mentions messages.
        assertTrue(
            PinyinSearch.isSearchInput(
                packageName = "com.tencent.mm",
                viewId = "com.tencent.mm:id/search_edit",
                nodeText = "",
                hint = "搜索消息",
                contentDescription = "",
            ),
        )
    }

    @Test
    fun `resolve converts auto search input and reports the written value`() {
        val result = PinyinSearch.resolveInputText(
            text = "温水瓶奏奏",
            pinyinOverride = null,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/search_input",
            nodeText = "",
            hint = "搜索",
            contentDescription = "",
        ) { "wēn shuǐ píng zòu zòu" }

        assertEquals("wenshuipingzouzou", result.text)
        assertTrue(result.converted)
        assertTrue(result.searchInput)
    }

    @Test
    fun `resolve leaves chat input unchanged`() {
        val result = PinyinSearch.resolveInputText(
            text = "你好",
            pinyinOverride = null,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/chat_input",
            nodeText = "",
            hint = "发送消息",
            contentDescription = "",
        ) { "ni hao" }

        assertEquals("你好", result.text)
        assertFalse(result.converted)
        assertFalse(result.searchInput)
    }

    @Test
    fun `pinyin override forces or forbids conversion`() {
        val forced = PinyinSearch.resolveInputText(
            text = "你好",
            pinyinOverride = true,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/chat_input",
            nodeText = "",
            hint = "发送消息",
            contentDescription = "",
        ) { "ni hao" }
        assertEquals("nihao", forced.text)
        assertTrue(forced.converted)

        val forbidden = PinyinSearch.resolveInputText(
            text = "温水瓶奏奏",
            pinyinOverride = false,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/search_input",
            nodeText = "",
            hint = "搜索",
            contentDescription = "",
        ) { "wenshuipingzouzou" }
        assertEquals("温水瓶奏奏", forbidden.text)
        assertFalse(forbidden.converted)
        assertTrue(forbidden.searchInput)
    }

    @Test
    fun `conversion failure falls back to the original text`() {
        val result = PinyinSearch.resolveInputText(
            text = "温水瓶奏奏",
            pinyinOverride = null,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/search_input",
            nodeText = "",
            hint = "搜索",
            contentDescription = "",
        ) { null }

        assertEquals("温水瓶奏奏", result.text)
        assertFalse(result.converted)
        assertTrue(result.searchInput)
    }

    @Test
    fun `blank text or unchanged transliteration reports no conversion`() {
        val blank = PinyinSearch.resolveInputText(
            text = "",
            pinyinOverride = true,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/search_input",
            nodeText = "",
            hint = "搜索",
            contentDescription = "",
        ) { "kong" }
        assertEquals("", blank.text)
        assertFalse(blank.converted)
        assertTrue(blank.searchInput)

        val unchanged = PinyinSearch.resolveInputText(
            text = "abc",
            pinyinOverride = true,
            packageName = "com.tencent.mm",
            viewId = "com.tencent.mm:id/search_input",
            nodeText = "",
            hint = "搜索",
            contentDescription = "",
        ) { "abc" }
        assertEquals("abc", unchanged.text)
        assertFalse(unchanged.converted)
    }

    @Test
    fun `empty live fields fall back to the snapshot search placeholder`() {
        // Amap: the live EditText reports no text/hint/viewId, while the snapshot node captured
        // from the container carries the search placeholder.
        val live = InputEvidence(packageName = "com.autonavi.minimap")
        val target = InputEvidence(
            packageName = "com.autonavi.minimap",
            text = "查找地点、公交、地铁",
        )

        val result = PinyinSearch.resolveInputText(
            text = "万达广场",
            pinyinOverride = null,
            live = live,
            target = target,
        ) { "wan da guang chang" }

        assertEquals("wandaguangchang", result.text)
        assertTrue(result.converted)
        assertTrue(result.searchInput)
    }

    @Test
    fun `snapshot fallback still rejects a WeChat chat input`() {
        val live = InputEvidence(
            packageName = "com.tencent.mm",
            hint = "可按住 转文字",
        )
        val target = InputEvidence(
            packageName = "com.tencent.mm",
            text = "可按住 转文字",
        )

        val result = PinyinSearch.resolveInputText(
            text = "你好",
            pinyinOverride = null,
            live = live,
            target = target,
        ) { "ni hao" }

        assertEquals("你好", result.text)
        assertFalse(result.converted)
        assertFalse(result.searchInput)
    }

    @Test
    fun `non blank live text is not overridden by a snapshot search label`() {
        val live = InputEvidence(
            packageName = "com.tencent.mm",
            text = "可按住 转文字",
        )
        val target = InputEvidence(
            packageName = "com.tencent.mm",
            text = "查找地点、公交、地铁",
        )

        val result = PinyinSearch.resolveInputText(
            text = "你好",
            pinyinOverride = null,
            live = live,
            target = target,
        ) { "ni hao" }

        assertEquals("你好", result.text)
        assertFalse(result.converted)
        assertFalse(result.searchInput)
    }
}
