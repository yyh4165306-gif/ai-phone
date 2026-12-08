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
 */
object AccessibilityStatus {

    fun isEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val services = runCatching {
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrDefault(emptyList())
        return services.any { info ->
            info.resolveInfo?.serviceInfo?.packageName == context.packageName
        }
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
