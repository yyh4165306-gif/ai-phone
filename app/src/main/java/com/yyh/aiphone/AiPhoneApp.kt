package com.yyh.aiphone

import android.app.Application
import android.os.Build
import com.yyh.aiphone.agent.OpenAiClient
import com.yyh.aiphone.asr.AsrModelManager
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.debug.CrashHandler
import com.yyh.aiphone.meeting.DiarizationModelManager
import com.yyh.aiphone.meeting.MeetingModelRegistry
import com.yyh.aiphone.meeting.MeetingProcessor
import com.yyh.aiphone.meeting.MeetingRepository
import com.yyh.aiphone.meeting.MeetingSummaryService
import com.yyh.aiphone.service.ShizukuHelper
import com.yyh.aiphone.service.ShizukuManager
import com.yyh.aiphone.tts.NeuralTtsPlayer
import com.yyh.aiphone.tts.TtsModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AiPhoneApp : Application() {

    /** App-level scope for work that must outlive an Activity or foreground service. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** App-scoped ASR model state shared by the capture activity and future services. */
    lateinit var asrModelManager: AsrModelManager
        private set

    /** Dialect-specific ASR managers for meeting transcription; nothing downloads automatically. */
    lateinit var meetingModelRegistry: MeetingModelRegistry
        private set

    /** Offline speaker-diarization models; downloaded only on explicit user action. */
    lateinit var diarizationModelManager: DiarizationModelManager
        private set

    /** File-backed meeting storage shared by the service, processor and future UI. */
    lateinit var meetingRepository: MeetingRepository
        private set

    /** Post-recording pipeline; constructed but never started automatically. */
    lateinit var meetingProcessor: MeetingProcessor
        private set

    /** App-scoped neural TTS model state; downloading only happens from the settings screen. */
    lateinit var ttsModelManager: TtsModelManager
        private set

    /** Lazy on-device TTS player. Construction never loads the native model. */
    lateinit var neuralTts: NeuralTtsPlayer
        private set

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        CrashHandler.install(this)
        runCatching { ShizukuManager.init(this) }
            .onFailure { AppLog.w("App", "Shizuku 初始化失败: ${it.message}") }
        ShizukuHelper.init(this)

        asrModelManager = AsrModelManager(this)
        runCatching { asrModelManager.refresh() }
            .onFailure { AppLog.w("App", "ASR 模型状态刷新失败: ${it.message}") }

        meetingModelRegistry = MeetingModelRegistry(this, asrModelManager)
        diarizationModelManager = DiarizationModelManager(this)
        runCatching { diarizationModelManager.refresh() }
            .onFailure { AppLog.w("App", "说话人分离模型状态刷新失败: ${it.message}") }

        meetingRepository = MeetingRepository(this)
        val settingsRepository = SettingsRepository(this)
        meetingProcessor = MeetingProcessor(
            repository = meetingRepository,
            modelRegistry = meetingModelRegistry,
            diarizationModelManager = diarizationModelManager,
            summaryService = MeetingSummaryService(
                settingsRepository = settingsRepository,
                repository = meetingRepository,
                openAiClient = OpenAiClient(
                    logger = { message -> AppLog.d("MeetingSummary", message) },
                ),
            ),
        )

        ttsModelManager = TtsModelManager(this)
        runCatching { ttsModelManager.refresh() }
            .onFailure { AppLog.w("App", "TTS 模型状态刷新失败: ${it.message}") }
        neuralTts = NeuralTtsPlayer(ttsModelManager)

        AppLog.i(
            "App",
            "启动 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | " +
                "${Build.MANUFACTURER} ${Build.MODEL} | " +
                "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
        )
    }
}
