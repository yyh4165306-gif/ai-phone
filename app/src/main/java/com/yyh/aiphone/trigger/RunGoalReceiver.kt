package com.yyh.aiphone.trigger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.yyh.aiphone.data.SettingsRepository
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.TriggerAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stage-four pre-wiring: an exported broadcast that starts a goal without a notification or a
 * resident service. The caller must know the per-install random token persisted in DataStore.
 *
 * `adb shell am broadcast -a com.yyh.aiphone.RUN_GOAL --es goal "..." --es token "..."`
 */
class RunGoalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RUN_GOAL) return
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val goal = intent.getStringExtra(EXTRA_GOAL)?.trim().orEmpty()
                val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                if (goal.isEmpty() || goal.length > MAX_GOAL_LENGTH) {
                    AppLog.w(TAG, "拒绝广播：goal 为空或超过 $MAX_GOAL_LENGTH 字")
                    toast(appContext, "AI Phone：goal 为空或过长")
                    return@launch
                }

                val repository = SettingsRepository(appContext)
                val expected = repository.ensureTriggerToken()
                if (token != expected || expected.isBlank()) {
                    AppLog.w(TAG, "拒绝广播：token 不匹配")
                    toast(appContext, "AI Phone：token 不匹配")
                    return@launch
                }

                val service = TriggerAccessibilityService.current()
                if (service == null || !service.isConnected) {
                    AppLog.w(TAG, "拒绝广播：无障碍服务未连接")
                    toast(appContext, "AI Phone：无障碍服务未连接")
                    return@launch
                }

                val started = withContext(Dispatchers.Main.immediate) {
                    service.startAgent(goal)
                }
                if (started) {
                    AppLog.i(TAG, "广播启动 Agent goal=${goal.take(80)}")
                } else {
                    AppLog.w(TAG, "广播启动被拒绝（已有任务或服务异常）")
                    toast(appContext, "AI Phone：任务已在运行或服务未就绪")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.e(TAG, "处理广播失败: ${error.message}", error)
                toast(appContext, "AI Phone：启动失败")
            } finally {
                pending.finish()
            }
        }
    }

    private fun toast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        }
    }

    companion object {
        const val ACTION_RUN_GOAL = "com.yyh.aiphone.RUN_GOAL"
        const val EXTRA_GOAL = "goal"
        const val EXTRA_TOKEN = "token"
        private const val TAG = "Trigger"
        private const val MAX_GOAL_LENGTH = 1000
    }
}
