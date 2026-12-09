package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchChoicePromoterTest {

    @Test
    fun `map search prefers parenthesized branch names and keeps node text labels`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场(绵阳涪城店)"),
            node(2, "万达广场-SOHO"),
            node(3, "绵阳经开万达广场"),
            node(4, "万达广场（高新店）"),
            node(5, "万达广场停车场"),
            node(6, "万达广场", enabled = false),
            node(7, "万达广场输入框", editable = true),
            node(8, "万达广场文字", clickable = false),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(2),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        val choose = promoted as AgentAction.Choose
        assertEquals(listOf(1, 4), choose.ids)
        assertTrue(choose.reason.contains("万达广场"))

        val candidates = CandidateResolver.build(choose.ids, snapshot)
        assertEquals("万达广场(绵阳涪城店)", candidates[0].label)
        assertEquals("万达广场（高新店）", candidates[1].label)
    }

    @Test
    fun `map search ignores chip html and address when two branches exist`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场"),
            node(2, "万达广场(绵阳涪城店)"),
            node(3, "<font size=&quot;12&quot;>万达广场</font>"),
            node(4, "花园路9号绵阳万达广场负一楼永辉"),
            node(5, "万达广场（高新店）"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(2),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(2, 5), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `single branch plus address does not create a bogus choice`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场"),
            node(2, "万达广场(绵阳涪城店)"),
            node(3, "<font>万达广场</font>"),
            node(4, "花园路9号绵阳万达广场负一楼永辉"),
        )

        val action = AgentAction.Tap(2)
        val promoted = SearchChoicePromoter.promote(
            action = action,
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertEquals(action, promoted)
    }

    @Test
    fun `map search without parentheses uses multiple startsWith labels`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场"),
            node(2, "<font>万达广场</font>"),
            node(3, "花园路9号绵阳万达广场负一楼永辉"),
            node(4, "万达广场-SOHO"),
            node(5, "万达广场停车场"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(4),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(4, 5), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `map search deduplicates normalized text`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场-SOHO"),
            node(2, " 万达广场 - SOHO "),
            node(3, "万达广场（高新店）"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(1),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(1, 3), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `map search without multiple containing results leaves the tap unchanged`() {
        val snapshot = snapshot(
            "com.baidu.BaiduMap",
            node(1, "万达广场"),
            node(2, "万达广场-SOHO", enabled = false),
        )

        val action = AgentAction.Tap(1)
        val promoted = SearchChoicePromoter.promote(
            action = action,
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.baidu.BaiduMap", "万达广场"),
        )

        assertEquals(action, promoted)
    }

    @Test
    fun `map search falls back to non address containing labels`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "万达广场"),
            node(2, "绵阳经开万达广场"),
            node(3, "高新万达广场"),
            node(4, "花园路9号万达广场"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(2),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        // Neither label starts with the query; the address-like label is still rejected.
        assertEquals(listOf(2, 3), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `map search rejects garbage words and password nodes`() {
        val snapshot = snapshot(
            "com.autonavi.minimap",
            node(1, "html 万达广场(店一)"),
            node(2, "万达广场(店二)"),
            node(3, "万达广场(店三)", password = true),
            node(4, "万达广场(店四)"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(2),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(2, 4), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `map choices are capped at four`() {
        val branches = listOf(
            "万达广场(店一)",
            "万达广场(店二)",
            "万达广场(店三)",
            "万达广场(店四)",
            "万达广场(店五)",
        )
        val snapshot = snapshot(
            "com.autonavi.minimap",
            *branches.mapIndexed { index, text -> node(index + 1, text) }.toTypedArray(),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(1),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(1, 2, 3, 4), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `wechat substring names do not trigger a choice`() {
        val snapshot = snapshot(
            "com.tencent.mm",
            node(1, "张三"),
            node(2, "张三的群聊"),
            node(3, "张三的公众号"),
        )

        val action = AgentAction.Tap(1)
        val promoted = SearchChoicePromoter.promote(
            action = action,
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.tencent.mm", "张三"),
        )

        assertEquals(action, promoted)
    }

    @Test
    fun `wechat keeps the exact duplicate nickname rule`() {
        val snapshot = snapshot(
            "com.tencent.mm",
            node(1, "张三"),
            node(2, "张三"),
            node(3, "张三的群聊"),
        )

        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(1),
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.tencent.mm", "张三"),
        )

        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(1, 2), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `chat input context does not promote even with duplicate names`() {
        val snapshot = snapshot(
            "com.tencent.mm",
            node(1, "张三"),
            node(2, "张三"),
        )

        val action = AgentAction.Tap(1)
        val promoted = SearchChoicePromoter.promote(
            action = action,
            snapshot = snapshot,
            afterSearchInput = false,
            context = null,
        )

        assertEquals(action, promoted)
    }

    @Test
    fun `map context does not leak into another foreground package`() {
        val snapshot = snapshot(
            "com.tencent.mm",
            node(1, "万达广场"),
            node(2, "万达广场-SOHO"),
        )

        val action = AgentAction.Tap(1)
        val promoted = SearchChoicePromoter.promote(
            action = action,
            snapshot = snapshot,
            afterSearchInput = true,
            context = SearchInputContext("com.autonavi.minimap", "万达广场"),
        )

        assertEquals(action, promoted)
    }

    private fun snapshot(packageName: String, vararg nodes: UiNode): ScreenSnapshot =
        ScreenSnapshot(
            packageName = packageName,
            windowClassName = "android.widget.FrameLayout",
            width = 1000,
            height = 2000,
            nodes = nodes.toList(),
            truncated = false,
            timestampMillis = 0L,
        )

    private fun node(
        index: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        enabled: Boolean = true,
        password: Boolean = false,
        left: Int = 0,
        top: Int = 0,
        right: Int = 200,
        bottom: Int = 100,
    ): UiNode {
        val centerX = (left + right) / 2
        val centerY = (top + bottom) / 2
        return UiNode(
            index = index,
            text = text,
            className = if (editable) "android.widget.EditText" else "android.widget.TextView",
            clickable = clickable,
            longClickable = false,
            editable = editable,
            scrollable = false,
            checkable = false,
            checked = false,
            enabled = enabled,
            password = password,
            selected = false,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            centerX = centerX,
            centerY = centerY,
            normX = norm(centerX, 1000),
            normY = norm(centerY, 2000),
        )
    }

    private fun norm(value: Int, size: Int): Int =
        ((value.toLong() * 999L) / (size - 1)).toInt().coerceIn(0, 999)
}
