package com.yyh.aiphone.agent

/**
 * Counts consecutive successful [AgentAction.Wait] actions. Wait is deliberately excluded from the
 * normal `expectsChange` stuck detection, so this guard stops a model that keeps waiting forever on
 * a loading screen. Any executed non-Wait action resets the counter.
 */
class ConsecutiveWaitGuard(
    private val threshold: Int = MAX_CONSECUTIVE_WAITS,
) {

    var consecutiveWaits: Int = 0
        private set

    fun observe(action: AgentAction, success: Boolean) {
        if (action !is AgentAction.Wait) {
            consecutiveWaits = 0
            return
        }
        if (success) consecutiveWaits++
    }

    fun reset() {
        consecutiveWaits = 0
    }

    fun reachedThreshold(): Boolean = consecutiveWaits >= threshold

    companion object {
        const val MAX_CONSECUTIVE_WAITS = 4
    }
}
