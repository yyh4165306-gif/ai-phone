package com.yyh.aiphone.ui.hub

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.meeting.MeetingModelRegistry
import com.yyh.aiphone.meeting.MeetingSessionBus
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Read-only dashboard state. It never starts a service or downloads a model; the meeting list
 * flow only re-scans existing files.
 */
class FeatureHubViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AiPhoneApp

    val session = MeetingSessionBus.state

    val meetings = app.meetingRepository.listMeetings()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /** Number of primary meeting models currently installed. */
    val readyModelCount: StateFlow<Int> = combine(
        MeetingModelRegistry.primaryModelKinds.map { app.meetingModelRegistry.status(it) },
    ) { statuses ->
        statuses.count { it.isReady }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MeetingModelRegistry.primaryModelKinds.count {
            app.meetingModelRegistry.isReady(it)
        },
    )

    val diarizationReady: StateFlow<Boolean> = app.diarizationModelManager.status
        .map { it.isReady }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = app.diarizationModelManager.isReady(),
        )
}
