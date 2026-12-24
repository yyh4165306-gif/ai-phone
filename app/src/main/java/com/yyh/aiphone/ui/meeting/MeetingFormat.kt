package com.yyh.aiphone.ui.meeting

import com.yyh.aiphone.asr.AsrModelPhase
import com.yyh.aiphone.meeting.DiarizationModelPhase
import com.yyh.aiphone.meeting.DiarizationStatus
import com.yyh.aiphone.meeting.FinalizeStage
import com.yyh.aiphone.meeting.MeetingPhase
import com.yyh.aiphone.meeting.SummaryStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formats a recording duration as `mm:ss`, or `h:mm:ss` once it passes one hour. */
fun formatMeetingDuration(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}

/** Formats a meeting timestamp for lists and the detail header. */
fun formatMeetingDateTime(timestamp: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(timestamp))

fun formatMeetingSize(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes >= 1024L * 1024L * 1024L ->
        "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))

    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

fun asrPhaseLabel(phase: AsrModelPhase): String = when (phase) {
    AsrModelPhase.NOT_DOWNLOADED -> "未下载"
    AsrModelPhase.DOWNLOADING -> "下载中"
    AsrModelPhase.VERIFYING -> "校验中"
    AsrModelPhase.EXTRACTING -> "解压中"
    AsrModelPhase.READY -> "已就绪"
    AsrModelPhase.ERROR -> "失败"
}

fun meetingPhaseLabel(phase: MeetingPhase): String = when (phase) {    MeetingPhase.IDLE -> "未开始"
    MeetingPhase.PREPARING -> "准备中"
    MeetingPhase.RECORDING -> "录音中"
    MeetingPhase.PAUSED -> "已暂停"
    MeetingPhase.FINALIZING -> "转写中"
    MeetingPhase.COMPLETED -> "已完成"
    MeetingPhase.FAILED -> "失败"
    MeetingPhase.CANCELLED -> "已取消"
}

fun finalizeStageLabel(stage: FinalizeStage): String = when (stage) {
    FinalizeStage.STOPPED -> "准备整理会议…"
    FinalizeStage.READING -> "正在读取录音…"
    FinalizeStage.DIARIZING -> "正在区分说话人…"
    FinalizeStage.TRANSCRIBING -> "正在转写…"
    FinalizeStage.TRANSCRIBED -> "正在生成纪要…"
    FinalizeStage.DIARIZED -> "正在生成纪要…"
    FinalizeStage.SUMMARY_READY -> "正在保存纪要…"
    FinalizeStage.COMPLETED -> "即将完成…"
}

fun summaryStatusLabel(status: SummaryStatus): String = when (status) {
    SummaryStatus.NOT_CONFIGURED -> "未配置模型 API"
    SummaryStatus.NOT_STARTED -> "尚未生成"
    SummaryStatus.GENERATING -> "正在生成"
    SummaryStatus.READY -> "已生成"
    SummaryStatus.FAILED -> "生成失败"
    SummaryStatus.EMPTY_TRANSCRIPT -> "无转写内容"
}

fun diarizationPhaseLabel(phase: DiarizationModelPhase): String = when (phase) {
    DiarizationModelPhase.NOT_DOWNLOADED -> "未下载"
    DiarizationModelPhase.DOWNLOADING -> "下载中"
    DiarizationModelPhase.VERIFYING -> "校验中"
    DiarizationModelPhase.EXTRACTING -> "解压中"
    DiarizationModelPhase.READY -> "已就绪"
    DiarizationModelPhase.ERROR -> "失败"
}

fun diarizationStatusLabel(status: DiarizationStatus): String = when (status) {
    DiarizationStatus.DISABLED -> "未启用"
    DiarizationStatus.MODEL_MISSING -> "模型未下载"
    DiarizationStatus.PENDING -> "等待处理"
    DiarizationStatus.RUNNING -> "区分中"
    DiarizationStatus.READY -> "已区分"
    DiarizationStatus.FAILED -> "区分失败"
    DiarizationStatus.SKIPPED -> "已跳过"
}
