package com.yyh.aiphone.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yyh.aiphone.debug.AppLog
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugLogScreen(
    viewModel: SettingsViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val entries by AppLog.entries.collectAsStateWithLifecycle()
    val exportState by viewModel.exportState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = remember(context) {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    val listState = rememberLazyListState()

    var filterName by rememberSaveable { mutableStateOf<String?>(null) }
    val filter = filterName?.let { name -> AppLog.Level.entries.firstOrNull { it.name == name } }
    val filtered = remember(entries, filter) {
        if (filter == null) entries else entries.filter { it.level == filter }
    }

    LaunchedEffect(filtered.lastOrNull()?.timestamp, filterName) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }

    val warningColor = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFE65100)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("调试日志") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                },
                actions = {
                    TextButton(
                        onClick = {
                            if (filtered.isEmpty()) {
                                scope.launch { snackbarHostState.showSnackbar("暂无日志可复制") }
                            } else {
                                val text = filtered.joinToString(separator = "\n") { AppLog.formatEntry(it) }
                                clipboard.setPrimaryClip(ClipData.newPlainText("AI Phone 日志", text))
                                scope.launch {
                                    snackbarHostState.showSnackbar("已复制 ${filtered.size} 条日志")
                                }
                            }
                        },
                    ) {
                        Text("复制")
                    }
                    TextButton(
                        onClick = {
                            viewModel.exportDiagnostics()
                            scope.launch { snackbarHostState.showSnackbar("正在生成诊断包…") }
                        },
                        enabled = exportState !is ExportUiState.Working,
                    ) {
                        Text("导出")
                    }
                    TextButton(
                        onClick = {
                            viewModel.clearLogs()
                            scope.launch { snackbarHostState.showSnackbar("日志已清空") }
                        },
                    ) {
                        Text("清空")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = filter == null,
                    onClick = { filterName = null },
                    label = { Text("全部") },
                )
                AppLog.Level.entries.forEach { level ->
                    FilterChip(
                        selected = filter == level,
                        onClick = { filterName = level.name },
                        label = { Text(level.name) },
                    )
                }
            }
            HorizontalDivider()

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无日志",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filtered) { entry ->
                            LogRow(entry = entry, warningColor = warningColor)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: AppLog.Entry, warningColor: Color) {
    val color = when (entry.level) {
        AppLog.Level.ERROR -> MaterialTheme.colorScheme.error
        AppLog.Level.WARN -> warningColor
        AppLog.Level.INFO -> MaterialTheme.colorScheme.onSurface
        AppLog.Level.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val text = buildString {
        append(AppLog.formatTime(entry.timestamp, "MM-dd HH:mm:ss.SSS"))
        append(' ')
        append(entry.level.name)
        append('/')
        append(entry.tag)
        append(": ")
        append(entry.message)
        if (!entry.throwable.isNullOrBlank()) {
            append('\n')
            append(entry.throwable)
        }
    }
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = color,
    )
}
