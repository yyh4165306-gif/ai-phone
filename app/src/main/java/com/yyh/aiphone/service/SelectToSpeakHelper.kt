package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.yyh.aiphone.debug.AppLog
import java.util.Locale

data class SelectToSpeakStatus(
    val enabled: Boolean,
    val services: List<String>, // "package/class" 全部已启用无障碍服务
)

/**
 * Detects whether a system "Select to Speak" / screen-reader accessibility service is enabled.
 *
 * WeChat 8.0.55+ on some Samsung builds hides or scrambles its accessibility tree. Enabling the
 * system Select to Speak service can make WeChat expose nodes again on those devices, without Root
 * or Shizuku. This helper only detects and guides; it never changes system accessibility settings.
 */
object SelectToSpeakHelper {

    fun detect(context: Context): SelectToSpeakStatus {
        val services = runCatching {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? AccessibilityManager
                ?: return@runCatching emptyList()
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { info ->
                    val serviceInfo = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
                    val packageName = serviceInfo.packageName ?: return@mapNotNull null
                    val className = serviceInfo.name ?: return@mapNotNull null
                    "$packageName/$className"
                }
                .distinct()
        }.getOrElse { error ->
            AppLog.w(TAG, "枚举已启用无障碍服务失败: ${error.message}")
            emptyList()
        }

        return SelectToSpeakStatus(
            enabled = services.any { serviceId -> isSelectToSpeak(serviceId) },
            services = services,
        )
    }

    /**
     * Case-insensitive match against the known system Select to Speak / TalkBack service IDs.
     * Visible for unit tests; no Android APIs are touched here.
     */
    internal fun isSelectToSpeak(serviceId: String): Boolean {
        val normalized = serviceId.lowercase(Locale.ROOT)
        if (SELECT_TO_SPEAK_MARKERS.any { marker -> normalized.contains(marker) }) return true

        val packageName = normalized.substringBefore('/')
        val className = normalized.substringAfter('/', missingDelimiterValue = "")

        if (packageName == GOOGLE_TALKBACK_PACKAGE) return true
        if (packageName == SAMSUNG_ACCESSIBILITY_PACKAGE &&
            SAMSUNG_SELECT_TO_SPEAK_MARKERS.any { marker -> className.contains(marker) }
        ) {
            return true
        }
        return className.contains("talkbackservice")
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure { error ->
            AppLog.w(TAG, "打开无障碍设置失败: ${error.message}")
            Toast.makeText(
                context,
                "无法打开无障碍设置，请手动进入系统设置 → 无障碍",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private const val TAG = "SelectToSpeak"
    private const val GOOGLE_TALKBACK_PACKAGE = "com.google.android.marvin.talkback"
    private const val SAMSUNG_ACCESSIBILITY_PACKAGE = "com.samsung.accessibility"

    private val SELECT_TO_SPEAK_MARKERS = listOf(
        "selecttospeak",
        "select_to_speak",
        "select-to-speak",
        "select to speak",
    )

    private val SAMSUNG_SELECT_TO_SPEAK_MARKERS = listOf("select", "speak", "talkback")
}
