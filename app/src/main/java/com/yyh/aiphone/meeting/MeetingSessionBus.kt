package com.yyh.aiphone.meeting

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide live meeting state.
 *
 * The foreground service writes phase/elapsed information here and the (future) meeting UI reads
 * it. A null state means no meeting has run in this process. The bus intentionally holds no
 * transcript/audio data, only the lightweight [MeetingSessionState] summary.
 */
object MeetingSessionBus {

    private val _state = MutableStateFlow<MeetingSessionState?>(null)

    val state: StateFlow<MeetingSessionState?> = _state.asStateFlow()

    /** True while a meeting is preparing, recording, paused or being finalized. */
    val isActive: Boolean
        get() = isActivePhase(_state.value?.phase)

    /** Replaces the current state. */
    fun update(state: MeetingSessionState) {
        _state.value = state
    }

    /**
     * Atomically transforms the current state. Return null to clear the bus, e.g. after a
     * cancelled meeting.
     */
    fun update(transform: (MeetingSessionState?) -> MeetingSessionState?) {
        _state.update(transform)
    }

    fun clear() {
        _state.value = null
    }

    fun isActivePhase(phase: MeetingPhase?): Boolean = when (phase) {
        MeetingPhase.PREPARING,
        MeetingPhase.RECORDING,
        MeetingPhase.PAUSED,
        MeetingPhase.FINALIZING,
        -> true

        else -> false
    }
}
