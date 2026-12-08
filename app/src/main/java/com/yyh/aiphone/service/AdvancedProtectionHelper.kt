package com.yyh.aiphone.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build

/**
 * Reads the Android 17+ system-wide Advanced Protection state.
 *
 * The project compiles against SDK 35, so `AdvancedProtectionManager` is not on the compile
 * classpath. Reflection keeps the app installable and silent on older releases: below API 36, or
 * whenever the service/method is missing, [isEnabled] returns null instead of throwing.
 */
object AdvancedProtectionHelper {

    private const val MANAGER_CLASS =
        "android.security.advancedprotection.AdvancedProtectionManager"
    private const val IS_ENABLED_METHOD = "isAdvancedProtectionEnabled"
    private const val MIN_SDK_WITH_ADVANCED_PROTECTION = 36

    /** null = below API 36 or unreadable; true/false = system-wide advanced protection. */
    @SuppressLint("PrivateApi")
    fun isEnabled(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < MIN_SDK_WITH_ADVANCED_PROTECTION) return null
        return runCatching {
            val managerClass = Class.forName(MANAGER_CLASS)
            val manager = context.getSystemService(managerClass) ?: return@runCatching null
            managerClass.getMethod(IS_ENABLED_METHOD).invoke(manager) as? Boolean
        }.getOrNull()
    }
}
