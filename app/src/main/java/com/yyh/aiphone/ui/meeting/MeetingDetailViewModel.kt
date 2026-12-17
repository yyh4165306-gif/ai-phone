package com.yyh.aiphone.ui.meeting

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.meeting.MeetingMeta
import com.yyh.aiphone.meeting.MeetingModelKind
import com.yyh.aiphone.meeting.MeetingRepository
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingTranscript
import com.yyh.aiphone.meeting.SummaryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loaded meeting detail plus UI-only action state. */
data class MeetingDetailUiState(
    val meetingId: String = "",
    val loading: Boolean = true,
    val meta: MeetingMeta? = null,
    val transcript: MeetingTranscript? = null,
    val summary: String? = null,
    val error: String? = null,
    val regenerating: Boolean = false,
    val reprocessing: Boolean = false,
    val flagshipReady: Boolean = false,
    val deleting: Boolean = false,
    val deleted: Boolean = false,
    val message: String? = null,
)

/**
 * Loads persisted meeting data off the main thread and exposes explicit actions. Regeneration
 * only calls the summary service; audio and transcripts are never reprocessed here.
 */
class MeetingDetailViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AiPhoneApp

    private val _state = MutableStateFlow(MeetingDetailUiState())
    val state: StateFlow<MeetingDetailUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    fun load(meetingId: String) {
        if (!MeetingRepository.isValidMeetingId(meetingId)) {
            loadJob?.cancel()
            loadJob = null
            _state.value = MeetingDetailUiState(
                meetingId = meetingId,
                loading = false,
                error = "会议 ID 无效",
            )
            return
        }
        if (_state.value.meetingId != meetingId) {
            _state.value = MeetingDetailUiState(meetingId = meetingId, loading = true)
        } else {
            _state.update { it.copy(deleted = false) }
        }
        reload(showLoading = _state.value.meta == null)
    }

    /** Polling/refresh entry used while the processor is finalizing. Skips concurrent loads. */
    fun refresh() {
        if (loadJob?.isActive == true) return
        reload(showLoading = false)
    }

    fun renameSpeaker(speakerId: Int, displayName: String) {
        val id = _state.value.meetingId
        if (id.isBlank()) return
        viewModelScope.launch {
            val renamed = withContext(Dispatchers.IO) {
                app.meetingRepository.renameSpeaker(id, speakerId, displayName)
            }
            _state.update {
                it.copy(message = if (renamed) "说话人已重命名" else "重命名失败")
            }
            if (renamed) reload(showLoading = false)
        }
    }

    fun deleteAudio() {
        val id = _state.value.meetingId
        if (id.isBlank()) return
        if (MeetingSessionBus.isActivePhase(_state.value.meta?.phase)) {
            _state.update { it.copy(message = "会议仍在录制或整理，结束后才能删除音频") }
            return
        }
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                app.meetingRepository.deleteAudio(id)
            }
            _state.update {
                it.copy(
                    message = if (deleted) {
                        "音频已删除，转写和纪要已保留"
                    } else {
                        "删除音频失败"
                    },
                )
            }
            if (deleted) reload(showLoading = false)
        }
    }

    fun deleteMeeting() {
        val id = _state.value.meetingId
        if (id.isBlank() || _state.value.deleting) return
        if (MeetingSessionBus.isActivePhase(_state.value.meta?.phase)) {
            _state.update { it.copy(message = "会议仍在录制或整理，结束后才能删除整场会议") }
            return
        }
        _state.update { it.copy(deleting = true) }
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                app.meetingRepository.deleteMeeting(id)
            }
            if (deleted) {
                _state.update { it.copy(deleting = false, deleted = true) }
            } else {
                _state.update {
                    it.copy(deleting = false, message = "删除会议失败")
                }
            }
        }
    }

    fun regenerateSummary() {
        val id = _state.value.meetingId
        if (id.isBlank() || _state.value.regenerating) return
        _state.update { it.copy(regenerating = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                app.meetingProcessor.regenerateSummary(id)
            }
            val message = when (result) {
                is SummaryResult.Ready -> "会议纪要已生成"
                SummaryResult.NotConfigured -> "未配置模型 API，请先在手机助手设置中填写"
                SummaryResult.EmptyTranscript -> "没有可总结的转写内容"
                is SummaryResult.Failed -> "生成纪要失败：${result.message}"
                null -> "无法生成纪要：会议仍在整理、不存在或已在进行"
            }
            if (result is SummaryResult.Failed) {
                AppLog.w(TAG, "重新生成会议纪要失败 id=$id: ${result.message}")
            }
            _state.update { it.copy(regenerating = false, message = message) }
            reload(showLoading = false)
        }
    }

    fun reprocessWithFlagship(expectedSpeakers: Int? = null) {
        val id = _state.value.meetingId
        if (id.isBlank() || _state.value.reprocessing) return
        if (!app.meetingModelRegistry.isReady(MeetingModelKind.FUNASR_NANO)) {
            _state.update {
                it.copy(message = "请先在会议助手主页下载「旗舰 · 全国方言高精度」模型")
            }
            return
        }
        _state.update {
            it.copy(reprocessing = true, message = "正在用旗舰 Fun-ASR-Nano 模型重新转写…")
        }
        app.appScope.launch(Dispatchers.IO) {
            val started = app.meetingProcessor.reprocess(
                meetingId = id,
                modelKindOverride = MeetingModelKind.FUNASR_NANO,
                expectedSpeakers = expectedSpeakers,
            )
            _state.update {
                it.copy(
                    reprocessing = false,
                    message = if (started) "旗舰模型重新转写完成" else "当前状态无法重新转写",
                )
            }
            reload(showLoading = false)
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    private fun reload(showLoading: Boolean) {
        val id = _state.value.meetingId
        if (id.isBlank()) return
        loadJob?.cancel()
        if (showLoading) _state.update { it.copy(loading = true) }
        loadJob = viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                MeetingSnapshot(
                    meta = app.meetingRepository.loadMeta(id),
                    transcript = app.meetingRepository.loadTranscript(id),
                    summary = app.meetingRepository.loadSummary(id),
                )
            }
            if (_state.value.meetingId != id) return@launch
            val flagshipReady = withContext(Dispatchers.IO) {
                app.meetingModelRegistry.isReady(MeetingModelKind.FUNASR_NANO)
            }
            _state.update {
                it.copy(
                    loading = false,
                    meta = snapshot.meta,
                    transcript = snapshot.transcript,
                    summary = snapshot.summary,
                    flagshipReady = flagshipReady,
                    error = if (snapshot.meta == null) "会议不存在或已删除" else null,
                )
            }
        }
    }

    private data class MeetingSnapshot(
        val meta: MeetingMeta?,
        val transcript: MeetingTranscript?,
        val summary: String?,
    )

    private companion object {
        const val TAG = "MeetingDetail"
    }
}
