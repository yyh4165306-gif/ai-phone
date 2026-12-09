package com.yyh.aiphone.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsecutiveWaitGuardTest {

    @Test
    fun `a single successful wait stays below the threshold`() {
        val guard = ConsecutiveWaitGuard()
        guard.observe(AgentAction.Wait(800), success = true)
        assertEquals(1, guard.consecutiveWaits)
        assertFalse(guard.reachedThreshold())

        guard.observe(AgentAction.Wait(1500), success = true)
        assertFalse(guard.reachedThreshold())
    }

    @Test
    fun `four consecutive successful waits reach the threshold`() {
        val guard = ConsecutiveWaitGuard()
        repeat(ConsecutiveWaitGuard.MAX_CONSECUTIVE_WAITS - 1) {
            guard.observe(AgentAction.Wait(1500), success = true)
            assertFalse(guard.reachedThreshold())
        }
        guard.observe(AgentAction.Wait(1500), success = true)
        assertTrue(guard.reachedThreshold())
    }

    @Test
    fun `any non wait action resets the counter`() {
        val guard = ConsecutiveWaitGuard()
        repeat(3) { guard.observe(AgentAction.Wait(1500), success = true) }
        assertEquals(3, guard.consecutiveWaits)

        guard.observe(AgentAction.Tap(3), success = true)
        assertEquals(0, guard.consecutiveWaits)
        assertFalse(guard.reachedThreshold())
    }

    @Test
    fun `a failed non wait action also resets the counter`() {
        val guard = ConsecutiveWaitGuard()
        repeat(3) { guard.observe(AgentAction.Wait(1500), success = true) }

        guard.observe(AgentAction.Tap(3), success = false)

        assertEquals(0, guard.consecutiveWaits)
        assertFalse(guard.reachedThreshold())
    }

    @Test
    fun `failed wait does not increment and explicit reset clears`() {
        val guard = ConsecutiveWaitGuard()
        guard.observe(AgentAction.Wait(1500), success = true)
        guard.observe(AgentAction.Wait(1500), success = false)
        assertEquals(1, guard.consecutiveWaits)

        guard.reset()
        assertEquals(0, guard.consecutiveWaits)
        assertFalse(guard.reachedThreshold())
    }
}
