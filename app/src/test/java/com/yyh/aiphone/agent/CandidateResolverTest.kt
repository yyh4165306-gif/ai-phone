package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CandidateResolverTest {

    @Test
    fun `build skips disabled and missing nodes and numbers candidates sequentially`() {
        val snapshot = snapshot(
            node(3, "张三", left = 0, top = 0),
            node(5, "", contentDescription = "张珊", left = 100, top = 100),
            node(9, "李四", enabled = false, left = 200, top = 200),
        )

        val candidates = CandidateResolver.build(listOf(3, 5, 9, 3, 99), snapshot)

        assertEquals(2, candidates.size)
        assertEquals(1, candidates[0].number)
        assertEquals(3, candidates[0].nodeId)
        assertEquals("张三", candidates[0].label)
        assertEquals(2, candidates[1].number)
        assertEquals(5, candidates[1].nodeId)
        assertEquals("张珊", candidates[1].label)
        assertEquals(0, candidates[0].bounds.left)
        assertEquals(100, candidates[1].bounds.left)
    }

    @Test
    fun `relocate prefers same id and same text`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 0, top = 0)),
        ).single()
        val current = snapshot(
            node(1, "张三", left = 800, top = 800),
            node(3, "张三", left = 20, top = 20),
        )

        val relocated = CandidateResolver.relocate(old, current)

        assertNotNull(relocated)
        assertEquals(3, relocated?.index)
    }

    @Test
    fun `relocate falls back to nearest exact text when ids changed`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(1, "张三", left = 900, top = 900),
            node(2, "张三", left = 120, top = 110),
            node(4, "张珊", left = 300, top = 300),
        )

        val relocated = CandidateResolver.relocate(old, current)

        assertNotNull(relocated)
        assertEquals(2, relocated?.index)
    }

    @Test
    fun `relocate never uses substring matching for a different name`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(1, "张三丰", left = 100, top = 100),
            node(2, "张三（好友）", left = 110, top = 100),
        )

        assertNull(CandidateResolver.relocate(old, current))
    }

    @Test
    fun `relocate follows the nearest same-name node even when its index is reused elsewhere`() {
        val old = CandidateResolver.build(
            listOf(7),
            snapshot(node(7, "张三", left = 10, top = 55)),
        ).single()
        val current = snapshot(
            // The old index 7 now belongs to another "张三" far away; index 2 is the original.
            node(7, "张三", left = 800, top = 800),
            node(2, "张三", left = 20, top = 55),
        )

        val relocated = CandidateResolver.relocate(old, current)

        assertNotNull(relocated)
        assertEquals(2, relocated?.index)
    }

    @Test
    fun `relocate rejects an exact match that moved too far away`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(2, "张三", left = 900, top = 900),
        )

        assertNull(CandidateResolver.relocate(old, current))
    }

    @Test
    fun `relocate returns null when the page no longer contains the candidate`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(1, "李四", left = 100, top = 100),
            node(2, "王五", left = 200, top = 200),
        )

        assertNull(CandidateResolver.relocate(old, current))
    }

    @Test
    fun `build caps candidates at four`() {
        val snapshot = snapshot(
            *(1..6).map { index -> node(index, "候选$index", left = index * 10) }.toTypedArray(),
        )

        val candidates = CandidateResolver.build((1..6).toList(), snapshot)

        assertEquals(CandidateResolver.MAX_CANDIDATES, candidates.size)
        assertEquals(listOf(1, 2, 3, 4), candidates.map { it.number })
        assertEquals(listOf(1, 2, 3, 4), candidates.map { it.nodeId })
    }

    @Test
    fun `relocate falls back to exact text when the same id changed its label`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(3, "张三丰", left = 100, top = 100),
            node(7, "张三", left = 220, top = 100),
        )

        val relocated = CandidateResolver.relocate(old, current)

        assertNotNull(relocated)
        assertEquals(7, relocated?.index)
    }

    @Test
    fun `relocate ignores a disabled match`() {
        val old = CandidateResolver.build(
            listOf(3),
            snapshot(node(3, "张三", left = 100, top = 100)),
        ).single()
        val current = snapshot(
            node(3, "张三", enabled = false, left = 100, top = 100),
            node(4, "张三", enabled = false, left = 120, top = 120),
        )

        assertNull(CandidateResolver.relocate(old, current))
    }

    private fun snapshot(vararg nodes: UiNode): ScreenSnapshot = ScreenSnapshot(
        packageName = "com.tencent.mm",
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
        contentDescription: String = "",
        enabled: Boolean = true,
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
            className = "android.widget.TextView",
            clickable = true,
            longClickable = false,
            editable = false,
            scrollable = false,
            checkable = false,
            checked = false,
            enabled = enabled,
            password = false,
            selected = false,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            centerX = centerX,
            centerY = centerY,
            normX = norm(centerX, 1000),
            normY = norm(centerY, 2000),
            contentDescription = contentDescription,
        )
    }

    private fun norm(value: Int, size: Int): Int =
        ((value.toLong() * 999L) / (size - 1)).toInt().coerceIn(0, 999)
}
