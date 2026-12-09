package com.yyh.aiphone.agent

/** Where a vision fallback request originated. */
enum class VisionFallbackTrigger {
    EMPTY_TREE,
    ACTION_FAILURE,
    STUCK,
    WAIT_LOOP,
}

/**
 * Per-task vision budget. At most [MAX_PER_TASK] screenshots are ever uploaded, and a stuck cycle
 * gets at most one attempt so repeated model turns cannot hammer the vision endpoint.
 */
class VisionFallbackPolicy {

    private var used = 0
    private var usedInStuckCycle = false

    val usedCount: Int
        get() = used

    fun canUse(trigger: VisionFallbackTrigger): Boolean =
        used < MAX_PER_TASK && (trigger != VisionFallbackTrigger.STUCK || !usedInStuckCycle)

    fun onUsed(trigger: VisionFallbackTrigger) {
        used++
        if (trigger == VisionFallbackTrigger.STUCK) usedInStuckCycle = true
    }

    fun resetStuckCycle() {
        usedInStuckCycle = false
    }

    companion object {
        const val MAX_PER_TASK = 4
    }
}
