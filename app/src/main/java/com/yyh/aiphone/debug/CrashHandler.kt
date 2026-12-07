package com.yyh.aiphone.debug

import android.content.Context
import android.os.Build
import android.os.Process
import com.yyh.aiphone.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Installs a process-wide uncaught exception handler that writes a crash report to
 * filesDir/logs/crash-yyyyMMdd-HHmmss.log (keeping the five most recent files) before delegating
 * to the previous handler.
 */
object CrashHandler {

    private const val MAX_CRASH_FILES = 5
    private const val LOG_DIR_NAME = "logs"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeCrashFile(appContext, thread, throwable) }
            runCatching {
                AppLog.e(
                    tag = "Crash",
                    message = "未捕获异常：${throwable.javaClass.name}: ${throwable.message}",
                    throwable = throwable,
                )
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
        installed = true
    }

    fun listCrashLogs(context: Context): List<File> = crashLogDir(context)
        .listFiles { file -> file.isFile && isCrashFile(file) }
        ?.sortedByDescending { it.name }
        ?: emptyList()

    private fun writeCrashFile(context: Context, thread: Thread, throwable: Throwable): File {
        val logsDir = crashLogDir(context).apply { mkdirs() }
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(logsDir, "crash-$timestamp.log")

        val report = buildString {
            appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
            appendLine("Thread: ${thread.name} (id=${thread.id})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("App: ${context.packageName} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
            appendLine()
            appendLine("Stack trace:")
            append(throwable.stackTraceToString())
        }
        file.writeText(report)
        pruneOldCrashes(logsDir)
        return file
    }

    private fun pruneOldCrashes(logsDir: File) {
        logsDir.listFiles { file -> file.isFile && isCrashFile(file) }
            ?.sortedByDescending { it.name }
            ?.drop(MAX_CRASH_FILES)
            ?.forEach { it.delete() }
    }

    private fun crashLogDir(context: Context): File =
        File(context.applicationContext.filesDir, LOG_DIR_NAME)

    private fun isCrashFile(file: File): Boolean =
        file.name.startsWith("crash-") && file.name.endsWith(".log")
}
