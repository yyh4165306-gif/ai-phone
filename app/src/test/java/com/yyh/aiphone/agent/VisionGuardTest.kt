package com.yyh.aiphone.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionGuardTest {

    @Test
    fun `vision interactions without a package are unsafe`() {
        val snapshot = snapshot(source = "vision", packageName = null)
        assertTrue(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.Tap(1)))
        assertTrue(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.TapXy(500, 500)))
        assertTrue(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.Input(1, "你好")))
        assertTrue(
            VisionGuard.isUnsafeVisionInteraction(
                snapshot,
                AgentAction.Swipe(500, 800, 500, 200),
            ),
        )
    }

    @Test
    fun `vision with a confirmed package allows coordinate actions`() {
        val snapshot = snapshot(source = "vision", packageName = "com.tencent.mm")
        assertFalse(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.Tap(1)))
        assertFalse(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.TapXy(500, 500)))
        assertFalse(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.Input(1, "你好")))
    }

    @Test
    fun `accessibility snapshots are not affected by the vision rule`() {
        val snapshot = snapshot(source = "accessibility", packageName = null)
        assertFalse(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.Tap(1)))
        assertFalse(VisionGuard.isUnsafeVisionInteraction(snapshot, AgentAction.TapXy(500, 500)))
    }

    private fun snapshot(source: String, packageName: String?): ScreenSnapshot =
        ScreenSnapshot(
            packageName = packageName,
            windowClassName = null,
            width = 1000,
            height = 2000,
            nodes = emptyList(),
            truncated = false,
            timestampMillis = 0L,
            source = source,
        )
}
