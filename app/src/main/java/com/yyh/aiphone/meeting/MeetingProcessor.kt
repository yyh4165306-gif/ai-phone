package com.yyh.aiphone.meeting

import com.yyh.aiphone.debug.AppLog
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Post-recording pipeline: repair WAV → diarization → dialect ASR → transcript/speakers →
 * LLM summary → COMPLETED.
 *
 * [process] is a suspend function with no Service dependency, so the app-level scope can keep it
 * running after [MeetingForegroundService] stops. A failure keeps the audio and any transcript
 * already written, marks metadata FAILED with the error, and publishes the same state on
 * [MeetingSessionBus]. Meeting text is never written to AppLog.
 */
class MeetingProcessor(
    private val repository: MeetingRepository,
    private val modelRegistry: MeetingModelRegistry,
    private val diarizationModelManager: DiarizationModelManager,
    private val transcriber: MeetingTranscriber = MeetingTranscriber(),
    private val summaryService: MeetingSummaryService,
) {

    private val processing = ConcurrentHashMap.newKeySet<String>()

    /** Guards explicit summary regeneration; it never re-runs audio transcription. */
    private val regenerating = ConcurrentHashMap.newKeySet<String>()

    suspend fun process(
        meetingId: String,
        liveTranscript: List<TranscriptSegment>? = null,
    ) {
        if (!MeetingRepository.isValidMeetingId(meetingId)) return
        if (!processing.add(meetingId)) {
            AppLog.w(TAG, "会议处理已在进行，忽略重复请求 id=$meetingId")
            return
        }
        try {
            processInternal(meetingId, liveTranscript)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            markFailed(meetingId, error.message ?: error.javaClass.simpleName, error)
        } finally {
            processing.remove(meetingId)
        }
    }

    /**
     * Re-runs diarization, ASR and summary on an already-recorded meeting (optionally switching
     * [modelKindOverride] before processing). Returns false if the meeting is missing or active.
     */
    suspend fun reprocess(
        meetingId: String,
        modelKindOverride: MeetingModelKind? = null,
        expectedSpeakers: Int? = null,
    ): Boolean {
        if (!MeetingRepository.isValidMeetingId(meetingId)) return false
        val meta = repository.loadMeta(meetingId) ?: return false
        if (MeetingSessionBus.isActivePhase(meta.phase) || processing.contains(meetingId)) {
            AppLog.w(TAG, "会议正在录制或整理，暂不重新转写 id=$meetingId")
            return false
        }
        updateMeta(meetingId) { current ->
            current.copy(
                modelKind = modelKindOverride
                    ?: current.modelKind
                    ?: MeetingModelRegistry.defaultModelKind(current.dialect),
                expectedSpeakers = expectedSpeakers,
            )
        }
        process(meetingId)
        return true
    }

    /**
     * Regenerates only the LLM summary from the persisted transcript. Audio, diarization and ASR
     * are never re-run. Returns null when the meeting is missing, still finalizing, or another
     * regeneration is already running.
     */
    suspend fun regenerateSummary(meetingId: String): SummaryResult? {
        if (!MeetingRepository.isValidMeetingId(meetingId)) return null
        if (!regenerating.add(meetingId)) {
            AppLog.w(TAG, "会议纪要生成已在进行，忽略重复请求 id=$meetingId")
            return null
        }
        try {
            val meta = repository.loadMeta(meetingId) ?: return null
            if (MeetingSessionBus.isActivePhase(meta.phase)) {
                AppLog.w(TAG, "会议仍在进行或整理，暂不重新生成纪要 id=$meetingId")
                return null
            }
            val transcript = repository.loadTranscript(meetingId)
            val segments = transcript?.segments ?: emptyList()
            val speakers = transcript?.speakers ?: meta.speakers
            if (segments.none { it.text.isNotBlank() }) {
                updateMeta(meetingId) {
                    it.copy(summaryStatus = SummaryStatus.EMPTY_TRANSCRIPT)
                }
                return SummaryResult.EmptyTranscript
            }

            updateMeta(meetingId) {
                it.copy(summaryStatus = SummaryStatus.GENERATING, error = null)
            }
            val result = summaryService.summarize(
                meta = repository.loadMeta(meetingId) ?: meta,
                segments = segments,
                speakers = speakers,
            )
            when (result) {
                is SummaryResult.Ready -> updateMeta(meetingId) {
                    it.copy(
                        phase = MeetingPhase.COMPLETED,
                        summaryStatus = SummaryStatus.READY,
                        finalizeStage = FinalizeStage.COMPLETED,
                        error = null,
                    )
                }

                SummaryResult.NotConfigured -> {
                    // Keep an existing summary visible if the user later cleared the API config.
                    if (repository.loadSummary(meetingId) == null) {
                        updateMeta(meetingId) {
                            it.copy(summaryStatus = SummaryStatus.NOT_CONFIGURED, error = null)
                        }
                    } else {
                        updateMeta(meetingId) {
                            it.copy(summaryStatus = SummaryStatus.READY, error = null)
                        }
                    }
                }

                SummaryResult.EmptyTranscript -> updateMeta(meetingId) {
                    it.copy(summaryStatus = SummaryStatus.EMPTY_TRANSCRIPT, error = null)
                }

                is SummaryResult.Failed -> updateMeta(meetingId) {
                    it.copy(summaryStatus = SummaryStatus.FAILED, error = result.message)
                }
            }
            AppLog.i(TAG, "重新生成会议纪要结束 id=$meetingId result=${result::class.simpleName}")
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val message = error.message ?: error.javaClass.simpleName
            runCatching {
                updateMeta(meetingId) {
                    it.copy(summaryStatus = SummaryStatus.FAILED, error = message)
                }
            }
            AppLog.e(TAG, "重新生成会议纪要失败 id=$meetingId", error)
            return SummaryResult.Failed(message)
        } finally {
            regenerating.remove(meetingId)
        }
    }

    private suspend fun processInternal(
        meetingId: String,
        liveTranscript: List<TranscriptSegment>?,
    ) {
        val meta = repository.loadMeta(meetingId)
            ?: throw IOException("会议不存在：$meetingId")
        val audioFile = repository.audioFile(meetingId)
            ?: throw IOException("会议目录无效：$meetingId")
        if (!audioFile.isFile) {
            throw IOException("录音文件不存在：${MeetingRepository.AUDIO_FILE}")
        }

        updateMeta(meetingId) {
            it.copy(
                phase = MeetingPhase.FINALIZING,
                finalizeStage = FinalizeStage.READING,
                diarizationStatus = DiarizationStatus.PENDING,
                summaryStatus = SummaryStatus.NOT_STARTED,
                error = null,
            )
        }
        publish(meta, MeetingPhase.FINALIZING, FinalizeStage.READING, SummaryStatus.NOT_STARTED)
        AppLog.i(TAG, "会议处理开始 id=$meetingId dialect=${meta.dialect.name}")

        WavFileRepair.repair(audioFile)
        val samples = withContext(Dispatchers.IO) {
            WavFileReader(audioFile).read()
        }
        val durationMs = samples.size.toLong() * 1000L / MeetingTranscriber.SAMPLE_RATE
        updateMeta(meetingId) {
            it.copy(
                durationMs = durationMs,
                audioFile = MeetingRepository.AUDIO_FILE,
                audioBytes = audioFile.length(),
                finalizeStage = FinalizeStage.DIARIZING,
                diarizationStatus = DiarizationStatus.RUNNING,
            )
        }
        publish(meta, MeetingPhase.FINALIZING, FinalizeStage.DIARIZING, SummaryStatus.NOT_STARTED)
        AppLog.i(
            TAG,
            "会议音频读取完成 id=$meetingId duration=${durationMs}ms bytes=${audioFile.length()}B",
        )

        val diarization = MeetingDiarizer(
            if (diarizationModelManager.isReady()) diarizationModelManager.installedDir() else null,
        ).diarize(samples, durationMs, meta.expectedSpeakers)
        updateMeta(meetingId) {
            it.copy(
                diarizationStatus = diarization.status,
                finalizeStage = FinalizeStage.TRANSCRIBING,
            )
        }
        publish(meta, MeetingPhase.FINALIZING, FinalizeStage.TRANSCRIBING, SummaryStatus.NOT_STARTED)
        AppLog.i(
            TAG,
            "说话人分离完成 id=$meetingId status=${diarization.status.name} " +
                "turns=${diarization.turns.size}",
        )

        val modelKind = meta.modelKind ?: MeetingModelRegistry.defaultModelKind(meta.dialect)
        val transcription = if (!liveTranscript.isNullOrEmpty()) {
            AppLog.i(
                TAG,
                "使用实时转写结果 id=$meetingId segments=${liveTranscript.size}，跳过重复 ASR",
            )
            LiveTranscriptAligner.align(liveTranscript, diarization.turns)
        } else {
            AppLog.i(TAG, "实时转写结果为空，执行完整会后转写 id=$meetingId")
            transcriber.transcribe(
                samples = samples,
                modelKind = modelKind,
                modelDir = modelRegistry.modelDir(modelKind),
                turns = diarization.turns,
            )
        }
        val transcript = MeetingTranscript(
            meetingId = meetingId,
            segments = transcription.segments,
            speakers = transcription.speakers,
        )
        if (!repository.saveTranscript(meetingId, transcript)) {
            throw IOException("无法保存会议转写")
        }
        updateMeta(meetingId) { it.copy(finalizeStage = FinalizeStage.TRANSCRIBED) }
        publish(
            meta,
            MeetingPhase.FINALIZING,
            FinalizeStage.TRANSCRIBED,
            SummaryStatus.NOT_STARTED,
        )
        AppLog.i(
            TAG,
            "会议转写完成 id=$meetingId segments=${transcription.segments.size} " +
                "speakers=${transcription.speakers.size}",
        )

        updateMeta(meetingId) { it.copy(finalizeStage = FinalizeStage.DIARIZED) }
        publish(meta, MeetingPhase.FINALIZING, FinalizeStage.DIARIZED, SummaryStatus.NOT_STARTED)

        updateMeta(meetingId) { it.copy(summaryStatus = SummaryStatus.GENERATING) }
        publish(
            meta,
            MeetingPhase.FINALIZING,
            FinalizeStage.DIARIZED,
            SummaryStatus.GENERATING,
        )
        val summaryMeta = repository.loadMeta(meetingId) ?: meta
        val summary = summaryService.summarize(
            meta = summaryMeta,
            segments = transcription.segments,
            speakers = transcription.speakers,
        )
        when (summary) {
            is SummaryResult.Ready -> {
                updateMeta(meetingId) {
                    it.copy(
                        summaryStatus = SummaryStatus.READY,
                        finalizeStage = FinalizeStage.SUMMARY_READY,
                    )
                }
                publish(
                    meta,
                    MeetingPhase.FINALIZING,
                    FinalizeStage.SUMMARY_READY,
                    SummaryStatus.READY,
                )
                complete(meetingId, meta, SummaryStatus.READY)
            }

            SummaryResult.NotConfigured -> {
                updateMeta(meetingId) {
                    it.copy(
                        summaryStatus = SummaryStatus.NOT_CONFIGURED,
                        finalizeStage = FinalizeStage.COMPLETED,
                    )
                }
                complete(meetingId, meta, SummaryStatus.NOT_CONFIGURED)
            }

            SummaryResult.EmptyTranscript -> {
                updateMeta(meetingId) {
                    it.copy(
                        summaryStatus = SummaryStatus.EMPTY_TRANSCRIPT,
                        finalizeStage = FinalizeStage.COMPLETED,
                    )
                }
                complete(meetingId, meta, SummaryStatus.EMPTY_TRANSCRIPT)
            }

            is SummaryResult.Failed -> {
                updateMeta(meetingId) {
                    it.copy(
                        phase = MeetingPhase.FAILED,
                        summaryStatus = SummaryStatus.FAILED,
                        error = summary.message,
                    )
                }
                publish(
                    meta,
                    MeetingPhase.FAILED,
                    FinalizeStage.DIARIZED,
                    SummaryStatus.FAILED,
                    error = summary.message,
                )
                AppLog.e(TAG, "会议纪要生成失败 id=$meetingId")
            }
        }
    }

    private fun complete(meetingId: String, meta: MeetingMeta, summaryStatus: SummaryStatus) {
        updateMeta(meetingId) {
            it.copy(
                phase = MeetingPhase.COMPLETED,
                finalizeStage = FinalizeStage.COMPLETED,
                summaryStatus = summaryStatus,
                error = null,
            )
        }
        publish(
            meta,
            MeetingPhase.COMPLETED,
            FinalizeStage.COMPLETED,
            summaryStatus,
        )
        MeetingSessionBus.clearLiveTranscript()
        AppLog.i(TAG, "会议处理完成 id=$meetingId summary=${summaryStatus.name}")
    }

    private fun updateMeta(
        meetingId: String,
        transform: (MeetingMeta) -> MeetingMeta,
    ) {
        val current = repository.loadMeta(meetingId)
            ?: throw IOException("会议不存在：$meetingId")
        if (!repository.saveMeta(transform(current))) {
            throw IOException("无法保存会议元数据")
        }
    }

    private fun publish(
        meta: MeetingMeta,
        phase: MeetingPhase,
        stage: FinalizeStage,
        summaryStatus: SummaryStatus,
        error: String? = null,
    ) {
        val duration = repository.loadMeta(meta.id)?.durationMs ?: meta.durationMs
        MeetingSessionBus.update { current ->
            (current ?: MeetingSessionState(meetingId = meta.id))
                .copy(
                    meetingId = meta.id,
                    phase = phase,
                    dialect = meta.dialect,
                    elapsedMs = duration,
                    error = error,
                    finalizeStage = stage,
                    summaryStatus = summaryStatus,
                )
        }
    }

    private fun markFailed(meetingId: String, message: String, error: Throwable? = null) {
        val meta = runCatching { repository.loadMeta(meetingId) }.getOrNull()
        val summaryStatus = if (meta?.summaryStatus == SummaryStatus.GENERATING) {
            SummaryStatus.FAILED
        } else {
            meta?.summaryStatus
        }
        if (meta != null) {
            runCatching {
                repository.saveMeta(
                    meta.copy(
                        phase = MeetingPhase.FAILED,
                        error = message,
                        summaryStatus = summaryStatus ?: meta.summaryStatus,
                    ),
                )
            }
        }
        MeetingSessionBus.update { current ->
            (current ?: MeetingSessionState(meetingId = meetingId)).copy(
                meetingId = meetingId,
                phase = MeetingPhase.FAILED,
                dialect = meta?.dialect ?: current?.dialect ?: MeetingDialect.MANDARIN,
                elapsedMs = meta?.durationMs ?: current?.elapsedMs ?: 0L,
                error = message,
                finalizeStage = meta?.finalizeStage ?: current?.finalizeStage
                    ?: FinalizeStage.STOPPED,
                summaryStatus = summaryStatus ?: current?.summaryStatus
                    ?: SummaryStatus.NOT_STARTED,
            )
        }
        AppLog.e(TAG, "会议处理失败 id=$meetingId: $message", error)
    }

    private companion object {
        const val TAG = "MeetingProcessor"
    }
}
