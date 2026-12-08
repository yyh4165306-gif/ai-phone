package com.yyh.aiphone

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
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aiphone.debug.DiagnosticsExporter
import com.yyh.aiphone.ui.DebugLogScreen
import com.yyh.aiphone.ui.ExportUiState
import com.yyh.aiphone.ui.ScreenshotUiState
import com.yyh.aiphone.ui.SettingsScreen
import com.yyh.aiphone.ui.SettingsViewModel
import com.yyh.aiphone.ui.theme.AiPhoneTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AiPhoneTheme {
                val viewModel: SettingsViewModel = viewModel()
                var screen by rememberSaveable { mutableStateOf(SCREEN_SETTINGS) }
                val snackbarHostState = remember { SnackbarHostState() }
                val context = LocalContext.current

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

                BackHandler(enabled = screen == SCREEN_LOGS) {
                    screen = SCREEN_SETTINGS
                }

                when (screen) {
                    SCREEN_LOGS -> DebugLogScreen(
                        viewModel = viewModel,
                        snackbarHostState = snackbarHostState,
                        onBack = { screen = SCREEN_SETTINGS },
                    )
                    else -> SettingsScreen(
                        viewModel = viewModel,
                        snackbarHostState = snackbarHostState,
                        onOpenLogs = { screen = SCREEN_LOGS },
                    )
                }
            }
        }
    }

    private companion object {
        const val SCREEN_SETTINGS = "settings"
        const val SCREEN_LOGS = "logs"
    }
}
