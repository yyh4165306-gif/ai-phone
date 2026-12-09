package com.yyh.aiphone.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingSnapshotTest {

    @Test
    fun `a recent pending snapshot is fresh`() {
        val pending = PendingSnapshot(snapshot(), capturedAtMillis = 1_000L)
        assertTrue(pending.isFresh(1_000L))
        assertTrue(pending.isFresh(1_000L + PendingSnapshot.DEFAULT_MAX_AGE_MS))
    }

    @Test
    fun `an old pending snapshot is stale after a human pause`() {
        val pending = PendingSnapshot(snapshot(), capturedAtMillis = 1_000L)
        assertFalse(
            pending.isFresh(1_000L + PendingSnapshot.DEFAULT_MAX_AGE_MS + 1L),
        )
    }

    @Test
    fun `non monotonic timestamps are treated as stale`() {
        val pending = PendingSnapshot(snapshot(), capturedAtMillis = 2_000L)
        assertFalse(pending.isFresh(1_999L))
    }

    private fun snapshot(): ScreenSnapshot = ScreenSnapshot(
        packageName = "com.tencent.mm",
        windowClassName = null,
        width = 1000,
        height = 2000,
        nodes = emptyList(),
        truncated = false,
        timestampMillis = 0L,
    )
}
