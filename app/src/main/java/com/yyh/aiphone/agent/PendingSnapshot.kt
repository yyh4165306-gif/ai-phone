package com.yyh.aiphone.agent

/**
 * A snapshot queued for the next agent iteration. It expires quickly so a tree captured before a
 * human pause is never reused to tap a page that has since changed.
 */
class PendingSnapshot(
    val snapshot: ScreenSnapshot,
    val capturedAtMillis: Long,
) {

    fun isFresh(
        nowMillis: Long,
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MS,
    ): Boolean {
        if (nowMillis < capturedAtMillis) return false
        return nowMillis - capturedAtMillis <= maxAgeMillis
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 2500L
    }
}
