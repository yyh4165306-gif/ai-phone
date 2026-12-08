package com.yyh.aiphone.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.shizuku.IShizukuUserService
import com.yyh.aiphone.shizuku.ShizukuUserService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/**
 * On-demand Shizuku bridge. Every public operation binds a short-lived UserService, performs the
 * work on an IO thread, then calls destroy() and unbinds immediately. No resident service, no
 * notification, no background connection.
 */
object ShizukuHelper {

    private const val TAG = "ShizukuHelper"
    private const val SERVICE_VERSION = 1
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val UI_DUMP_PATH = "/data/local/tmp/aiphone_ui.xml"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Runs a shell command as the Shizuku user. Returns null when Shizuku is unavailable. */
    suspend fun exec(command: String): String? = try {
        withUserService { service -> service.exec(command) }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLog.w(TAG, "执行命令失败: ${error.message}")
        null
    }

    /** `screencap -p` as the Shizuku user, scaled to [maxWidth] and JPEG encoded. */
    suspend fun screenshotJpeg(maxWidth: Int = 720, quality: Int = 70): ByteArray? = try {
        withUserService { service -> service.screenshotJpeg(maxWidth, quality) }
            ?.takeIf { it.isNotEmpty() }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLog.w(TAG, "Shizuku 截屏失败: ${error.message}")
        null
    }

    /**
     * Dumps the current UI hierarchy through `uiautomator dump`, then reads and removes the
     * temporary file. Used only as a fallback when accessibility returns an empty tree.
     *
     * It runs in the same short-lived UserService as the other Shizuku helpers: no resident
     * service, no notification, and the service is destroyed/unbound as soon as this returns.
     */
    suspend fun dumpUiHierarchy(): String? = try {
        withUserService { service ->
            val dumpOutput = runCatching {
                service.exec("uiautomator dump $UI_DUMP_PATH 2>&1")
            }.getOrNull().orEmpty()
            if (!dumpOutput.contains("dumped", ignoreCase = true)) {
                AppLog.w(TAG, "uiautomator dump 未成功: ${dumpOutput.take(300)}")
                runCatching { service.exec("rm -f $UI_DUMP_PATH") }
                return@withUserService null
            }

            try {
                val xml = runCatching {
                    service.exec("cat $UI_DUMP_PATH")
                }.getOrNull()
                if (xml == null || !xml.contains("<hierarchy")) {
                    AppLog.w(TAG, "uiautomator dump 文件读取失败")
                    null
                } else {
                    AppLog.i(TAG, "uiautomator dump 成功: ${xml.length} chars")
                    xml
                }
            } finally {
                runCatching { service.exec("rm -f $UI_DUMP_PATH") }
                    .onFailure { AppLog.w(TAG, "清理 uiautomator dump 失败: ${it.message}") }
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLog.w(TAG, "uiautomator 兜底失败: ${error.message}")
        null
    }

    /**
     * Appends this app's accessibility service to enabled_accessibility_services without clearing
     * other services, then turns accessibility on. Used by the "修复无障碍" debug button.
     */
    suspend fun enableAccessibilityService(context: Context): Boolean {
        val targetContext = context.applicationContext
        val componentName = ComponentName(targetContext, TriggerAccessibilityService::class.java)
        val component = componentName.flattenToString()
        return try {
            withUserService { service ->
                // Never write when the current list cannot be read; writing a partial list would
                // disable other accessibility services.
                val current = readEnabledServices(service) ?: return@withUserService false
                val parts = current.split(':', ',').map { it.trim() }.filter { it.isNotEmpty() }
                val present = parts.any { isSameComponent(it, componentName) }
                if (!present) {
                    val updated = (parts + component).joinToString(":")
                    service.exec(
                        "settings put secure enabled_accessibility_services " +
                            shellQuote(updated),
                    )
                }
                service.exec("settings put secure accessibility_enabled 1")

                val verified = readEnabledServices(service) ?: return@withUserService false
                val ok = verified.split(':', ',')
                    .map { it.trim() }
                    .any { isSameComponent(it, componentName) }
                AppLog.i(
                    TAG,
                    if (ok) "已通过 Shizuku 启用无障碍服务" else "写入后校验未包含无障碍服务",
                )
                ok
            } ?: false
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "修复无障碍失败: ${error.message}")
            false
        }
    }

    private suspend fun <T> withUserService(block: (IShizukuUserService) -> T): T? {
        val context = appContext ?: run {
            AppLog.w(TAG, "ShizukuHelper 尚未初始化")
            return null
        }
        if (!isReady()) {
            AppLog.w(TAG, "Shizuku 未运行或未授权")
            return null
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuUserService::class.java.name),
        )
            .version(SERVICE_VERSION)
            .processNameSuffix("shizuku")
            .tag("aiphone-shizuku")
            .daemon(false)

        val latch = CompletableDeferred<IShizukuUserService?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = runCatching {
                    IShizukuUserService.Stub.asInterface(binder)
                }.getOrNull()
                latch.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                latch.complete(null)
            }
        }

        var service: IShizukuUserService? = null
        try {
            val bound = withContext(Dispatchers.Main.immediate) {
                runCatching { Shizuku.bindUserService(args, connection) }
                    .onFailure { AppLog.w(TAG, "绑定 UserService 失败: ${it.message}") }
                    .isSuccess
            }
            if (!bound) return null

            service = withTimeoutOrNull(BIND_TIMEOUT_MS) { latch.await() }
            if (service == null) {
                AppLog.w(TAG, "等待 UserService 连接超时（${BIND_TIMEOUT_MS}ms）")
                return null
            }
            val connected = service ?: return null
            return withContext(Dispatchers.IO) { block(connected) }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                service?.let { target ->
                    runCatching { target.destroy() }
                        .onFailure { AppLog.w(TAG, "销毁 UserService 失败: ${it.message}") }
                }
                runCatching { Shizuku.unbindUserService(args, connection, true) }
                    .onFailure { AppLog.w(TAG, "解绑 UserService 失败: ${it.message}") }
            }
        }
    }

    private fun readEnabledServices(service: IShizukuUserService): String? {
        val raw = runCatching {
            service.exec("settings get secure enabled_accessibility_services")
        }.getOrNull()?.trim() ?: return null
        if (raw.startsWith("执行失败：") || raw.contains("命令超时（")) {
            AppLog.w(TAG, "读取无障碍服务列表失败: ${raw.take(200)}")
            return null
        }
        return if (raw.equals("null", ignoreCase = true)) "" else raw
    }

    private fun isSameComponent(value: String, expected: ComponentName): Boolean {
        if (value.isBlank()) return false
        val parsed = ComponentName.unflattenFromString(value) ?: return false
        return parsed == expected
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
