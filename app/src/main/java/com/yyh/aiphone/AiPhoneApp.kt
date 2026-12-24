package com.yyh.aiphone

import android.app.Application
import android.os.Build
import com.yyh.aiphone.asr.AsrModelManager
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.debug.CrashHandler
import com.yyh.aiphone.service.ShizukuHelper
import com.yyh.aiphone.service.ShizukuManager
import com.yyh.aiphone.tts.NeuralTtsPlayer
import com.yyh.aiphone.tts.TtsModelManager

class AiPhoneApp : Application() {

    /** App-scoped ASR model state shared by the capture activity and future services. */
    lateinit var asrModelManager: AsrModelManager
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
