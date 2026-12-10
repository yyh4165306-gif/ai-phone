package com.yyh.aiphone

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aiphone.debug.DiagnosticsExporter
import com.yyh.aiphone.meeting.MeetingNotification
import com.yyh.aiphone.meeting.MeetingRepository
import com.yyh.aiphone.ui.DebugLogScreen
import com.yyh.aiphone.ui.ExportUiState
import com.yyh.aiphone.ui.ScreenshotUiState
import com.yyh.aiphone.ui.SettingsScreen
import com.yyh.aiphone.ui.SettingsViewModel
import com.yyh.aiphone.ui.hub.FeatureHubScreen
import com.yyh.aiphone.ui.meeting.MeetingDetailScreen
import com.yyh.aiphone.ui.meeting.MeetingHomeScreen
import com.yyh.aiphone.ui.meeting.MeetingSessionScreen
import com.yyh.aiphone.ui.theme.AiPhoneTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    /** Set by onCreate and onNewIntent; consumed by Compose to apply notification routing. */
    private val navigationIntents = MutableStateFlow<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        navigationIntents.value = consumeNavigationIntent(intent)
        setContent {
            AiPhoneTheme {
                val viewModel: SettingsViewModel = viewModel()
                var route by rememberSaveable { mutableStateOf(ROUTE_HUB) }
                val snackbarHostState = remember { SnackbarHostState() }
                val context = LocalContext.current
                val navigationIntent by navigationIntents.collectAsStateWithLifecycle()

                LaunchedEffect(navigationIntent) {
                    val target = navigationTarget(navigationIntent) ?: return@LaunchedEffect
                    route = target
                    navigationIntents.value = null
                }

                LaunchedEffect(viewModel) {
                    viewModel.exportState.collect { state ->
                        when (state) {
                            is ExportUiState.Ready -> {
                                val shared = runCatching {
                                    DiagnosticsExporter.share(context, state.file)
                                }.isSuccess
                                viewModel.consumeExport()
                                launch {
                                    snackbarHostState.showSnackbar(
                                        if (shared) {
                                            "诊断包已生成，请选择分享方式"
                                        } else {
                                            "诊断包已生成，但无法打开分享面板"
                                        },
                                    )
                                }
                            }
                            is ExportUiState.Error -> {
                                val message = state.message
                                viewModel.consumeExport()
                                launch { snackbarHostState.showSnackbar("导出失败：$message") }
                            }
                            else -> Unit
                        }
                    }
                }

                LaunchedEffect(viewModel) {
                    viewModel.screenshotShareState.collect { state ->
                        when (state) {
                            is ScreenshotUiState.Ready -> {
                                val shared = runCatching {
                                    DiagnosticsExporter.shareScreenshot(context, state.file)
                                }.isSuccess
                                viewModel.consumeScreenshotShare()
                                snackbarHostState.showSnackbar(
                                    when {
                                        state.black ->
                                            "截屏完成，但画面全黑（可能受安全保护）。已保存并尝试分享"
                                        shared -> "截屏已保存，请选择分享方式"
                                        else -> "截屏已保存，但无法打开分享面板"
                                    },
                                )
                            }
                            is ScreenshotUiState.Failure -> {
                                val message = state.message
                                viewModel.consumeScreenshotShare()
                                snackbarHostState.showSnackbar("截屏失败：$message")
                            }
                            else -> Unit
                        }
                    }
                }

                BackHandler(enabled = route != ROUTE_HUB) {
                    route = parentRoute(route)
                }

                when {
                    route == ROUTE_HUB -> FeatureHubScreen(
                        settingsViewModel = viewModel,
                        onOpenPhoneSettings = { route = ROUTE_SETTINGS },
                        onOpenLogs = { route = ROUTE_LOGS },
                        onOpenMeetingHome = { route = ROUTE_MEETING_HOME },
                        onOpenMeetingSession = { meetingId ->
                            route = if (meetingId.isNullOrBlank()) {
                                ROUTE_MEETING_SESSION
                            } else {
                                meetingSessionRoute(meetingId)
                            }
                        },
                    )

                    route == ROUTE_SETTINGS -> SettingsScreen(
                        viewModel = viewModel,
                        snackbarHostState = snackbarHostState,
                        onBack = { route = ROUTE_HUB },
                        onOpenLogs = { route = ROUTE_LOGS },
                    )

                    route == ROUTE_LOGS -> DebugLogScreen(
                        viewModel = viewModel,
                        snackbarHostState = snackbarHostState,
                        onBack = { route = ROUTE_HUB },
                    )

                    route == ROUTE_MEETING_HOME -> MeetingHomeScreen(
                        settingsViewModel = viewModel,
                        snackbarHostState = snackbarHostState,
                        onBack = { route = ROUTE_HUB },
                        onOpenSession = { meetingId ->
                            route = if (meetingId.isNullOrBlank()) {
                                ROUTE_MEETING_SESSION
                            } else {
                                meetingSessionRoute(meetingId)
                            }
                        },
                        onOpenDetail = { meetingId -> route = meetingDetailRoute(meetingId) },
                    )

                    route == ROUTE_MEETING_SESSION ||
                        route.startsWith(ROUTE_MEETING_SESSION_PREFIX) -> {
                        val meetingId = route
                            .removePrefix(ROUTE_MEETING_SESSION_PREFIX)
                            .takeIf { route != ROUTE_MEETING_SESSION }
                        MeetingSessionScreen(
                            meetingId = meetingId,
                            onBack = { route = ROUTE_MEETING_HOME },
                            onOpenDetail = { id -> route = meetingDetailRoute(id) },
                        )
                    }

                    route.startsWith(ROUTE_MEETING_DETAIL_PREFIX) -> {
                        val meetingId = route.removePrefix(ROUTE_MEETING_DETAIL_PREFIX)
                        MeetingDetailScreen(
                            meetingId = meetingId,
                            snackbarHostState = snackbarHostState,
                            onBack = { route = ROUTE_MEETING_HOME },
                        )
                    }

                    else -> FeatureHubScreen(
                        settingsViewModel = viewModel,
                        onOpenPhoneSettings = { route = ROUTE_SETTINGS },
                        onOpenLogs = { route = ROUTE_LOGS },
                        onOpenMeetingHome = { route = ROUTE_MEETING_HOME },
                        onOpenMeetingSession = { meetingId ->
                            route = if (meetingId.isNullOrBlank()) {
                                ROUTE_MEETING_SESSION
                            } else {
                                meetingSessionRoute(meetingId)
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        navigationIntents.value = consumeNavigationIntent(intent)
        setIntent(intent)
    }

    /**
     * Copies the routing extras and removes them from the Activity's own intent. Without this a
     * configuration change would replay an old notification tap and reset the current screen.
     */
    private fun consumeNavigationIntent(intent: Intent): Intent {
        val copy = Intent(intent)
        intent.removeExtra(MeetingNotification.EXTRA_MEETING_ID)
        intent.removeExtra(MeetingNotification.EXTRA_OPEN_MODE)
        return copy
    }

    private fun navigationTarget(intent: Intent?): String? {
        if (intent == null) return null
        val meetingId = intent.getStringExtra(MeetingNotification.EXTRA_MEETING_ID)
        if (meetingId.isNullOrBlank() || !MeetingRepository.isValidMeetingId(meetingId)) {
            return null
        }
        return when (intent.getStringExtra(MeetingNotification.EXTRA_OPEN_MODE)) {
            OPEN_MODE_DETAIL -> meetingDetailRoute(meetingId)
            else -> meetingSessionRoute(meetingId)
        }
    }

    private fun parentRoute(route: String): String = when {
        route == ROUTE_SETTINGS || route == ROUTE_LOGS || route == ROUTE_MEETING_HOME ->
            ROUTE_HUB

        route == ROUTE_MEETING_SESSION ||
            route.startsWith(ROUTE_MEETING_SESSION_PREFIX) ||
            route.startsWith(ROUTE_MEETING_DETAIL_PREFIX) -> ROUTE_MEETING_HOME

        else -> ROUTE_HUB
    }

    private companion object {
        const val ROUTE_HUB = "hub"
        const val ROUTE_SETTINGS = "phone_settings"
        const val ROUTE_LOGS = "logs"
        const val ROUTE_MEETING_HOME = "meeting_home"
        const val ROUTE_MEETING_SESSION = "meeting_session"
        const val ROUTE_MEETING_SESSION_PREFIX = "meeting_session/"
        const val ROUTE_MEETING_DETAIL_PREFIX = "meeting_detail/"
        const val OPEN_MODE_DETAIL = "detail"

        fun meetingSessionRoute(meetingId: String): String =
            "$ROUTE_MEETING_SESSION_PREFIX$meetingId"

        fun meetingDetailRoute(meetingId: String): String =
            "$ROUTE_MEETING_DETAIL_PREFIX$meetingId"
    }
}
