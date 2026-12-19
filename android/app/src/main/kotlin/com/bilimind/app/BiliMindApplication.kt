package com.bilimind.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.bilimind.app.di.AppGraph
import com.bilimind.app.pipeline.TranscribeTaskHooks
import com.bilimind.app.service.AppForegroundTracker
import com.bilimind.app.service.BiliMindForegroundService
import com.bilimind.app.service.CompletionExitController
import com.bilimind.app.service.CompletionNotifier
import com.bilimind.core.common.log.AppLogger
import com.bilimind.feature.summary.SummaryTaskHooks
import com.bilimind.feature.summary.UnfinishedSummaryResumer
import com.bilimind.feature.parse.ParseTaskHooks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 应用入口。
 *
 * 这里**只**做四件事：建立依赖图、安装全局异常兜底、安装后台任务通知钩子、
 * 以及「完成通知后 1 分钟未回前台自动结束进程」的生命周期跟踪。
 * 业务逻辑不放在 Application 里——它没有生命周期感知，放进去就是进程级泄漏。
 */
class BiliMindApplication : Application() {

    /** 组合根。之所以用 lateinit 单例而不是 Hilt：模块数量可控，手写 DI 让依赖图显式可读。 */
    lateinit var graph: AppGraph
        private set

    /** 完成通知发出后的自动退出控制器（时钟/调度器可注入，便于单测）。 */
    lateinit var completionExitController: CompletionExitController
        private set

