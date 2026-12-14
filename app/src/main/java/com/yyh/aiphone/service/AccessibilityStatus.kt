package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.yyh.aiphone.debug.AppLog

/**
 * Reports whether an accessibility service from this app is enabled in system settings.
 * Connection state of [TriggerAccessibilityService] is tracked separately in its state flow.
 *
 * `AccessibilityManager.getEnabledAccessibilityServiceList()` can return an empty list on some
 * Samsung/Android 17 builds even while the service is enabled and bound. The secure setting is
 * therefore checked first; the manager list remains as a fallback for devices where secure
 * settings are not readable.
 */
object AccessibilityStatus {

    fun isEnabled(context: Context): Boolean {
        val enabledServices = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull().orEmpty()
        val globalEnabled = runCatching {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            )
        }.getOrDefault(0) == 1
        if (globalEnabled && containsService(enabledServices, context.packageName)) return true

        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val services = runCatching {
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrDefault(emptyList())
        return services.any { info ->
            info.resolveInfo?.serviceInfo?.packageName == context.packageName
        }
    }

    /** Parses the colon-separated `enabled_accessibility_services` setting. */
    internal fun containsService(raw: String, packageName: String): Boolean =
        raw.split(':').any { entry ->
            val normalized = entry.trim()
            val separator = normalized.indexOf('/')
            separator > 0 && normalized.substring(0, separator).trim() == packageName
        }

    fun openSettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching { context.startActivity(intent) }.onFailure { error ->
            AppLog.w("Accessibility", "打开无障碍设置失败: ${error.message}")
            Toast.makeText(context, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
        }
    }
}
