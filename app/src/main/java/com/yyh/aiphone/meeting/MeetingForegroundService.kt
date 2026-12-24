package com.yyh.aiphone.meeting

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yyh.aiphone.AiPhoneApp
import com.yyh.aiphone.agent.AgentStatus
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.TriggerAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that owns the meeting microphone and recording timer.
 *
 * The microphone is only held in RECORDING; PAUSED releases [android.media.AudioRecord] while
 * keeping the service and notification alive. STOP removes the notification immediately and hands
 * the finished WAV to [MeetingProcessor] on the app-level scope, so finalization survives this
 * service being destroyed.
 *
 * [start] must only be called from a visible Activity. The service itself rejects a start when the
 * agent is active or another meeting is already running.
 */
class MeetingForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var app: AiPhoneApp

    private var meetingId: String? = null
    private var dialect: MeetingDialect = MeetingDialect.MANDARIN
    private var modelKind: MeetingModelKind = MeetingModelKind.MANDARIN
    private var phase: MeetingPhase = MeetingPhase.IDLE
    private var recorder: MeetingAudioRecorder? = null
    private var liveTranscriber: MeetingLiveTranscriber? = null
    private var timerJob: Job? = null

    private var startedAtElapsed: Long = 0L
    private var pausedAtElapsed: Long = 0L
    private var accumulatedPausedMs: Long = 0L

    /** Set before stopping the service so onDestroy/onTaskRemoved cannot process twice. */
    @Volatile
    private var finishing: Boolean = false
    @Volatile
    private var destroyed: Boolean = false
    private var foregroundStarted: Boolean = false

    override fun onCreate() {
        super.onCreate()
        app = application as AiPhoneApp
        MeetingNotification.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopAndProcess()
            ACTION_CANCEL -> cancelMeeting()
            else -> stopSelf()
        }
        // A pause/resume PendingIntent may cold-start the service when no meeting exists.
        if (!foregroundStarted && phase == MeetingPhase.IDLE && !finishing) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.w(TAG, "会议任务被移除，尽力保存录音 id=${meetingId ?: "-"}")
        handleUnexpectedStop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        handleUnexpectedStop()
        timerJob?.cancel()
        timerJob = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        scope.cancel()
        super.onDestroy()
    }

    private fun handleStart(intent: Intent) {
        if (finishing) {
            // A STOP/CANCEL is already in progress; never resurrect the notification.
            stopSelf()
            return
        }
        if (phase != MeetingPhase.IDLE) {
            // Duplicate start while this service already owns a meeting; just refresh the UI.
            updateNotification()
            return
        }
        dialect = runCatching {
            MeetingDialect.valueOf(intent.getStringExtra(EXTRA_DIALECT).orEmpty())
        }.getOrDefault(MeetingDialect.MANDARIN)
        modelKind = runCatching {
            MeetingModelKind.valueOf(intent.getStringExtra(EXTRA_MODEL_KIND).orEmpty())
        }.getOrNull() ?: MeetingModelRegistry.defaultModelKind(dialect)

        val preparing = MeetingNotification.build(
            context = this,
            meetingId = "",
            phase = MeetingPhase.PREPARING,
            elapsedMs = 0L,
        )
        if (!startForegroundSafely(preparing)) {
            failStart("无法启动会议前台服务")
            return
        }

        if (MeetingSessionBus.isActive) {
            // Another meeting (likely finalizing) owns the bus; do not overwrite its state.
            AppLog.w(TAG, "拒绝开始会议：已有会议正在进行")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        validateStart(modelKind)?.let { message ->
            failStart(message)
            return
        }
        if (isAgentActive()) {
            failStart("智能助手正在执行任务，请等待任务结束后再开始会议")
            return
        }

        val meta = try {
            app.meetingRepository.createMeeting(dialect, defaultTitle())
        } catch (error: Exception) {
            failStart("无法创建会议目录：${error.message ?: "存储不可用"}")
            return
        }
        meetingId = meta.id
        startedAtElapsed = SystemClock.elapsedRealtime()
        pausedAtElapsed = 0L
        accumulatedPausedMs = 0L
        phase = MeetingPhase.PREPARING

        val audioFile = app.meetingRepository.audioFile(meta.id)
        if (audioFile == null) {
            failStart("无法创建会议音频路径")
            return
        }
        app.meetingRepository.saveMeta(
            meta.copy(
                modelKind = modelKind,
                phase = MeetingPhase.PREPARING,
                startedAt = System.currentTimeMillis(),
                audioFile = MeetingRepository.AUDIO_FILE,
                audioBytes = 0L,
            ),
        )
        publishState(MeetingPhase.PREPARING, elapsedMs = 0L, error = null)
        MeetingSessionBus.clearLiveTranscript()
        val live = MeetingLiveTranscriber(
            modelKind = modelKind,
            modelDir = app.meetingModelRegistry.modelDir(modelKind),
            onState = { state -> MeetingSessionBus.updateLiveTranscript(state) },
        )
        liveTranscriber = live

        val newRecorder = MeetingAudioRecorder(
            outputFile = audioFile,
            onError = { error -> onRecorderError(error) },
            onAudioChunk = { samples, startMs -> live.offer(samples, startMs) },
        )
        recorder = newRecorder
        try {
            newRecorder.start()
        } catch (error: Throwable) {
            failStart("麦克风启动失败：${error.message ?: error.javaClass.simpleName}")
            return
        }

        phase = MeetingPhase.RECORDING
        app.meetingRepository.updatePhase(meta.id, MeetingPhase.RECORDING)
        publishState(MeetingPhase.RECORDING, elapsedMs = 0L, error = null)
        updateNotification()
        startTimer()
        AppLog.i(TAG, "会议开始 id=${meta.id} dialect=${dialect.name} model=${modelKind.name}")
    }

    private fun validateStart(kind: MeetingModelKind): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "缺少录音权限，请先在系统中授予麦克风权限"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "缺少通知权限，会议录音需要显示常驻通知"
        }
        if (!app.meetingModelRegistry.isReady(kind)) {
            return "所选模型「${kind.shortName}」尚未下载，请先在会议助手主页下载模型"
        }
        val stats = app.meetingRepository.stats()
        if (stats.availableBytes in 0L until MIN_FREE_BYTES) {
            return "存储空间不足，至少需要 ${MIN_FREE_BYTES / (1024 * 1024)} MB 可用空间"
        }
        return null
    }

    private fun pauseRecording() {
        if (phase != MeetingPhase.RECORDING) return
        recorder?.pause()
        liveTranscriber?.pause()
        pausedAtElapsed = SystemClock.elapsedRealtime()
        phase = MeetingPhase.PAUSED
        val elapsed = currentElapsedMs()
        meetingId?.let { app.meetingRepository.updatePhase(it, MeetingPhase.PAUSED) }
        publishState(MeetingPhase.PAUSED, elapsed, error = null)
        updateNotification()
        AppLog.i(TAG, "会议暂停 id=${meetingId ?: "-"} elapsed=${elapsed}ms")
    }

    private fun resumeRecording() {
        if (phase != MeetingPhase.PAUSED) return
        val now = SystemClock.elapsedRealtime()
        accumulatedPausedMs += (now - pausedAtElapsed).coerceAtLeast(0L)
        pausedAtElapsed = 0L
        val activeRecorder = recorder
        if (activeRecorder == null) {
            AppLog.e(TAG, "录音器已释放，无法继续会议 id=${meetingId ?: "-"}")
            stopAndProcess()
            return
        }
        try {
            activeRecorder.resume()
        } catch (error: Throwable) {
            AppLog.e(TAG, "恢复录音失败，保存已录部分 id=${meetingId ?: "-"}", error)
            stopAndProcess()
            return
        }
        liveTranscriber?.resume()
        phase = MeetingPhase.RECORDING
        val elapsed = currentElapsedMs()
        meetingId?.let { app.meetingRepository.updatePhase(it, MeetingPhase.RECORDING) }
        publishState(MeetingPhase.RECORDING, elapsed, error = null)
        updateNotification()
        startTimer()
        AppLog.i(TAG, "会议继续 id=${meetingId ?: "-"} elapsed=${elapsed}ms")
    }

    private fun stopAndProcess() {
        if (finishing) return
        finishing = true
        timerJob?.cancel()
        timerJob = null

        val stats = runCatching { recorder?.stop() }.getOrNull()
        recorder?.release()
        recorder = null

        val id = meetingId
        if (id == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val audioFile = app.meetingRepository.audioFile(id)
        audioFile?.let { WavFileRepair.repair(it) }
        val durationMs = stats?.durationMs ?: currentElapsedMs()
        val audioBytes = audioFile?.takeIf { it.isFile }?.length() ?: stats?.bytes ?: 0L
        val meta = app.meetingRepository.loadMeta(id)
        if (meta != null) {
            app.meetingRepository.saveMeta(
                meta.copy(
                    phase = MeetingPhase.FINALIZING,
                    endedAt = System.currentTimeMillis(),
                    durationMs = durationMs,
                    audioFile = MeetingRepository.AUDIO_FILE,
                    audioBytes = audioBytes,
                    finalizeStage = FinalizeStage.STOPPED,
                    error = null,
                ),
            )
        }
        phase = MeetingPhase.FINALIZING
        publishState(MeetingPhase.FINALIZING, durationMs, error = null, stage = FinalizeStage.STOPPED)
        AppLog.i(TAG, "会议停止 id=$id duration=${durationMs}ms bytes=$audioBytes")

        // Keep a silent dataSync foreground service alive while the processor works, so locking
        // the phone or leaving the app cannot kill a long diarization/transcription pass.
        switchToFinalizeForeground()
        processWithLive(id)
    }

    private fun cancelMeeting() {
        if (finishing) return
        finishing = true
        timerJob?.cancel()
        timerJob = null
        liveTranscriber?.release()
        liveTranscriber = null
        runCatching { recorder?.stop() }
        recorder?.release()
        recorder = null
        val id = meetingId
        meetingId = null
        phase = MeetingPhase.IDLE
        if (id != null) {
            app.meetingRepository.deleteMeeting(id)
            AppLog.i(TAG, "会议已取消并删除 id=$id")
            MeetingSessionBus.clear()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleUnexpectedStop() {
        if (finishing) return
        finishing = true
        timerJob?.cancel()
        timerJob = null
        val stats = runCatching { recorder?.stop() }.getOrNull()
        recorder?.release()
        recorder = null

        val id = meetingId ?: return
        val audioFile = app.meetingRepository.audioFile(id)
        audioFile?.let { WavFileRepair.repair(it) }
        val durationMs = stats?.durationMs ?: currentElapsedMs()
        val audioBytes = audioFile?.takeIf { it.isFile }?.length() ?: stats?.bytes ?: 0L
        val meta = app.meetingRepository.loadMeta(id)
        if (meta != null) {
            app.meetingRepository.saveMeta(
                meta.copy(
                    phase = MeetingPhase.FINALIZING,
                    endedAt = System.currentTimeMillis(),
                    durationMs = durationMs,
                    audioFile = MeetingRepository.AUDIO_FILE,
                    audioBytes = audioBytes,
                    finalizeStage = FinalizeStage.STOPPED,
                ),
            )
        }
        phase = MeetingPhase.FINALIZING
        publishState(MeetingPhase.FINALIZING, durationMs, error = null, stage = FinalizeStage.STOPPED)
        AppLog.w(TAG, "会议被意外中止，保存部分录音 id=$id duration=${durationMs}ms")
        processWithLive(id)
    }

    /**
     * Drains the live transcriber (if any) off the main thread and hands the result to the
     * app-scoped processor. An empty result makes the processor fall back to full ASR.
     */
    private fun processWithLive(id: String) {
        val live = liveTranscriber
        liveTranscriber = null
        app.appScope.launch {
            try {
                val segments = if (live != null) {
                    withContext(Dispatchers.Default) {
                        try {
                            live.finish()
                        } finally {
                            live.release()
                        }
                    }
                } else {
                    emptyList()
                }
                app.meetingProcessor.process(id, segments.takeIf { it.isNotEmpty() })
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    finishFinalization()
                }
            }
        }
    }

    private fun finishFinalization() {
        if (destroyed) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun switchToFinalizeForeground() {
        val notification = MeetingNotification.build(
            context = this,
            meetingId = meetingId.orEmpty(),
            phase = MeetingPhase.FINALIZING,
            elapsedMs = 0L,
        )
        try {
            ServiceCompat.startForeground(
                this,
                MeetingNotification.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            foregroundStarted = true
        } catch (error: Throwable) {
            AppLog.w(TAG, "切换会议整理前台类型失败，保留现有前台通知: ${error.message}")
            updateNotification()
        }
    }

    private fun onRecorderError(error: Throwable) {
        if (finishing) return
        AppLog.e(TAG, "会议录音错误 id=${meetingId ?: "-"}", error)
        scope.launch {
            if (!finishing) {
                stopAndProcess()
            }
        }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                val elapsed = currentElapsedMs()
                MeetingSessionBus.update { state ->
                    state?.copy(elapsedMs = elapsed) ?: state
                }
                delay(TIMER_INTERVAL_MS)
            }
        }
    }

    private fun currentElapsedMs(): Long {
        val now = SystemClock.elapsedRealtime()
        return when (phase) {
            MeetingPhase.RECORDING ->
                (now - startedAtElapsed - accumulatedPausedMs).coerceAtLeast(0L)

            MeetingPhase.PAUSED ->
                (pausedAtElapsed - startedAtElapsed - accumulatedPausedMs).coerceAtLeast(0L)

            else -> 0L
        }
    }

    private fun publishState(
        newPhase: MeetingPhase,
        elapsedMs: Long,
        error: String?,
        stage: FinalizeStage = FinalizeStage.STOPPED,
    ) {
        val id = meetingId.orEmpty()
        MeetingSessionBus.update(
            MeetingSessionState(
                meetingId = id,
                phase = newPhase,
                dialect = dialect,
                startedAtElapsed = startedAtElapsed,
                pausedAtElapsed = pausedAtElapsed,
                accumulatedPausedMs = accumulatedPausedMs,
                elapsedMs = elapsedMs,
                error = error,
                finalizeStage = stage,
                summaryStatus = SummaryStatus.NOT_STARTED,
            ),
        )
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification() {
        if (!foregroundStarted) return
        val notification = MeetingNotification.build(
            context = this,
            meetingId = meetingId.orEmpty(),
            phase = phase,
            elapsedMs = currentElapsedMs(),
        )
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(this)
                .notify(MeetingNotification.NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startForegroundSafely(notification: android.app.Notification): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                MeetingNotification.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            foregroundStarted = true
            true
        } catch (error: Throwable) {
            AppLog.e(TAG, "启动会议前台服务失败", error)
            false
        }
    }

    private fun failStart(message: String) {
        AppLog.e(TAG, "会议启动失败：$message")
        finishing = true
        timerJob?.cancel()
        timerJob = null
        liveTranscriber?.release()
        liveTranscriber = null
        runCatching { recorder?.release() }
        recorder = null
        val id = meetingId
        if (id != null) {
            app.meetingRepository.updatePhase(id, MeetingPhase.FAILED, message)
        }
        MeetingSessionBus.update {
            MeetingSessionState(
                meetingId = id.orEmpty(),
                phase = MeetingPhase.FAILED,
                dialect = dialect,
                startedAtElapsed = startedAtElapsed,
                elapsedMs = currentElapsedMs(),
                error = message,
                finalizeStage = FinalizeStage.STOPPED,
                summaryStatus = SummaryStatus.NOT_STARTED,
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isAgentActive(): Boolean {
        val status = TriggerAccessibilityService.agentState.value.status
        return status == AgentStatus.RUNNING ||
            status == AgentStatus.WAITING_HUMAN ||
            status == AgentStatus.WAITING_CHOICE
    }

    private fun defaultTitle(): String {
        val timestamp = SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date())
        return "会议 $timestamp"
    }

    companion object {
        private const val TAG = "MeetingService"
        private const val TIMER_INTERVAL_MS = 1_000L
        private const val MIN_FREE_BYTES = 100L * 1024L * 1024L

        const val ACTION_START: String = "com.yyh.aiphone.meeting.action.START"
        const val ACTION_PAUSE: String = "com.yyh.aiphone.meeting.action.PAUSE"
        const val ACTION_RESUME: String = "com.yyh.aiphone.meeting.action.RESUME"
        const val ACTION_STOP: String = "com.yyh.aiphone.meeting.action.STOP"
        const val ACTION_CANCEL: String = "com.yyh.aiphone.meeting.action.CANCEL"
        const val EXTRA_DIALECT: String = "dialect"
        const val EXTRA_MODEL_KIND: String = "modelKind"

        /** Must be called from a visible Activity; Android 14+ rejects background FGS starts. */
        fun start(
            context: Context,
            dialect: MeetingDialect,
            modelKind: MeetingModelKind = MeetingModelRegistry.defaultModelKind(dialect),
        ) {
            val intent = Intent(context, MeetingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DIALECT, dialect.name)
                putExtra(EXTRA_MODEL_KIND, modelKind.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun pause(context: Context) = sendAction(context, ACTION_PAUSE)

        fun resume(context: Context) = sendAction(context, ACTION_RESUME)

        fun stop(context: Context) = sendAction(context, ACTION_STOP)

        fun cancel(context: Context) = sendAction(context, ACTION_CANCEL)

        private fun sendAction(context: Context, action: String) {
            val intent = Intent(context, MeetingForegroundService::class.java).setAction(action)
            runCatching { context.startService(intent) }
        }
    }
}
