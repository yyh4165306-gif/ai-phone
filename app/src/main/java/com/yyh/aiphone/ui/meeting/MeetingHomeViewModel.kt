package com.yyh.aiphone.ui.meeting

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.asr.AsrModelPhase
import com.yyh.aiphone.asr.AsrModelStatus
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.meeting.MeetingDialect
import com.yyh.aiphone.meeting.MeetingModelRegistry
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingStorageStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** True while an ASR model is downloading, verifying or extracting. */
fun AsrModelStatus.isBusyPhase(): Boolean =
    phase == AsrModelPhase.DOWNLOADING ||
        phase == AsrModelPhase.VERIFYING ||
        phase == AsrModelPhase.EXTRACTING

/**
 * State for the meeting home screen. All model downloads are explicit user actions; constructing
 * this view model only reads existing install metadata and the meeting list.
 */
class MeetingHomeViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AiPhoneApp

    val session = MeetingSessionBus.state

    val meetings = app.meetingRepository.listMeetings()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    val diarizationStatus = app.diarizationModelManager.status

    private val _storageStats = MutableStateFlow<MeetingStorageStats?>(null)
    val storageStats: StateFlow<MeetingStorageStats?> = _storageStats.asStateFlow()

    init {
        refreshModels()
        refreshStats()
    }

    fun modelStatus(dialect: MeetingDialect): StateFlow<AsrModelStatus> =
        app.meetingModelRegistry.status(dialect)

    /** Cheap disk metadata refresh for every dialect plus the diarization model. */
    fun refreshModels() {
        viewModelScope.launch(Dispatchers.IO) {
            MeetingDialect.values().forEach { dialect ->
                runCatching { app.meetingModelRegistry.manager(dialect).refresh() }
                    .onFailure {
                        AppLog.w(TAG, "刷新${dialect.displayName}模型状态失败: ${it.message}")
                    }
            }
            runCatching { app.diarizationModelManager.refresh() }
                .onFailure { AppLog.w(TAG, "刷新说话人分离模型状态失败: ${it.message}") }
        }
    }

    fun refreshStats() {
        viewModelScope.launch {
            val stats = withContext(Dispatchers.IO) {
                runCatching { app.meetingRepository.stats() }.getOrNull()
            }
            _storageStats.value = stats
        }
    }

    fun downloadModel(dialect: MeetingDialect) {
        if (modelStatus(dialect).value.isBusyPhase()) return
        viewModelScope.launch {
            try {
                app.meetingModelRegistry.manager(dialect).download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "下载${dialect.displayName}模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelModelDownload(dialect: MeetingDialect) {
        app.meetingModelRegistry.manager(dialect).cancel()
    }

    fun verifyModel(dialect: MeetingDialect) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.manager(dialect).verify() }
                .onFailure { AppLog.e(TAG, "校验${dialect.displayName}模型失败: ${it.message}", it) }
        }
    }

    fun deleteModel(dialect: MeetingDialect) {
        if (!MeetingModelRegistry.canDeleteModel(dialect)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.deleteModel(dialect) }
                .onFailure { AppLog.e(TAG, "删除${dialect.displayName}模型失败: ${it.message}", it) }
            refreshStats()
        }
    }

    fun downloadDiarization() {
        if (diarizationStatus.value.isBusy) return
        viewModelScope.launch {
            try {
                app.diarizationModelManager.download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "下载说话人分离模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelDiarizationDownload() {
        app.diarizationModelManager.cancel()
    }

    fun verifyDiarization() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.diarizationModelManager.verify() }
                .onFailure { AppLog.e(TAG, "校验说话人分离模型失败: ${it.message}", it) }
        }
    }

    fun deleteDiarization() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.diarizationModelManager.delete() }
                .onFailure { AppLog.e(TAG, "删除说话人分离模型失败: ${it.message}", it) }
            refreshStats()
        }
    }

    private companion object {
        const val TAG = "MeetingHome"
    }
}
