package com.yyh.aiphone.ui.meeting

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yyh.aiphone.meeting.LiveTranscriptState
import com.yyh.aiphone.meeting.MeetingForegroundService
import com.yyh.aiphone.meeting.MeetingPhase
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingSessionState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Live meeting control screen. It reads [MeetingSessionBus] instead of owning the recorder, so
 * leaving this screen (or the Activity) never stops the foreground service.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeetingSessionScreen(
    meetingId: String?,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val context = LocalContext.current
    val session by MeetingSessionBus.state.collectAsStateWithLifecycle()
    val liveTranscript by MeetingSessionBus.liveTranscript.collectAsStateWithLifecycle()

    val current = remember(session, meetingId) {
        session?.takeIf { state ->
            meetingId.isNullOrBlank() || state.meetingId == meetingId
        }
    }

    var showCancelDialog by rememberSaveable { mutableStateOf(false) }
    var cancelRequested by rememberSaveable { mutableStateOf(false) }
    var observedActive by remember { mutableStateOf(false) }

    LaunchedEffect(current?.phase) {
        if (MeetingSessionBus.isActivePhase(current?.phase)) observedActive = true
    }

    // Finished/failed meetings open the detail screen. When the route has no id (start flow),
    // only auto-open after this screen has actually observed an active session, so a stale
    // COMPLETED state from a previous meeting cannot hijack the new one.
    LaunchedEffect(current?.phase, current?.meetingId) {
        val state = current ?: return@LaunchedEffect
        val terminal = state.phase == MeetingPhase.COMPLETED ||
            state.phase == MeetingPhase.FAILED
        if (terminal &&
            state.meetingId.isNotBlank() &&
            (!meetingId.isNullOrBlank() || observedActive)
        ) {
            onOpenDetail(state.meetingId)
        } else if (state.phase == MeetingPhase.CANCELLED) {
            onBack()
        }
    }

    // Cancel deletes the meeting in the service and clears the bus. Wait briefly for that instead
    // of navigating immediately, so the home list cannot refresh before the directory is gone.
    LaunchedEffect(cancelRequested) {
        if (!cancelRequested) return@LaunchedEffect
        withTimeoutOrNull(5_000) {
            MeetingSessionBus.state.first { it == null }
        }
        onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("会议进行中") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (current == null) {
                EmptySessionCard(
                    meetingId = meetingId,
                    onOpenDetail = onOpenDetail,
                    onBack = onBack,
                )
            } else {
                SessionHeaderCard(session = current)

                when (current.phase) {
                    MeetingPhase.PREPARING,
                    MeetingPhase.IDLE,
                    -> {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(
                                        text = "正在准备会议…",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = "正在检查麦克风、通知与语音模型。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        CancelMeetingButton(
                            enabled = !cancelRequested,
                            cancelRequested = cancelRequested,
                            onClick = { showCancelDialog = true },
                        )
                    }

                    MeetingPhase.RECORDING,
                    MeetingPhase.PAUSED,
                    -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (current.phase == MeetingPhase.RECORDING) {
                                OutlinedButton(
                                    onClick = { MeetingForegroundService.pause(context) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("暂停")
                                }
                            } else {
                                Button(
                                    onClick = { MeetingForegroundService.resume(context) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("继续")
                                }
                            }
                            Button(
                                onClick = { MeetingForegroundService.stop(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("结束并保存")
                            }
                        }
                        CancelMeetingButton(
                            enabled = !cancelRequested,
                            cancelRequested = cancelRequested,
                            onClick = { showCancelDialog = true },
                        )
                        LiveTranscriptCard(
                            state = liveTranscript,
                            paused = current.phase == MeetingPhase.PAUSED,
                        )
                    }

                    MeetingPhase.FINALIZING -> {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "正在整理会议",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                Text(
                                    text = finalizeStageLabel(current.finalizeStage),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "录音已保存，麦克风与通知已释放。" +
                                        "实时转写结果会直接用于说话人分离和纪要生成；" +
                                        "完成后会自动打开会议详情。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (liveTranscript.segments.isNotEmpty()) {
                            LiveTranscriptCard(
                                state = liveTranscript,
                                paused = false,
                            )
                        }
                    }

                    MeetingPhase.FAILED -> {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "会议失败",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Text(
                                    text = current.error ?: "未知错误",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                        if (current.meetingId.isNotBlank()) {
                            Button(
                                onClick = { onOpenDetail(current.meetingId) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("查看会议详情")
                            }
                        }
                        OutlinedButton(
                            onClick = onBack,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("返回会议列表")
                        }
                    }

                    MeetingPhase.COMPLETED -> {
                        Text(
                            text = "会议已完成，正在打开详情…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = {
                                if (current.meetingId.isNotBlank()) {
                                    onOpenDetail(current.meetingId)
                                } else {
                                    onBack()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("查看会议详情")
                        }
                    }

                    MeetingPhase.CANCELLED -> {
                        Text(
                            text = "会议已取消。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(
                            onClick = onBack,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("返回会议列表")
                        }
                    }
                }

                if (current.phase == MeetingPhase.RECORDING ||
                    current.phase == MeetingPhase.PAUSED ||
                    current.phase == MeetingPhase.PREPARING
                ) {
                    Text(
                        text = "录音过程中会实时转写，段落会显示在上方；" +
                            "结束后只需说话人分离和生成会议纪要，转写已提前完成。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (showCancelDialog) {
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            title = { Text("放弃本次会议？") },
            text = {
                Text("录音和本次会议记录会被删除，且无法恢复。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCancelDialog = false
                        cancelRequested = true
                        MeetingForegroundService.cancel(context)
                    },
                ) {
                    Text("放弃会议", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCancelDialog = false }) {
                    Text("继续录音")
                }
            },
        )
    }
}

@Composable
private fun LiveTranscriptCard(
    state: LiveTranscriptState,
    paused: Boolean,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "实时转写",
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (paused && state.error == null) "已暂停" else state.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.error?.let { error ->
                Text(
                    text = "实时转写不可用：$error（停止后会自动完整转写）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val visibleSegments = state.segments.takeLast(MAX_LIVE_SEGMENTS)
            if (visibleSegments.isEmpty() && state.partialText.isBlank()) {
                Text(
                    text = if (paused) "已暂停，继续后恢复实时转写" else "正在等待语音…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                visibleSegments.forEach { segment ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "[${formatMeetingDuration(segment.startMs)}]",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = segment.text,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (state.partialText.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "[…]",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = state.partialText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (state.segments.isNotEmpty()) {
                Text(
                    text = "已转写 ${state.segments.size} 段",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private const val MAX_LIVE_SEGMENTS = 8

@Composable
private fun SessionHeaderCard(session: MeetingSessionState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RecordingDot(active = session.phase == MeetingPhase.RECORDING)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = meetingPhaseLabel(session.phase),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = session.dialect.displayName,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Text(
                text = formatMeetingDuration(session.elapsedMs),
                fontSize = 48.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = when (session.phase) {
                    MeetingPhase.RECORDING -> "正在录音，返回或锁屏不会停止录音"
                    MeetingPhase.PAUSED -> "麦克风已释放，点击继续恢复录音"
                    MeetingPhase.PREPARING -> "准备中"
                    MeetingPhase.FINALIZING -> "正在转写并生成纪要"
                    else -> meetingPhaseLabel(session.phase)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun RecordingDot(active: Boolean) {
    val transition = rememberInfiniteTransition(label = "meeting-pulse")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (active) 0.3f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "meeting-pulse-alpha",
    )
    Box(
        modifier = Modifier
            .size(12.dp)
            .background(
                color = if (active) {
                    Color(0xFFD32F2F).copy(alpha = alpha)
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f)
                },
                shape = CircleShape,
            ),
    )
}

@Composable
private fun CancelMeetingButton(
    enabled: Boolean,
    cancelRequested: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (cancelRequested) "正在放弃会议…" else "放弃本次会议",
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun EmptySessionCard(
    meetingId: String?,
    onOpenDetail: (String) -> Unit,
    onBack: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "没有进行中的会议",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (meetingId.isNullOrBlank()) {
                    "当前没有会议在录制或整理。可以从会议助手首页开始新的会议。"
                } else {
                    "会议状态不可用，可能已结束或应用进程已重启。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!meetingId.isNullOrBlank()) {
                Button(
                    onClick = { onOpenDetail(meetingId) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("查看会议详情")
                }
            }
            OutlinedButton(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("返回会议列表")
            }
        }
    }
}
