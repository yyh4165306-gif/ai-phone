package com.yyh.aiphone.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.yyh.aiphone.debug.AppLog
import java.util.Locale

/** How the temporary WeChat compatibility can be used on this device. */
enum class WechatCompatStatus {
    /** SST is installed, currently off, and can be toggled by this app. */
    READY,

    /** SST is installed but neither WRITE_SECURE_SETTINGS nor Shizuku is available. */
    NEED_PERMISSION,

    /** The Google TalkBack package (which ships Select to Speak) is not installed. */
    NOT_INSTALLED,

    /** SST is already enabled, usually by the user in system settings. Leave it untouched. */
    ENABLED,
}

/**
 * Temporarily enables the system Select to Speak accessibility service while reading WeChat's
 * accessibility tree, then restores the previous enabled-service list.
 *
 * WeChat 8.0.55+ hides its window contents from other accessibility services on some Samsung
 * builds until another accessibility client (Select to Speak) is also active. This controller is
 * only called for an empty WeChat tree; SST is never kept on in the background and no listener,
 * notification or resident process is created.
 *
 * Writing secure settings needs [Manifest.permission.WRITE_SECURE_SETTINGS] (granted once through
 * adb or Shizuku). Without it every public method fails closed and the caller keeps its existing
 * uiautomator/vision fallbacks.
 */
object SelectToSpeakController {

    const val component: String =
        "com.google.android.marvin.talkback/" +
            "com.google.android.accessibility.selecttospeak.SelectToSpeakService"

    private const val TAG = "SelectToSpeak"
    private const val TALKBACK_PACKAGE = "com.google.android.marvin.talkback"
    private const val SETTING_ENABLED_SERVICES = "enabled_accessibility_services"
    private const val SETTING_ACCESSIBILITY_ENABLED = "accessibility_enabled"

