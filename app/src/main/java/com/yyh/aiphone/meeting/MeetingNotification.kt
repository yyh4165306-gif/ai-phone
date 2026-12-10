package com.yyh.aiphone.meeting

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yyh.aiphone.MainActivity
import com.yyh.aiphone.R

/**
 * Low-importance, silent notification for the meeting foreground service.
 *
 * The body is deliberately static: it never contains transcript text, speaker names or any other
 * meeting content. Tapping the content opens [MainActivity] with `meetingId`/`openMode=session`
 * extras; the meeting UI can pick those up in a later stage.
 */
object MeetingNotification {

    const val CHANNEL_ID: String = "meeting_recording"
    const val NOTIFICATION_ID: Int = 4101

    const val EXTRA_MEETING_ID: String = "meetingId"
    const val EXTRA_OPEN_MODE: String = "openMode"
    const val OPEN_MODE_SESSION: String = "session"

    private const val CHANNEL_NAME = "会议记录"
    private const val CHANNEL_DESCRIPTION = "会议录音期间的常驻通知，无声音和震动"

    private const val REQUEST_CONTENT = 100
    private const val REQUEST_PAUSE = 101
    private const val REQUEST_RESUME = 102
    private const val REQUEST_STOP = 103

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = CHANNEL_DESCRIPTION
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    fun build(
        context: Context,
        meetingId: String,
        phase: MeetingPhase,
        elapsedMs: Long,
    ): Notification {
        ensureChannel(context)
        val title = when (phase) {
            MeetingPhase.PREPARING -> "正在准备会议"
            MeetingPhase.RECORDING -> "正在记录会议"
            MeetingPhase.PAUSED -> "会议已暂停"
            MeetingPhase.FINALIZING -> "正在整理会议"
            else -> "会议已结束"
        }
        val text = when (phase) {
            MeetingPhase.PREPARING -> "正在检查麦克风与语音模型"
            MeetingPhase.RECORDING -> "正在录音，点击可返回会议"
            MeetingPhase.PAUSED -> "麦克风已释放，可继续或结束会议"
            MeetingPhase.FINALIZING -> "正在转写并生成会议纪要"
            else -> "会议已结束"
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_ai)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent(context, meetingId))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (phase == MeetingPhase.RECORDING) {
            builder.setUsesChronometer(true)
                .setChronometerCountDown(false)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis() - elapsedMs.coerceAtLeast(0L))
            builder.addAction(
                android.R.drawable.ic_media_pause,
                "暂停",
                servicePendingIntent(
                    context,
                    MeetingForegroundService.ACTION_PAUSE,
                    REQUEST_PAUSE,
                ),
            )
        } else if (phase == MeetingPhase.PAUSED) {
            builder.setShowWhen(false)
            builder.addAction(
                android.R.drawable.ic_media_play,
                "继续",
                servicePendingIntent(
                    context,
                    MeetingForegroundService.ACTION_RESUME,
                    REQUEST_RESUME,
                ),
            )
        } else {
            builder.setShowWhen(false)
        }
        if (phase == MeetingPhase.RECORDING || phase == MeetingPhase.PAUSED) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "结束",
                servicePendingIntent(
                    context,
                    MeetingForegroundService.ACTION_STOP,
                    REQUEST_STOP,
                ),
            )
        }
        return builder.build()
    }

    /** Posts a non-foreground update; callers must hold POST_NOTIFICATIONS on API 33+. */
    @SuppressLint("MissingPermission")
    fun update(
        context: Context,
        meetingId: String,
        phase: MeetingPhase,
        elapsedMs: Long,
    ) {
        val notification = build(context, meetingId, phase, elapsedMs)
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    private fun contentIntent(context: Context, meetingId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_MEETING_ID, meetingId)
            putExtra(EXTRA_OPEN_MODE, OPEN_MODE_SESSION)
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun servicePendingIntent(
        context: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, MeetingForegroundService::class.java).setAction(action)
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
