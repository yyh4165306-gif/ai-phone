package com.yyh.aiphone.meeting

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingSessionBusTest {

    @After
    fun tearDown() {
        MeetingSessionBus.clear()
    }

    @Test
    fun `active phases cover preparing through finalizing`() {
        listOf(
            MeetingPhase.PREPARING,
            MeetingPhase.RECORDING,
            MeetingPhase.PAUSED,
            MeetingPhase.FINALIZING,
        ).forEach { phase ->
            assertTrue("$phase should be active", MeetingSessionBus.isActivePhase(phase))
        }
        listOf(
            MeetingPhase.IDLE,
            MeetingPhase.COMPLETED,
            MeetingPhase.FAILED,
            MeetingPhase.CANCELLED,
            null,
        ).forEach { phase ->
            assertFalse("$phase should be inactive", MeetingSessionBus.isActivePhase(phase))
        }
    }

    @Test
    fun `state updates and clears`() {
        assertFalse(MeetingSessionBus.isActive)
        MeetingSessionBus.update(
            MeetingSessionState(
                meetingId = "m1",
                phase = MeetingPhase.RECORDING,
                elapsedMs = 1_000L,
            ),
        )
        assertTrue(MeetingSessionBus.isActive)
        assertEquals(1_000L, MeetingSessionBus.state.value?.elapsedMs)

        MeetingSessionBus.update { current ->
            current?.copy(elapsedMs = 2_000L, phase = MeetingPhase.PAUSED)
        }
        assertEquals(2_000L, MeetingSessionBus.state.value?.elapsedMs)
        assertTrue(MeetingSessionBus.isActive)

        MeetingSessionBus.clear()
        assertNull(MeetingSessionBus.state.value)
        assertFalse(MeetingSessionBus.isActive)
    }
}
