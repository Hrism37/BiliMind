package com.bilimind.app.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.bilimind.app.R
import com.bilimind.core.common.log.AppLogger
import java.util.concurrent.ConcurrentHashMap

/**
 * 转写 / 总结运行期间的真正前台服务。
 *
 * - 任务状态由调用方通过 [startOrUpdate] 推入（任务键、标题、阶段、0..1 进度或 null 表示不确定）；
 * - 进程在后台时由前台服务保活，通知栏显示阶段与百分比（低优先级频道、不响铃）；
 * - 所有任务通过 [finish] 移除后自动退出前台并停止服务。
 *
 * 不是绑定服务：Activity 不需要 bind，进度靠应用级任务管线推送，进程内单例路由。
 */
class BiliMindForegroundService : Service() {

    private data class ActiveTask(
        val key: String,
        val title: String,
        val label: String,
        val fraction: Float?,
    )

    private val tasks = ConcurrentHashMap<String, ActiveTask>()

    override fun onCreate() {
        super.onCreate()
        running = true
        ensureTaskChannels(this)
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TASK -> {
                val key = intent.getStringExtra(EXTRA_KEY)
                if (!key.isNullOrEmpty()) {
                    if (intent.getBooleanExtra(EXTRA_REMOVE, false)) {
                        tasks.remove(key)
                    } else {
                        val fraction = if (intent.hasExtra(EXTRA_FRACTION)) {
                            intent.getFloatExtra(EXTRA_FRACTION, 0f).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        tasks[key] = ActiveTask(
                            key = key,
                            title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "后台任务",
                            label = intent.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() } ?: "处理中",
                            fraction = fraction,
                        )
                    }
                }
            }
            ACTION_STOP -> tasks.clear()
        }

        if (tasks.isEmpty()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_NOT_STICKY
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildNotification(): Notification {
        val all = tasks.values.toList()
        val primary = all.firstOrNull()
        val multiple = all.size > 1
        val title = when {
            primary == null -> "BiliMind 后台任务"
            multiple -> "BiliMind 后台任务（${all.size}）"
            else -> primary.title
        }
        val text = buildString {
            if (primary != null) {
                append(primary.label)
                primary.fraction?.let { append(" · ").append((it * 100).toInt()).append('%') }
                if (multiple) append(" · 等 ").append(all.size).append(" 项")
            } else {
                append("处理中")
            }
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_TASKS_ID)
            .setSmallIcon(R.drawable.ic_tile_magnet)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppPendingIntent(this))
        val fraction = primary?.fraction
        if (fraction != null) {
            builder.setProgress(100, (fraction * 100).toInt(), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "BiliMindForegroundService"
        private const val NOTIFICATION_ID = 0x0B11
        private const val ACTION_TASK = "com.bilimind.app.action.TASK"
        private const val ACTION_STOP = "com.bilimind.app.action.STOP_TASK"
        private const val EXTRA_KEY = "task_key"
        private const val EXTRA_TITLE = "task_title"
        private const val EXTRA_LABEL = "task_label"
        private const val EXTRA_FRACTION = "task_fraction"
        private const val EXTRA_REMOVE = "task_remove"

        @Volatile
        private var running = false

        /**
         * 新增或更新一个后台任务；首次调用会启动前台服务。
         * 失败（例如后台启动前台服务被系统限制）只记日志，不影响任务本身继续执行。
         */
        fun startOrUpdate(
            context: Context,
            key: String,
            title: String,
            label: String,
            fraction: Float?,
        ) {
            ensureTaskChannels(context)
            val intent = Intent(context.applicationContext, BiliMindForegroundService::class.java).apply {
                action = ACTION_TASK
                putExtra(EXTRA_KEY, key)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_LABEL, label)
                if (fraction == null) {
                    removeExtra(EXTRA_FRACTION)
                } else {
                    putExtra(EXTRA_FRACTION, fraction.coerceIn(0f, 1f))
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "启动/更新前台服务失败：" + e::class.java.simpleName)
            }
        }

        /** 任务结束：只移除任务；所有任务都结束后服务自行退出。 */
        fun finish(context: Context, key: String) {
            if (!running) return
            val intent = Intent(context.applicationContext, BiliMindForegroundService::class.java).apply {
                action = ACTION_TASK
                putExtra(EXTRA_KEY, key)
                putExtra(EXTRA_REMOVE, true)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                AppLogger.w(TAG, "移除后台任务失败：" + e::class.java.simpleName)
            }
        }

        fun stopAll(context: Context) {
            if (!running) return
            val intent = Intent(context.applicationContext, BiliMindForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
