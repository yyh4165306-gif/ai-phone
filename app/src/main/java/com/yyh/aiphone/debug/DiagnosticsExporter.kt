package com.yyh.aiphone.debug

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.yyh.aiphone.BuildConfig
import com.yyh.aiphone.data.AppSettings
import com.yyh.aiphone.service.SelectToSpeakHelper
import com.yyh.aiphone.service.ServiceState
import com.yyh.aiphone.service.ShizukuStatus
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds an app-private diagnostic zip and shares it through the system share sheet.
 * The zip always lives inside cacheDir/diagnostics, matching res/xml/file_paths.xml.
 */
object DiagnosticsExporter {

    private const val DIAGNOSTICS_DIR = "diagnostics"

    fun build(
        context: Context,
        settings: AppSettings,
        shizukuStatus: ShizukuStatus,
        accessibilityStatus: Boolean,
        serviceState: ServiceState,
    ): File {
        val appContext = context.applicationContext
        val diagnosticsDir = File(appContext.cacheDir, DIAGNOSTICS_DIR)
        if (!diagnosticsDir.exists() && !diagnosticsDir.mkdirs()) {
            throw IOException("无法创建诊断目录")
        }

        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zipFile = File(diagnosticsDir, "ai-phone-diagnostics-$timestamp.zip")
        val logcat = captureLogcat()

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zip ->
                writeText(
                    zip,
                    "device-info.txt",
                    buildDeviceInfo(appContext, settings, shizukuStatus, accessibilityStatus, serviceState),
                )
                writeText(zip, "settings.txt", buildSettingsText(settings))
                writeText(zip, "app.log", AppLog.exportText().ifBlank { "(暂无应用日志)" })
                CrashHandler.listCrashLogs(appContext).forEach { crashFile ->
                    writeFile(zip, crashFile.name, crashFile)
                }
                writeText(zip, "logcat-own.txt", logcat)
                // Include the most recent debug screenshots so a failed share sheet still leaves
                // usable evidence for remote debugging.
                val screensDir = File(appContext.cacheDir, "diagnostics/screens")
                screensDir.listFiles { file -> file.isFile && file.name.endsWith(".jpg") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(5)
                    ?.forEach { screen -> writeFile(zip, "screens/${screen.name}", screen) }
            }
        } catch (error: Throwable) {
            zipFile.delete()
            throw error
        }

        pruneOldZips(diagnosticsDir, keep = 5, current = zipFile)
        return zipFile
    }

    fun share(context: Context, file: File): File {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "AI Phone 诊断包")
            clipData = ClipData.newRawUri("diagnostics", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享 AI Phone 诊断包").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
        return file
    }

    fun shareScreenshot(context: Context, file: File): File {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "AI Phone 截屏")
            clipData = ClipData.newRawUri("screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享 AI Phone 截屏").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
        return file
    }

    private fun buildDeviceInfo(
        context: Context,
        settings: AppSettings,
        shizukuStatus: ShizukuStatus,
        accessibilityStatus: Boolean,
        serviceState: ServiceState,
    ): String = buildString {
        appendLine("生成时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
        appendLine("应用: ${context.packageName} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("系统: Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("指纹: ${Build.FINGERPRINT}")
        appendLine("Shizuku: ${shizukuStatus.label}")
        appendLine("无障碍服务: ${if (accessibilityStatus) "已开启" else "未开启"}")
        val selectToSpeak = SelectToSpeakHelper.detect(context)
        appendLine("随选朗读/屏幕朗读: ${if (selectToSpeak.enabled) "已开启" else "未开启"}")
        val enabledServices = selectToSpeak.services
        val servicesPreview = enabledServices.take(10).joinToString(", ").ifBlank { "(无)" }
        val servicesSuffix = if (enabledServices.size > 10) {
            " …（共 ${enabledServices.size} 个）"
        } else {
            ""
        }
        appendLine("已启用无障碍服务: $servicesPreview$servicesSuffix")
        appendLine("无障碍连接: ${if (serviceState.connected) "已连接" else "未连接"}")
        appendLine("运行模式: ${serviceState.mode.name}")
        appendLine("待机事件计数: ${serviceState.idleEventCount}")
        appendLine("最近事件包名: ${serviceState.lastEventPackage ?: "(无)"}")
        appendLine("Shizuku 增强: ${yesNo(settings.shizukuEnhanced)}")
    }

    private fun buildSettingsText(settings: AppSettings): String = buildString {
        appendLine("Base URL: ${settings.baseUrl}")
        appendLine("API Key: ${if (settings.apiKey.isBlank()) "(未设置)" else AppLog.redactSecret(settings.apiKey)}")
        appendLine("Model: ${settings.model}")
        appendLine("默认关闭思考模式: ${yesNo(settings.thinkingDisabledByDefault)}")
        appendLine("卡死自动开启思考破局: ${yesNo(settings.autoThinkingOnStuck)}")
        appendLine("视觉截图兜底: ${yesNo(settings.visionFallback)}")
        appendLine("Bixby 语音抢词: ${yesNo(settings.bixbyCaptureEnabled)}")
        appendLine("Shizuku 增强（按需截屏）: ${yesNo(settings.shizukuEnhanced)}")
        appendLine("悬浮球: ${yesNo(settings.overlayEnabled)}")
        appendLine("上次手动测试指令: ${settings.lastManualPrompt.take(500)}")
    }

    private fun captureLogcat(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-t", "3000")
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) { output.append(line).append('\n') }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()

        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
        reader.join(500)

        synchronized(output) { output.toString() }.ifBlank { "(logcat 无输出)" }
    }.getOrElse { error ->
        "(logcat 不可用: ${error.message ?: error.javaClass.simpleName})"
    }

    private fun writeText(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { input -> input.copyTo(zip) }
        zip.closeEntry()
    }

    private fun pruneOldZips(directory: File, keep: Int, current: File) {
        directory.listFiles { file -> file.isFile && file.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(keep)
            ?.forEach { file -> if (file != current) file.delete() }
    }

    private fun yesNo(value: Boolean): String = if (value) "开" else "关"
}
