package com.yyh.aiphone.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionFallbackPolicyTest {

    @Test
    fun `allows at most four screenshots per task`() {
        val policy = VisionFallbackPolicy()
        repeat(VisionFallbackPolicy.MAX_PER_TASK) {
            assertTrue(policy.canUse(VisionFallbackTrigger.ACTION_FAILURE))
            policy.onUsed(VisionFallbackTrigger.ACTION_FAILURE)
        }
        assertFalse(policy.canUse(VisionFallbackTrigger.ACTION_FAILURE))
        assertFalse(policy.canUse(VisionFallbackTrigger.EMPTY_TREE))
    }

    @Test
    fun `allows one attempt per stuck cycle`() {
        val policy = VisionFallbackPolicy()
        assertTrue(policy.canUse(VisionFallbackTrigger.STUCK))
        policy.onUsed(VisionFallbackTrigger.STUCK)
        assertFalse(policy.canUse(VisionFallbackTrigger.STUCK))

        policy.resetStuckCycle()
        assertTrue(policy.canUse(VisionFallbackTrigger.STUCK))
    }

    @Test
    fun `stuck cycle reset does not refill the task budget`() {
        val policy = VisionFallbackPolicy()
        repeat(VisionFallbackPolicy.MAX_PER_TASK) {
            policy.onUsed(VisionFallbackTrigger.ACTION_FAILURE)
        }
        policy.resetStuckCycle()
        assertFalse(policy.canUse(VisionFallbackTrigger.STUCK))
    }
}