    private val taskTitles = ConcurrentHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        completionExitController = CompletionExitController(
            clock = System::currentTimeMillis,
            scheduler = mainHandlerScheduler(),
            killApp = { Process.killProcess(Process.myPid()) },
        )
        AppForegroundTracker(completionExitController).install(this)
        installBackgroundTaskHooks()
        // 打开 App 自动续接未完成总结（有转写稿但还没有已保存总结时）。
        UnfinishedSummaryResumer(
            videoRepository = graph.videoRepository,
            transcriptRepository = graph.transcriptRepository,
            summaryRepository = graph.summaryRepository,
            summaryProvider = { graph.summaryProviderConfig() },
            summarizer = graph.videoSummarizer,
        ).resumeInBackground(backgroundScope)
        // 冷启动恢复：把上次进程残留的「下载中/合并中」任务重置为「已暂停」，再让 UI 展示。
        // 只做数据库重置，不自动续传：用户可能正在用流量，也可能只是打开应用看一眼；
        // 恢复后由用户点「继续」，引擎会从库里读回入队时持久化的任务描述接着下载
        // （见 DownloadEngine 的 KDoc）。
        graph.restorePendingDownloadsOnStartup()
        installCrashLogger()
    }

    private fun mainHandlerScheduler(): CompletionExitController.Scheduler =
        object : CompletionExitController.Scheduler {
            override fun schedule(
                delayMs: Long,
                action: () -> Unit,
            ): CompletionExitController.CancelHandle {
                val runnable = Runnable { action() }
                mainHandler.postDelayed(runnable, delayMs)
                return CompletionExitController.CancelHandle { mainHandler.removeCallbacks(runnable) }
            }
        }

    /** 把转写准备流程与总结流程的进度/结束事件桥接到前台服务通知与完成通知。 */
    private fun installBackgroundTaskHooks() {
        val app = this
        TranscribeTaskHooks.listener = object : TranscribeTaskHooks.Listener {
            override fun onProgress(bvid: String, partId: Long, label: String, fraction: Float) {
                val key = transcribeKey(bvid, partId)
                val existing = taskTitles[key]
                val title = if (existing != null) {
                    existing
                } else {
                    val fallback = "转写 $bvid"
                    taskTitles[key] = fallback
                    // onProgress 是普通同步回调，不能直接调用 suspend 的 getVideo；
                    // 先占位，标题查到后写回缓存，下一次进度更新就会显示真实标题。
                    backgroundScope.launch {
                        val resolved = runCatching { graph.videoRepository.getVideo(bvid)?.title }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                        if (resolved != null && taskTitles[key] != null) {
                            taskTitles[key] = "转写 $resolved"
                        }
                    }
                    fallback
                }
                BiliMindForegroundService.startOrUpdate(app, key, title, label, fraction)
            }

            override fun onFinished(bvid: String, partId: Long, success: Boolean) {
                val key = transcribeKey(bvid, partId)
                val title = taskTitles.remove(key) ?: ("转写 " + bvid)
                BiliMindForegroundService.finish(app, key)
                val posted = CompletionNotifier.notifyCompleted(
                    app,
                    key,
                    if (success) "转写完成" else "转写未完成",
                    if (success) "$title 已转写完成，点击查看" else "$title 转写失败，点击查看原因",
                )
                if (posted) completionExitController.onCompletionNotificationPosted()
            }

            override fun onCancelled(bvid: String, partId: Long) {
                val key = transcribeKey(bvid, partId)
                taskTitles.remove(key)
                BiliMindForegroundService.finish(app, key)
            }
        }
        SummaryTaskHooks.listener = object : SummaryTaskHooks.Listener {
            override fun onProgress(
                bvid: String,
                title: String,
                label: String,
                fraction: Float?,
            ) {
                val key = summaryKey(bvid)
                val displayTitle = "总结 " + (title.takeIf { it.isNotBlank() } ?: bvid)
                if (title.isNotBlank()) taskTitles[key] = title
                BiliMindForegroundService.startOrUpdate(app, key, displayTitle, label, fraction)
            }

            override fun onFinished(
                bvid: String,
                title: String,
                success: Boolean,
                message: String?,
            ) {
                val key = summaryKey(bvid)
                val displayTitle = "总结 " + (title.takeIf { it.isNotBlank() } ?: bvid)
                taskTitles.remove(key)
                BiliMindForegroundService.finish(app, key)
                val posted = CompletionNotifier.notifyCompleted(
                    app,
                    key,
                    if (success) "总结完成" else "总结未完成",
                    if (success) "$displayTitle 已完成，点击查看"
                    else "$displayTitle 未完成：${summaryFailureText(message)}",
                )
                if (posted) completionExitController.onCompletionNotificationPosted()
            }

            override fun onCancelled(bvid: String, title: String) {
                taskTitles.remove(summaryKey(bvid))
                BiliMindForegroundService.finish(app, summaryKey(bvid))
            }
        }
        ParseTaskHooks.listener = object : ParseTaskHooks.Listener {
            override fun onParseFinished(
                rawInput: String,
                title: String,
                success: Boolean,
                message: String?,
            ) {
                if (!success) return
                val key = "parse_${rawInput.hashCode()}"
                val displayTitle = title.ifBlank { rawInput }
                val posted = CompletionNotifier.notifyCompleted(
                    app,
                    key,
                    "解析完成",
                    "$displayTitle 已解析完成，点击查看",
                )
                if (posted) completionExitController.onCompletionNotificationPosted()
            }
        }
    }

    private fun transcribeKey(bvid: String, partId: Long): String = "transcribe_${bvid}_$partId"

    private fun summaryKey(bvid: String): String = "summary_$bvid"

    /** 把内部错误码翻成用户能看懂的提示，避免通知里出现英文标识。 */
    private fun summaryFailureText(message: String?): String = when (message) {
        "no_provider" -> "还没有可用的 AI 模型"
        "provider_disabled" -> "当前 AI 模型已停用"
        "empty_summary" -> "AI 返回了空总结"
        "summary_exception" -> "AI 总结出错"
        "stream_ended_without_terminal_event" -> "流式输出中断"
        "cancelled" -> "已取消"
        null, "" -> "请重试"
        else -> message
    }

    /**
     * 未捕获异常只记录**脱敏后**的信息。
     *
     * 不接管崩溃（不调用 System.exit、不上报），只写日志：
     * 接管崩溃会掩盖真实堆栈，让问题更难定位。
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            AppLogger.e(
                TAG,
                "未捕获异常 thread=${thread.name} kind=${throwable.javaClass.simpleName}",
                throwable,
            )
            previous?.uncaughtException(thread, throwable)
        }
    }

    private companion object {
        const val TAG = "Application"
    }
}
