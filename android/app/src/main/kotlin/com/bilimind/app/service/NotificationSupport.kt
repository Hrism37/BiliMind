package com.bilimind.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.bilimind.app.MainActivity

internal const val CHANNEL_TASKS_ID = "bilimind_background_tasks"
internal const val CHANNEL_RESULTS_ID = "bilimind_task_results"

/** 创建前台任务进度（低优先、静音）与完成提醒两个通知频道。重复调用幂等。 */
internal fun ensureTaskChannels(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val tasks = NotificationChannel(
        CHANNEL_TASKS_ID,
        "后台任务进度",
        NotificationManager.IMPORTANCE_LOW,
    ).apply {
        description = "转写与总结任务的后台进度"
        setShowBadge(false)
        enableVibration(false)
        setSound(null, null)
    }
    val results = NotificationChannel(
        CHANNEL_RESULTS_ID,
        "任务完成提醒",
        NotificationManager.IMPORTANCE_DEFAULT,
    ).apply {
        description = "转写与总结完成提醒"
    }
    manager.createNotificationChannel(tasks)
    manager.createNotificationChannel(results)
}

/** 点按通知回到应用主界面。 */
internal fun openAppPendingIntent(context: Context): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
    }
    return PendingIntent.getActivity(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
