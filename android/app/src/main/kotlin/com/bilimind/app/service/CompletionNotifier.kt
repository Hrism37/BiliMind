package com.bilimind.app.service

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.bilimind.app.R

/**
 * 转写 / 总结完成时的系统通知。
 * POST_NOTIFICATIONS 未授权（Android 13+）或系统关闭通知时静默放弃，不抛异常。
 */
object CompletionNotifier {

    /** @return true 表示通知已提交给系统（用户可见）；无权限或系统拒绝时返回 false。 */
    fun notifyCompleted(context: Context, key: String, title: String, text: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureTaskChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val notification = NotificationCompat.Builder(context, CHANNEL_RESULTS_ID)
            .setSmallIcon(R.drawable.ic_tile_magnet)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openAppPendingIntent(context))
            .build()
        return runCatching { manager.notify(notificationId(key), notification) }.isSuccess
    }

    private fun notificationId(key: String): Int {
        val id = key.hashCode() and 0x7fffffff
        return if (id == 0) 1 else id
    }
}
