package com.yyh.aiphone.ui

import com.yyh.aiphone.debug.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Visual state of the accessibility overlay. */
enum class OverlayMode { IDLE, RUNNING, WAITING_HUMAN, WAITING_CHOICE, DONE, ERROR }

/**
 * Immutable overlay state shared by the accessibility service, the floating ball and the settings
 * screen. [steps] is bounded so the panel never grows without limit.
 */
data class OverlayState(
    val mode: OverlayMode = OverlayMode.IDLE,
    val title: String = "待机",
    val detail: String = "",
    val steps: List<String> = emptyList(),
)

/**
 * Single source of truth for overlay status. All methods are safe to call from any thread because
 * the backing [MutableStateFlow] applies updates atomically.
 */
object OverlayStatusBus {

    const val MAX_STEPS = 12

    private val _state = MutableStateFlow(OverlayState())
    val state: StateFlow<OverlayState> = _state.asStateFlow()

    fun update(
        mode: OverlayMode = _state.value.mode,
        title: String = _state.value.title,
        detail: String = "",
        steps: List<String> = _state.value.steps,
    ) {
        _state.update {
            OverlayState(
                mode = mode,
                title = title,
                detail = detail,
                steps = steps.takeLast(MAX_STEPS),
            )
        }
        // Keep the log quiet except for real failures, which are worth diagnosing.
        if (mode == OverlayMode.ERROR) {
            AppLog.e("Overlay", "ERROR $title${if (detail.isBlank()) "" else ": $detail"}")
        }
    }

    fun appendStep(step: String) {
        if (step.isBlank()) return
        _state.update { current ->
            current.copy(steps = (current.steps + step).takeLast(MAX_STEPS))
        }
    }

    fun reset() {
        _state.value = OverlayState()
    }
}
