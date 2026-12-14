package com.yyh.aiphone.meeting

import com.yyh.aiphone.asr.AsrModelCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Schema version written into persisted meeting metadata/transcripts. */
const val MEETING_SCHEMA_VERSION: Int = 1

/** Dialects supported by the meeting assistant. Each dialect maps to one ASR model. */
@Serializable
enum class MeetingDialect(
    val displayName: String,
    val modelId: String,
) {
    MANDARIN("普通话", AsrModelCatalog.STREAMING_ZIPFORMER_MULTI_ZH_ID),
    SICHUAN("四川话", AsrModelCatalog.SICHUAN_PARAFORMER_ID),
    CANTONESE("粤语", AsrModelCatalog.CANTONESE_WENETSPEECH_YUE_ID),
    SENSE_VOICE("高精度", AsrModelCatalog.SENSE_VOICE_ID),
}

/** High-level lifecycle of a meeting session. */
@Serializable
enum class MeetingPhase {
    IDLE,
    PREPARING,
    RECORDING,
    PAUSED,
    FINALIZING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

/** Ordered stages of the post-recording pipeline. */
@Serializable
enum class FinalizeStage {
    STOPPED,
    TRANSCRIBED,
    DIARIZED,
    SUMMARY_READY,
    COMPLETED,
}

/** Availability of the LLM-generated summary. */
@Serializable
enum class SummaryStatus {
    NOT_CONFIGURED,
    NOT_STARTED,
    GENERATING,
    READY,
    FAILED,
    EMPTY_TRANSCRIPT,
}

/** Availability/state of offline speaker diarization. */
@Serializable
enum class DiarizationStatus {
    DISABLED,
    MODEL_MISSING,
    PENDING,
    RUNNING,
    READY,
    FAILED,
    SKIPPED,
}

/**
 * One recognized utterance. [speakerId] is null until diarization assigns it. [source] records
 * where the segment came from (for example `asr`, `manual` or `import`).
 */
@Serializable
data class TranscriptSegment(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val speakerId: Int? = null,
    val source: String = "asr",
)

/** Stable diarization speaker id plus a user-editable display name. */
@Serializable
data class SpeakerInfo(
    val id: Int,
    val displayName: String,
)

/**
 * Persisted meeting metadata (`meta.json`). File fields are file names relative to the meeting
 * directory, never absolute paths. [schemaVersion] allows future migrations.
 */
@Serializable
data class MeetingMeta(
    val id: String,
    val title: String,
    val createdAt: Long,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val durationMs: Long = 0L,
    val dialect: MeetingDialect = MeetingDialect.MANDARIN,
    val phase: MeetingPhase = MeetingPhase.IDLE,
    val audioFile: String? = null,
    val audioBytes: Long = 0L,
    val speakers: List<SpeakerInfo> = emptyList(),
    val summaryFile: String? = null,
    val summaryStatus: SummaryStatus = SummaryStatus.NOT_STARTED,
    val diarizationStatus: DiarizationStatus = DiarizationStatus.DISABLED,
    val segmentCount: Int = 0,
    val finalizeStage: FinalizeStage = FinalizeStage.STOPPED,
    val expectedSpeakers: Int? = null,
    val error: String? = null,
    val schemaVersion: Int = MEETING_SCHEMA_VERSION,
)

/** Persisted transcript (`transcript.json`). */
@Serializable
data class MeetingTranscript(
    val meetingId: String,
    val segments: List<TranscriptSegment> = emptyList(),
    val speakers: List<SpeakerInfo> = emptyList(),
    val schemaVersion: Int = MEETING_SCHEMA_VERSION,
)

/** Lightweight row used by the meeting list without loading the full transcript. */
@Serializable
data class MeetingListEntry(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationMs: Long,
    val dialect: MeetingDialect,
    val speakerCount: Int = 0,
    val hasSummary: Boolean = false,
    val phase: MeetingPhase = MeetingPhase.IDLE,
    val summaryPreview: String? = null,
)

/**
 * In-memory state of a live meeting. Elapsed times are based on `SystemClock.elapsedRealtime()`
 * so wall-clock changes cannot corrupt the recording timer.
 */
@Serializable
data class MeetingSessionState(
    val meetingId: String,
    val phase: MeetingPhase = MeetingPhase.IDLE,
    val dialect: MeetingDialect = MeetingDialect.MANDARIN,
    val startedAtElapsed: Long = 0L,
    val pausedAtElapsed: Long = 0L,
    val accumulatedPausedMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val error: String? = null,
    val finalizeStage: FinalizeStage = FinalizeStage.STOPPED,
    val summaryStatus: SummaryStatus = SummaryStatus.NOT_STARTED,
)

/** Shared JSON configuration for persisted meeting files. */
object MeetingJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
}
