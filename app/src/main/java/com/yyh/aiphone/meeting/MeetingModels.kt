package com.yyh.aiphone.meeting

import com.yyh.aiphone.asr.AsrModelCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Schema version written into persisted meeting metadata/transcripts. */
const val MEETING_SCHEMA_VERSION: Int = 1

/** Device/model tier selected on the meeting home screen. */
@Serializable
enum class MeetingDeviceTier(
    val displayName: String,
    val summary: String,
) {
    FLAGSHIP(
        "旗舰",
        "Fun-ASR-Nano：7 大方言 + 26 地区口音，约 264MB，建议 8GB+ 内存",
    ),
    MIDRANGE(
        "中端",
        "轻量模型：普通话 / 粤语 / 四川口音兼容，内存占用低",
    ),
}

/**
 * One downloadable ASR model owned by the meeting assistant. Several [MeetingDialect] values can
 * share one model (the flagship model covers all supported dialect families).
 */
@Serializable
enum class MeetingModelKind(
    val displayName: String,
    val shortName: String,
    val modelId: String,
) {
    FUNASR_NANO(
        "旗舰 · 全国方言高精度（Fun-ASR-Nano）",
        "全国方言高精度",
        AsrModelCatalog.FUNASR_NANO_ID,
    ),
    MANDARIN(
        "中端 · 普通话轻量（Zipformer）",
        "普通话轻量",
        AsrModelCatalog.STREAMING_ZIPFORMER_MULTI_ZH_ID,
    ),
    SICHUAN(
        "中端 · 四川口音兼容（Paraformer）",
        "四川口音兼容",
        AsrModelCatalog.SICHUAN_PARAFORMER_ID,
    ),
    CANTONESE(
        "中端 · 粤语轻量（Wenet CTC）",
        "粤语轻量",
        AsrModelCatalog.CANTONESE_WENETSPEECH_YUE_ID,
    ),
    SENSE_VOICE(
        "旧版 · 通用高精度（SenseVoice）",
        "旧版高精度",
        AsrModelCatalog.SENSE_VOICE_ID,
    ),
}

enum class MeetingDialectGroup(val label: String) {
    PRIMARY("常用"),
    FAMILY("七大方言"),
    REGION("地区口音"),
}

/**
 * Dialects/accents offered on the meeting home screen. [midrangeModel] is null for dialects that
 * require the flagship Fun-ASR-Nano model; the Sichuan option is explicitly a compatibility model
 * rather than a dedicated Sichuanese acoustic model.
 */
@Serializable
enum class MeetingDialect(
    val displayName: String,
    val chipLabel: String = displayName,
    val group: MeetingDialectGroup = MeetingDialectGroup.REGION,
    val midrangeModel: MeetingModelKind? = null,
    val flagshipModel: MeetingModelKind = MeetingModelKind.FUNASR_NANO,
    val selectable: Boolean = true,
) {
    MANDARIN("普通话", group = MeetingDialectGroup.PRIMARY, midrangeModel = MeetingModelKind.MANDARIN),
    CANTONESE("粤语", group = MeetingDialectGroup.PRIMARY, midrangeModel = MeetingModelKind.CANTONESE),
    SICHUAN(
        "四川话",
        chipLabel = "四川口音",
        group = MeetingDialectGroup.PRIMARY,
        midrangeModel = MeetingModelKind.SICHUAN,
    ),
    WU("吴语", group = MeetingDialectGroup.FAMILY),
    MIN("闽语", group = MeetingDialectGroup.FAMILY),
    HAKKA("客家话", group = MeetingDialectGroup.FAMILY),
    GAN("赣语", group = MeetingDialectGroup.FAMILY),
    XIANG("湘语", group = MeetingDialectGroup.FAMILY),
    JIN("晋语", group = MeetingDialectGroup.FAMILY),
    HENAN("河南口音", group = MeetingDialectGroup.REGION),
    SHAANXI("陕西口音", group = MeetingDialectGroup.REGION),
    HUBEI("湖北口音", group = MeetingDialectGroup.REGION),
    CHONGQING("重庆口音", group = MeetingDialectGroup.REGION),
    YUNNAN("云南口音", group = MeetingDialectGroup.REGION),
    GUIZHOU("贵州口音", group = MeetingDialectGroup.REGION),
    GUANGDONG("广东口音", group = MeetingDialectGroup.REGION),
    GUANGXI("广西口音", group = MeetingDialectGroup.REGION),
    HEBEI("河北口音", group = MeetingDialectGroup.REGION),
    TIANJIN("天津口音", group = MeetingDialectGroup.REGION),
    SHANDONG("山东口音", group = MeetingDialectGroup.REGION),
    ANHUI("安徽口音", group = MeetingDialectGroup.REGION),
    NANJING("南京口音", group = MeetingDialectGroup.REGION),
    JIANGSU("江苏口音", group = MeetingDialectGroup.REGION),
    HANGZHOU("杭州口音", group = MeetingDialectGroup.REGION),
    GANSU("甘肃口音", group = MeetingDialectGroup.REGION),
    NINGXIA("宁夏口音", group = MeetingDialectGroup.REGION),
    /** Old recordings saved before tiers existed; kept readable and reprocessable. */
    SENSE_VOICE(
        "旧版高精度",
        group = MeetingDialectGroup.PRIMARY,
        midrangeModel = MeetingModelKind.SENSE_VOICE,
        flagshipModel = MeetingModelKind.SENSE_VOICE,
        selectable = false,
    ),
    ;

    fun modelKindFor(tier: MeetingDeviceTier): MeetingModelKind? = when {
        this == SENSE_VOICE -> MeetingModelKind.SENSE_VOICE
        tier == MeetingDeviceTier.FLAGSHIP -> flagshipModel
        else -> midrangeModel
    }

    val requiresFlagship: Boolean
        get() = selectable && midrangeModel == null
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
    READING,
    DIARIZING,
    TRANSCRIBING,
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
    /** Explicit model used for the recording; null on old data means infer from [dialect]. */
    val modelKind: MeetingModelKind? = null,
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

/** In-memory live transcript shown while recording; speakers are assigned after diarization. */
data class LiveTranscriptState(
    val segments: List<TranscriptSegment> = emptyList(),
    val partialText: String = "",
    val status: String = "准备中",
    val error: String? = null,
)

/** Shared JSON configuration for persisted meeting files. */
object MeetingJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
}
