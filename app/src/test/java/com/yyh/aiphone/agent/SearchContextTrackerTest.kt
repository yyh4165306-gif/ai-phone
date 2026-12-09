package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchContextTrackerTest {

    @Test
    fun `context survives search submit tap and promotes the later result tap`() {
        val tracker = SearchContextTracker()
        tracker.start("万达广场", AMAP)

        // Step: tap the search submit button. The page has no result matches yet.
        val searchPage = snapshot(AMAP, node(18, "搜索"))
        val searchTap = AgentAction.Tap(18)
        val activeBeforeSearch = tracker.active(AMAP)
        assertNotNull(activeBeforeSearch)
        val notPromoted = SearchChoicePromoter.promote(
            action = searchTap,
            snapshot = searchPage,
            afterSearchInput = activeBeforeSearch != null,
            context = activeBeforeSearch,
        )
        assertEquals(searchTap, notPromoted)
        tracker.consumeAction()
        assertTrue(tracker.isActive)

        // Step: the result page has multiple branch names containing the original query.
        val resultPage = snapshot(
            AMAP,
            node(37, "万达广场(绵阳涪城店)"),
            node(38, "万达广场-SOHO"),
            node(39, "绵阳经开万达广场"),
        )
        val activeBeforeResult = tracker.active(AMAP)
        assertNotNull(activeBeforeResult)
        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(37),
            snapshot = resultPage,
            afterSearchInput = activeBeforeResult != null,
            context = activeBeforeResult,
        )
        assertTrue(promoted is AgentAction.Choose)
        assertEquals(listOf(37, 38), (promoted as AgentAction.Choose).ids)
    }

    @Test
    fun `wait does not clear the context and a later result tap still promotes`() {
        val tracker = SearchContextTracker()
        tracker.start("万达广场", AMAP)

        // Wait consumes one of the three actions without clearing the context.
        tracker.consumeAction()
        assertTrue(tracker.isActive)
        assertEquals(2, tracker.actionsRemaining)

        val resultPage = snapshot(
            AMAP,
            node(1, "万达广场(绵阳涪城店)"),
            node(2, "万达广场-SOHO"),
        )
        val active = tracker.active(AMAP)
        val promoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(1),
            snapshot = resultPage,
            afterSearchInput = active != null,
            context = active,
        )
        assertTrue(promoted is AgentAction.Choose)
    }

    @Test
    fun `a tap with no matching results keeps the context`() {
        val tracker = SearchContextTracker()
        tracker.start("万达广场", AMAP)

        val active = tracker.active(AMAP)
        val notPromoted = SearchChoicePromoter.promote(
            action = AgentAction.Tap(18),
            snapshot = snapshot(AMAP, node(18, "搜索")),
            afterSearchInput = active != null,
            context = active,
        )
        assertEquals(AgentAction.Tap(18), notPromoted)

        tracker.consumeAction()
        assertTrue(tracker.isActive)
        assertNotNull(tracker.active(AMAP))
    }

    @Test
    fun `blank query never starts a context and a custom budget expires on time`() {
        val tracker = SearchContextTracker(maxActions = 1)
        tracker.start("   ", AMAP)
        assertFalse(tracker.isActive)
        assertNull(tracker.active(AMAP))

        tracker.start("万达广场", AMAP)
        assertTrue(tracker.isActive)
        tracker.consumeAction()
        assertFalse(tracker.isActive)
        assertEquals(0, tracker.actionsRemaining)
    }

    @Test
    fun `foreground package change clears the context`() {
        val tracker = SearchContextTracker()
        tracker.start("万达广场", AMAP)

        assertNull(tracker.active("com.tencent.mm"))
        assertFalse(tracker.isActive)
        assertNull(tracker.active(AMAP))
    }

    @Test
    fun `context expires after three consumed actions`() {
        val tracker = SearchContextTracker()
        tracker.start("万达广场", AMAP)

        tracker.consumeAction()
        tracker.consumeAction()
        assertTrue(tracker.isActive)
        tracker.consumeAction()
        assertFalse(tracker.isActive)
        assertNull(tracker.active(AMAP))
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

    private fun node(index: Int, text: String): UiNode = UiNode(
        index = index,
        text = text,
        className = "android.widget.TextView",
        clickable = true,
        longClickable = false,
        editable = false,
        scrollable = false,
        checkable = false,
        checked = false,
        enabled = true,
        password = false,
        selected = false,
        left = 0,
        top = 0,
        right = 200,
        bottom = 100,
        centerX = 100,
        centerY = 50,
        normX = norm(100, 1000),
        normY = norm(50, 2000),
    )

    private fun norm(value: Int, size: Int): Int =
        ((value.toLong() * 999L) / (size - 1)).toInt().coerceIn(0, 999)

    private companion object {
        const val AMAP = "com.autonavi.minimap"
    }
}
