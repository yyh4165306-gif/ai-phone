package com.yyh.aiphone.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.widget.Toast
import com.yyh.aiphone.debug.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

enum class ShizukuStatus(val label: String) {
    NOT_INSTALLED("未安装"),
    NOT_RUNNING("未运行"),
    NOT_AUTHORIZED("未授权"),
    READY("已就绪"),
}

/**
 * Thin wrapper around the Shizuku API. All Shizuku calls are guarded with runCatching so a missing
 * or stopped Shizuku installation can never crash the settings screen.
 *
 * Note: Android 11+ package visibility may hide the Shizuku package when it has never run. While
 * the binder is alive the status is always accurate; package probing is only used as a best effort
 * to distinguish "not running" from "not installed".
 */
object ShizukuManager {

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val PERMISSION_REQUEST_CODE = 4201

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    private var listenersRegistered = false

    fun init(context: Context) {
        val application = context.applicationContext
        appContext = application

        if (!listenersRegistered) {
            val result = runCatching {
                Shizuku.addBinderReceivedListener { refresh() }
                Shizuku.addBinderDeadListener { refresh() }
                Shizuku.addRequestPermissionResultListener { _, grantResult ->
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    AppLog.i("Shizuku", "授权结果: ${if (granted) "已授权" else "被拒绝（$grantResult）"}")
                    refresh()
                }
            }
            result.onFailure { error ->
                AppLog.w("Shizuku", "注册 Shizuku 监听失败: ${error.message}")
            }
            listenersRegistered = result.isSuccess
        }

        refresh(application)
    }

    fun refresh(context: Context? = appContext) {
        val target = context ?: appContext ?: return
        val newStatus = runCatching { detectStatus(target) }
            .getOrElse { error ->
                AppLog.w("Shizuku", "检测状态失败: ${error.message}")
                ShizukuStatus.NOT_RUNNING
            }
        if (_status.value != newStatus) {
            AppLog.i("Shizuku", "状态: ${_status.value.label} -> ${newStatus.label}")
            _status.value = newStatus
        }
    }

    /**
     * Requests Shizuku permission. Must be called from the main thread; returns whether the
     * request was actually dispatched (false when Shizuku is not running or the call failed).
     */
    fun requestPermission(context: Context): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            AppLog.w("Shizuku", "requestPermission 必须在主线程调用")
            return false
        }
        refresh(context)
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            AppLog.w("Shizuku", "Shizuku 未运行，无法请求授权")
            return false
        }
        return runCatching {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            AppLog.i("Shizuku", "已发起授权请求")
            true
        }.onFailure { error ->
            AppLog.w("Shizuku", "发起授权请求失败: ${error.message}")
        }.getOrDefault(false)
    }

    /** Opens the Shizuku app. Shows a toast and returns false when it cannot be launched. */
    fun openShizuku(context: Context): Boolean {
        val launchIntent = runCatching {
            context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        }.getOrNull()
        val intent = launchIntent ?: Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(SHIZUKU_PACKAGE)
        }
        return runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrElse {
            Toast.makeText(context, "未找到 Shizuku，请先安装", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** Opens a store / download page for Shizuku. */
    fun openInstallPage(context: Context) {
        val marketIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=$SHIZUKU_PACKAGE"),
        )
        val webIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://shizuku.rikka.app/"),
        )
        val intent = if (runCatching { marketIntent.resolveActivity(context.packageManager) }.getOrNull() != null) {
            marketIntent
        } else {
            webIntent
        }
        runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            Toast.makeText(context, "请手动安装 Shizuku", Toast.LENGTH_SHORT).show()
        }
    }

    private fun detectStatus(context: Context): ShizukuStatus {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (binderAlive) {
            val granted = runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            return if (granted) ShizukuStatus.READY else ShizukuStatus.NOT_AUTHORIZED
        }
        return if (isPackageInstalled(context)) {
            ShizukuStatus.NOT_RUNNING
        } else {
            ShizukuStatus.NOT_INSTALLED
        }
    }

    private fun isPackageInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)
}
