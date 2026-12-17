package com.yyh.aiphone.ui.hub

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aiphone.BuildConfig
import com.yyh.aiphone.agent.AgentStatus
import com.yyh.aiphone.meeting.MeetingModelRegistry
import com.yyh.aiphone.meeting.MeetingSessionBus
import com.yyh.aiphone.meeting.MeetingSessionState
import com.yyh.aiphone.service.RunMode
import com.yyh.aiphone.ui.SettingsViewModel
import com.yyh.aiphone.ui.meeting.formatMeetingDateTime
import com.yyh.aiphone.ui.meeting.formatMeetingDuration

/**
 * Unified entry point. Every card is a read-only summary; only navigation happens on tap.
 */
@Composable
fun FeatureHubScreen(
    settingsViewModel: SettingsViewModel,
    onOpenPhoneSettings: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenMeetingHome: () -> Unit,
    onOpenMeetingSession: (String?) -> Unit,
    viewModel: FeatureHubViewModel = viewModel(),
) {
    val serviceState by settingsViewModel.serviceState.collectAsStateWithLifecycle()
    val accessibilityEnabled by settingsViewModel.accessibilityEnabled.collectAsStateWithLifecycle()
    val agentState by settingsViewModel.agentState.collectAsStateWithLifecycle()
    val asrStatus by settingsViewModel.asrStatus.collectAsStateWithLifecycle()
    val ttsStatus by settingsViewModel.ttsStatus.collectAsStateWithLifecycle()

    val session by viewModel.session.collectAsStateWithLifecycle()
    val meetings by viewModel.meetings.collectAsStateWithLifecycle()
    val readyModelCount by viewModel.readyModelCount.collectAsStateWithLifecycle()
    val diarizationReady by viewModel.diarizationReady.collectAsStateWithLifecycle()

    val activeSession = session?.takeIf { MeetingSessionBus.isActivePhase(it.phase) }
    val recentMeeting = meetings.firstOrNull()

    // Refresh after returning from system accessibility settings; the manager list is stale on
    // some Samsung builds, so the secure-setting fallback must be re-read on resume.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        settingsViewModel.refreshSystemStatus()
    }

    val successColor = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val warningColor = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFE65100)

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "AI Phone",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "省电型无障碍 GUI Agent · 功能中心",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "版本 ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        activeSession?.let { state ->
            ActiveMeetingBanner(
                session = state,
                onClick = {
                    onOpenMeetingSession(state.meetingId.takeIf { it.isNotBlank() })
                },
            )
        }

        HubCard(
            title = "手机助手",
            subtitle = "无障碍 GUI Agent · 语音与模型设置",
            onClick = onOpenPhoneSettings,
        ) {
            HubInfoRow(
                label = "无障碍",
                value = when {
                    !accessibilityEnabled -> "未开启"
                    serviceState.connected && serviceState.mode == RunMode.IDLE ->
                        "已连接 · 待机中"

                    serviceState.connected -> "已连接 · 运行中"
                    else -> "已开启 · 未连接"
                },
                valueColor = when {
                    !accessibilityEnabled -> warningColor
                    serviceState.connected -> successColor
                    else -> warningColor
                },
            )
            HubInfoRow(
                label = "Agent",
                value = agentStatusLabel(agentState.status),
                valueColor = when (agentState.status) {
                    AgentStatus.RUNNING,
                    AgentStatus.WAITING_HUMAN,
                    AgentStatus.WAITING_CHOICE,
                    -> MaterialTheme.colorScheme.primary

                    AgentStatus.ERROR -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            HubInfoRow(
                label = "语音",
                value = "识别模型${if (asrStatus.isReady) "已就绪" else "未下载"} · " +
                    "播报模型${if (ttsStatus.isReady) "已就绪" else "未下载"}",
            )
        }

        HubCard(
            title = "会议助手",
            subtitle = "录音 · 区分说话人 · 离线转写 · 会议纪要",
            onClick = onOpenMeetingHome,
        ) {
            HubInfoRow(
                label = "方言",
                value = activeSession?.dialect?.displayName ?: "普通话（默认）",
            )
            HubInfoRow(
                label = "模型",
                value = "$readyModelCount/${MeetingModelRegistry.primaryModelKinds.size} 个模型已就绪 · " +
                    "说话人分离${if (diarizationReady) "已就绪" else "未下载"}",
                valueColor = if (readyModelCount > 0) successColor else warningColor,
            )
            HubInfoRow(
                label = "最近会议",
                value = recentMeeting?.let { meeting ->
                    "${meeting.title} · ${formatMeetingDateTime(meeting.createdAt)}"
                } ?: "暂无会议记录",
                maxLines = 2,
            )
            if (activeSession != null) {
                HubInfoRow(
                    label = "进行中",
                    value = "${formatMeetingDuration(activeSession.elapsedMs)} · " +
                        activeSession.dialect.displayName,
                    valueColor = MaterialTheme.colorScheme.primary,
                )
            }
        }

        HubCard(
            title = "调试与诊断",
            subtitle = "运行日志 · 崩溃记录 · 诊断包",
            onClick = onOpenLogs,
        ) {
            Text(
                text = "查看实时日志、按级别筛选、复制或清空日志。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "诊断包导出位于手机助手设置 → 诊断与维护。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        }
    }
}

@Composable
private fun ActiveMeetingBanner(
    session: MeetingSessionState,
    onClick: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "会议进行中 ${formatMeetingDuration(session.elapsedMs)}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    text = "${session.dialect.displayName} · " +
                        when (session.phase) {
                            com.yyh.aiphone.meeting.MeetingPhase.FINALIZING -> "正在整理"
                            else -> "点击返回会议"
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
            Text(
                text = "进入",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun HubCard(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "打开",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            content()
        }
    }
}

@Composable
private fun HubInfoRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    maxLines: Int = 1,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun agentStatusLabel(status: AgentStatus): String = when (status) {
    AgentStatus.IDLE -> "空闲"
    AgentStatus.RUNNING -> "执行中"
    AgentStatus.WAITING_HUMAN -> "等待人工确认"
    AgentStatus.WAITING_CHOICE -> "等待选择"
    AgentStatus.DONE -> "已完成"
    AgentStatus.ERROR -> "出错"
}
