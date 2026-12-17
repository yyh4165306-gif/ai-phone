package com.yyh.aiphone.ui.meeting

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.asr.AsrModelPhase
import com.yyh.aiphone.asr.AsrModelStatus
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.meeting.MeetingDeviceTier
import com.yyh.aiphone.meeting.MeetingModelKind
import com.yyh.aiphone.meeting.MeetingModelRegistry
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingStorageStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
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
    private val settingsRepository = SettingsRepository(application)

    val session = MeetingSessionBus.state

    val meetings = app.meetingRepository.listMeetings()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /** Persisted manual choice, or the RAM-based recommendation when nothing is stored. */
    val deviceTier: StateFlow<MeetingDeviceTier> = settingsRepository.settings
        .map { settings ->
            parseTier(settings.meetingDeviceTier) ?: recommendedTier(application)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = recommendedTier(application),
        )

    val diarizationStatus = app.diarizationModelManager.status

    private val _storageStats = MutableStateFlow<MeetingStorageStats?>(null)
    val storageStats: StateFlow<MeetingStorageStats?> = _storageStats.asStateFlow()

    init {
        refreshModels()
        refreshStats()
    }

    fun modelStatus(kind: MeetingModelKind): StateFlow<AsrModelStatus> =
        app.meetingModelRegistry.status(kind)

    /** Cheap disk metadata refresh for every model plus the diarization model. */
    fun refreshModels() {
        viewModelScope.launch(Dispatchers.IO) {
            MeetingModelKind.values().forEach { kind ->
                runCatching { app.meetingModelRegistry.manager(kind).refresh() }
                    .onFailure {
                        AppLog.w(TAG, "刷新${kind.displayName}模型状态失败: ${it.message}")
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

    fun selectDeviceTier(tier: MeetingDeviceTier) {
        viewModelScope.launch {
            runCatching { settingsRepository.setMeetingDeviceTier(tier.name) }
                .onFailure { AppLog.w(TAG, "保存会议设备档位失败: ${it.message}") }
        }
    }

    fun downloadModel(kind: MeetingModelKind) {
        if (modelStatus(kind).value.isBusyPhase()) return
        viewModelScope.launch {
            try {
                app.meetingModelRegistry.manager(kind).download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "下载${kind.displayName}模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelModelDownload(kind: MeetingModelKind) {
        app.meetingModelRegistry.manager(kind).cancel()
    }

    fun verifyModel(kind: MeetingModelKind) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.manager(kind).verify() }
                .onFailure { AppLog.e(TAG, "校验${kind.displayName}模型失败: ${it.message}", it) }
        }
    }

    fun deleteModel(kind: MeetingModelKind) {
        if (!MeetingModelRegistry.canDeleteModel(kind)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.deleteModel(kind) }
                .onFailure { AppLog.e(TAG, "删除${kind.displayName}模型失败: ${it.message}", it) }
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

        fun parseTier(raw: String): MeetingDeviceTier? =
            MeetingDeviceTier.values().firstOrNull { it.name == raw }

        fun recommendedTier(context: Context): MeetingDeviceTier {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return MeetingDeviceTier.FLAGSHIP
            val memory = ActivityManager.MemoryInfo()
            runCatching { manager.getMemoryInfo(memory) }
            val totalGb = memory.totalMem / (1024L * 1024L * 1024L)
            return if (manager.isLowRamDevice || totalGb < 8L) {
                MeetingDeviceTier.MIDRANGE
            } else {
                MeetingDeviceTier.FLAGSHIP
            }
        }
    }
}
