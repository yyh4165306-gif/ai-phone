package com.yyh.aiphone.ui.meeting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aiphone.meeting.MeetingMeta
import com.yyh.aiphone.meeting.MeetingPhase
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingTranscript
import com.yyh.aiphone.meeting.SpeakerInfo
import com.yyh.aiphone.meeting.SummaryStatus
import kotlinx.coroutines.delay

/**
 * Persisted meeting view: Markdown summary, speaker-labelled transcript and file operations.
 * While the app-level processor is finalizing this meeting, the screen polls the repository and
 * refreshes automatically.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeetingDetailScreen(
    meetingId: String,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    viewModel: MeetingDetailViewModel = viewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val session by MeetingSessionBus.state.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var renameTarget by remember { mutableStateOf<SpeakerInfo?>(null) }
    var renameText by remember { mutableStateOf("") }
    var showDeleteAudioDialog by remember { mutableStateOf(false) }
    var showDeleteMeetingDialog by remember { mutableStateOf(false) }

    LaunchedEffect(meetingId) {
        viewModel.load(meetingId)
    }

    LaunchedEffect(state.deleted) {
        if (state.deleted) onBack()
    }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        viewModel.consumeMessage()
        snackbarHostState.showSnackbar(message)
    }

    val busFinalizing = session?.meetingId == meetingId &&
        session?.phase == MeetingPhase.FINALIZING
    val metaFinalizing = state.meta?.phase == MeetingPhase.FINALIZING
    val isFinalizing = busFinalizing || metaFinalizing
    val summaryGenerating = state.meta?.summaryStatus == SummaryStatus.GENERATING

    // Refresh when the processor publishes a new stage (transcript saved, summary saved, done).
    LaunchedEffect(session?.phase, session?.finalizeStage) {
        if (session?.meetingId == meetingId) viewModel.refresh()
    }

    LaunchedEffect(isFinalizing || summaryGenerating) {
        if (!isFinalizing && !summaryGenerating) return@LaunchedEffect
        while (true) {
            delay(1_000)
            viewModel.refresh()
        }
    }

    val meta = state.meta
    val transcript = state.transcript
    val summary = state.summary

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("会议详情") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        when {
            state.loading && meta == null -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            meta == null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = state.error ?: "会议不存在或已删除",
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                    Text("返回会议列表")
                }
            }

            else -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                MeetingDetailHeader(meta = meta, transcript = transcript)

                if (isFinalizing) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "正在整理会议",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = finalizeStageLabel(
                                    session?.finalizeStage ?: meta.finalizeStage,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (meta.phase == MeetingPhase.FAILED || !meta.error.isNullOrBlank()) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Text(
                            text = "处理失败：${meta.error ?: "未知错误"}",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }

                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("纪要") },
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("转写") },
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("文件") },
                    )
                }

                when (selectedTab) {
                    0 -> SummaryTab(
                        meta = meta,
                        transcript = transcript,
                        summary = summary,
                        regenerating = state.regenerating,
                        finalizing = isFinalizing,
                        onRegenerate = viewModel::regenerateSummary,
                        onCopy = {
                            copyText(context, summary.orEmpty())
                        },
                        onShare = {
                            shareText(context, summary.orEmpty())
                        },
                    )

                    1 -> TranscriptTab(
                        meta = meta,
                        transcript = transcript,
                        onRenameSpeaker = { speaker ->
                            renameTarget = speaker
                            renameText = speaker.displayName
                        },
                    )

                    else -> FilesTab(
                        meta = meta,
                        deleting = state.deleting,
                        reprocessing = state.reprocessing,
                        flagshipReady = state.flagshipReady,
                        onReprocessFlagship = viewModel::reprocessWithFlagship,
                        onDeleteAudio = { showDeleteAudioDialog = true },
                        onDeleteMeeting = { showDeleteMeetingDialog = true },
                    )
                }
            }
        }
    }

    renameTarget?.let { speaker ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名说话人") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("显示名称") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = renameText.trim()
                        if (name.isNotEmpty()) {
                            viewModel.renameSpeaker(speaker.id, name)
                            renameTarget = null
                        }
                    },
                    enabled = renameText.isNotBlank(),
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("取消")
                }
            },
        )
    }

    if (showDeleteAudioDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteAudioDialog = false },
            title = { Text("删除音频文件？") },
            text = { Text("只删除录音文件，转写和会议纪要保持不变。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteAudioDialog = false
                        viewModel.deleteAudio()
                    },
                ) {
                    Text("删除音频", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAudioDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showDeleteMeetingDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteMeetingDialog = false },
            title = { Text("删除整场会议？") },
            text = { Text("音频、转写和纪要都会被删除，且无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteMeetingDialog = false
                        viewModel.deleteMeeting()
                    },
                ) {
                    Text("删除会议", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteMeetingDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun MeetingDetailHeader(
    meta: MeetingMeta,
    transcript: MeetingTranscript?,
) {
    val speakerCount = (transcript?.speakers ?: meta.speakers).size
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = meta.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = formatMeetingDateTime(meta.startedAt ?: meta.createdAt) +
                    " · " + formatMeetingDuration(meta.durationMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    text = meta.dialect.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "$speakerCount 位说话人",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = meetingPhaseLabel(meta.phase),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (meta.phase == MeetingPhase.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun SummaryTab(
    meta: MeetingMeta,
    transcript: MeetingTranscript?,
    summary: String?,
    regenerating: Boolean,
    finalizing: Boolean,
    onRegenerate: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
) {
    val hasSummary = !summary.isNullOrBlank()
    val hasTranscript = transcript?.segments?.any { it.text.isNotBlank() } == true
    val generating = regenerating || meta.summaryStatus == SummaryStatus.GENERATING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when {
            generating -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = "正在生成会议纪要…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            hasSummary -> {
                if (meta.summaryStatus == SummaryStatus.FAILED) {
                    Text(
                        text = "上次重新生成失败，以下为已保存的纪要。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                SelectionContainer {
                    MarkdownPreview(markdown = summary.orEmpty())
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f)) {
                        Text("复制 Markdown")
                    }
                    Button(onClick = onShare, modifier = Modifier.weight(1f)) {
                        Text("分享文本")
                    }
                }
            }

            else -> {
                Text(
                    text = when (meta.summaryStatus) {
                        SummaryStatus.NOT_CONFIGURED ->
                            "尚未配置模型 API，无法生成会议纪要。" +
                                "请到手机助手设置填写 Base URL、API Key 和模型。"

                        SummaryStatus.FAILED ->
                            "会议纪要生成失败：${meta.error ?: "未知错误"}"

                        SummaryStatus.EMPTY_TRANSCRIPT ->
                            "没有可总结的转写内容。"

                        SummaryStatus.NOT_STARTED -> "尚未生成会议纪要。"
                        SummaryStatus.GENERATING -> "正在生成会议纪要…"
                        SummaryStatus.READY -> "纪要文件缺失，可重新生成。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (meta.summaryStatus) {
                        SummaryStatus.FAILED, SummaryStatus.NOT_CONFIGURED ->
                            MaterialTheme.colorScheme.error

                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }

        OutlinedButton(
            onClick = onRegenerate,
            enabled = hasTranscript && !generating && !finalizing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    generating -> "正在生成…"
                    hasSummary -> "重新生成纪要"
                    else -> "生成纪要"
                },
            )
        }
        if (!hasTranscript) {
            Text(
                text = "没有转写内容，无法生成纪要。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (finalizing) {
            Text(
                text = "会议仍在整理，完成后即可重新生成纪要。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "重新生成只使用已保存的转写，不会重新处理整段录音。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TranscriptTab(
    meta: MeetingMeta,
    transcript: MeetingTranscript?,
    onRenameSpeaker: (SpeakerInfo) -> Unit,
) {
    val segments = transcript?.segments.orEmpty()
    val speakers = transcript?.speakers ?: meta.speakers
    if (segments.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "暂无转写内容。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(segments, key = { it.id }) { segment ->
            val speaker = speakers.firstOrNull { it.id == segment.speakerId }
            val speakerName = speaker?.displayName ?: "说话人${segment.speakerId ?: 1}"
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = speakerName,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (speaker != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.clickable(enabled = speaker != null) {
                            if (speaker != null) onRenameSpeaker(speaker)
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "[${formatMeetingDuration(segment.startMs)}]",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = segment.text,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun FilesTab(
    meta: MeetingMeta,
    deleting: Boolean,
    reprocessing: Boolean,
    flagshipReady: Boolean,
    onReprocessFlagship: (Int?) -> Unit,
    onDeleteAudio: () -> Unit,
    onDeleteMeeting: () -> Unit,
) {
    // Deleting the WAV or directory while the processor is reading it would corrupt the meeting.
    val busy = MeetingSessionBus.isActivePhase(meta.phase) || reprocessing
    var selectedSpeakers by remember(meta.id, meta.expectedSpeakers) {
        mutableStateOf(meta.expectedSpeakers)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "音频文件",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (meta.audioFile != null) {
                    Text(
                        text = "大小：${formatMeetingSize(meta.audioBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "说话人数（重转写时生效）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val options: List<Int?> = listOf(null, 2, 3, 4, 5, 6)
                        options.forEach { count ->
                            FilterChip(
                                selected = selectedSpeakers == count,
                                onClick = { selectedSpeakers = count },
                                label = { Text(if (count == null) "自动" else "${count}人") },
                            )
                        }
                    }
                    Button(
                        onClick = { onReprocessFlagship(selectedSpeakers) },
                        enabled = !busy && flagshipReady,
                    ) {
                        Text(
                            if (reprocessing) {
                                "正在用旗舰模型重新转写…"
                            } else {
                                "用旗舰模型重新转写"
                            },
                        )
                    }
                    if (!flagshipReady) {
                        Text(
                            text = "如需用 Fun-ASR-Nano 旗舰全国方言模型重新转写，" +
                                "请先在会议助手主页下载「旗舰 · 全国方言高精度」模型。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = onDeleteAudio, enabled = !busy) {
                        Text("删除音频")
                    }
                    Text(
                        text = if (busy) {
                            "会议仍在录制或整理，结束后才能删除音频。"
                        } else {
                            "只删除录音文件，转写和纪要会保留。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "音频已删除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "删除会议",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = "删除音频、转写和纪要，无法恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Button(
                    onClick = onDeleteMeeting,
                    enabled = !deleting && !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(if (deleting) "正在删除…" else "删除整场会议")
                }
                if (busy) {
                    Text(
                        text = "会议仍在录制或整理，结束后才能删除整场会议。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }
}

private fun copyText(context: Context, text: String) {
    if (text.isBlank()) return
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("会议纪要", text))
}

private fun shareText(context: Context, text: String) {
    if (text.isBlank()) return
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享会议纪要"))
    }
}