    fun isInstalled(context: Context): Boolean = runCatching {
        val packageManager = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                TALKBACK_PACKAGE,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(TALKBACK_PACKAGE, 0)
        }
        true
    }.getOrElse { error ->
        AppLog.d(TAG, "未检测到系统随选朗读: ${error.message}")
        false
    }

    fun isEnabled(context: Context): Boolean = runCatching {
        isComponentEnabled(readEnabledServices(context), component)
    }.getOrElse { error ->
        AppLog.w(TAG, "读取随选朗读状态失败: ${error.message}")
        false
    }

    fun canControl(context: Context): Boolean = runCatching {
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Computed only for UI status; never enables SST as a side effect. */
    fun status(context: Context): WechatCompatStatus = when {
        !isInstalled(context) -> WechatCompatStatus.NOT_INSTALLED
        isEnabled(context) -> WechatCompatStatus.ENABLED
        canControl(context) || ShizukuHelper.isReady() -> WechatCompatStatus.READY
        else -> WechatCompatStatus.NEED_PERMISSION
    }

    /**
     * Appends SST to the current enabled-service list.
     *
     * @return the list before the change, to be passed to [restore], or null when SST was already
     * enabled, the current list could not be read, or the write failed.
     */
    suspend fun enable(context: Context): String? {
        val appContext = context.applicationContext
        val current = readEnabledServices(appContext) ?: run {
            AppLog.w(TAG, "无法读取无障碍服务列表，跳过自动启用 SST")
            return null
        }
        if (isComponentEnabled(current, component)) {
            AppLog.i(TAG, "SST 已处于开启状态，无需自动切换")
            return null
        }
        // An empty list cannot happen while our accessibility service is connected. Refuse the
        // write anyway so a restore can never accidentally disable every accessibility service.
        if (current.isBlank()) {
            AppLog.w(TAG, "无障碍服务列表为空，跳过自动启用 SST（无法安全恢复）")
            return null
        }

        val updated = appendComponent(current, component)
        if (!writeEnabledServices(appContext, updated)) {
            AppLog.w(TAG, "自动启用 SST 失败，尝试恢复原列表")
            restore(appContext, current)
            return null
        }
        if (!isComponentEnabled(readEnabledServices(appContext), component)) {
            AppLog.w(TAG, "SST 写入后校验失败，尝试恢复原列表")
            restore(appContext, current)
            return null
        }
        AppLog.i(
            TAG,
            "SST 已临时启用：保留 ${splitEnabledServices(current).size} 个原服务并追加",
        )
        return current
    }

    /**
     * Writes [previousList] back (only when it differs) and keeps accessibility enabled. Never
     * throws; failures are logged and reported through the return value.
     */
    suspend fun restore(context: Context, previousList: String?): Boolean {
        if (previousList == null) return true
        val appContext = context.applicationContext
        val current = readEnabledServices(appContext)
        if (current == previousList) {
            ensureAccessibilityEnabled(appContext)
            return true
        }
        if (!writeEnabledServices(appContext, previousList)) {
            AppLog.w(TAG, "恢复无障碍服务列表失败")
            return false
        }
        val verified = readEnabledServices(appContext)
        if (verified != previousList) {
            AppLog.w(TAG, "SST 恢复后校验不一致")
            return false
        }
        AppLog.i(TAG, "SST 已恢复原无障碍服务列表")
        return true
    }

    /**
     * One-shot Shizuku helper for the settings action: grants WRITE_SECURE_SETTINGS to this app.
     * Requires Shizuku to be running and authorized; returns false otherwise.
     */
    suspend fun grantControlViaShizuku(context: Context): Boolean {
        if (!ShizukuHelper.isReady()) return false
        val output = ShizukuHelper.exec(
            "pm grant ${shellQuote(context.packageName)} " +
                Manifest.permission.WRITE_SECURE_SETTINGS,
        ) ?: return false
        if (isCommandError(output)) {
            AppLog.w(TAG, "通过 Shizuku 授权失败: ${output.take(200)}")
            return false
        }
        val granted = canControl(context)
        AppLog.i(
            TAG,
            if (granted) "已通过 Shizuku 授予 WRITE_SECURE_SETTINGS" else "授权命令已执行但权限未生效",
        )
        return granted
    }

    private fun readEnabledServices(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, SETTING_ENABLED_SERVICES)
    }.getOrElse { error ->
        AppLog.w(TAG, "读取 enabled_accessibility_services 失败: ${error.message}")
        null
    }

    private suspend fun writeEnabledServices(context: Context, value: String): Boolean {
        val direct = runCatching {
            Settings.Secure.putString(
                context.contentResolver,
                SETTING_ENABLED_SERVICES,
                value,
            ) && Settings.Secure.putInt(
                context.contentResolver,
                SETTING_ACCESSIBILITY_ENABLED,
                1,
            )
        }.getOrElse { error ->
            AppLog.w(TAG, "直接写入无障碍设置失败: ${error.message}")
            false
        }
        if (direct) return true
        return writeViaShizuku(value)
    }

    private suspend fun writeViaShizuku(value: String): Boolean {
        if (!ShizukuHelper.isReady()) {
            AppLog.w(TAG, "缺少 WRITE_SECURE_SETTINGS 且 Shizuku 未就绪，无法修改无障碍设置")
            return false
        }
        AppLog.i(TAG, "通过 Shizuku 写入无障碍服务列表")
        val listOutput = ShizukuHelper.exec(
            "settings put secure $SETTING_ENABLED_SERVICES ${shellQuote(value)}",
        ) ?: return false
        if (isCommandError(listOutput)) {
            AppLog.w(TAG, "Shizuku 写入服务列表失败: ${listOutput.take(200)}")
            return false
        }
        val enabledOutput = ShizukuHelper.exec(
            "settings put secure $SETTING_ACCESSIBILITY_ENABLED 1",
        ) ?: return false
        if (isCommandError(enabledOutput)) {
            AppLog.w(TAG, "Shizuku 启用无障碍失败: ${enabledOutput.take(200)}")
            return false
        }
        return true
    }

    private suspend fun ensureAccessibilityEnabled(context: Context) {
        val direct = runCatching {
            Settings.Secure.putInt(context.contentResolver, SETTING_ACCESSIBILITY_ENABLED, 1)
        }.getOrDefault(false)
        if (direct || !ShizukuHelper.isReady()) return
        val output = ShizukuHelper.exec(
            "settings put secure $SETTING_ACCESSIBILITY_ENABLED 1",
        ).orEmpty()
        if (isCommandError(output)) {
            AppLog.w(TAG, "Shizuku 保持无障碍开启失败: ${output.take(200)}")
        }
    }

    private fun isCommandError(output: String): Boolean {
        if (output.isBlank()) return false
        val normalized = output.lowercase(Locale.ROOT)
        return normalized.startsWith("执行失败：") ||
            normalized.contains("命令超时") ||
            normalized.contains("exception") ||
            normalized.contains("permission denial")
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    // ---------------------------------------------------------------------------------------------
    // Pure helpers (unit tested without an Android runtime)

    internal fun splitEnabledServices(raw: String?): List<String> =
        raw.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** Expands `pkg/.Class` and normalizes case so component matching is case-insensitive. */
    internal fun canonicalComponent(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) return null
        val packageName = trimmed.substring(0, slash)
        val rawClass = trimmed.substring(slash + 1)
        val className = if (rawClass.startsWith(".")) packageName + rawClass else rawClass
        return "$packageName/$className".lowercase(Locale.ROOT)
    }

    internal fun isComponentEnabled(raw: String?, expected: String): Boolean {
        val target = canonicalComponent(expected) ?: return false
        return splitEnabledServices(raw).any { canonicalComponent(it) == target }
    }

    /** Appends [addition] without reordering or duplicating existing entries. */
    internal fun appendComponent(raw: String?, addition: String): String {
        val target = canonicalComponent(addition)
        val parts = splitEnabledServices(raw)
        if (target != null && parts.any { canonicalComponent(it) == target }) {
            return parts.joinToString(":")
        }
        return (parts + addition).joinToString(":")
    }
}
