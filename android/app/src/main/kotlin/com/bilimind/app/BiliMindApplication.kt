package com.bilimind.app

import android.app.Application
import com.bilimind.app.di.AppGraph
import com.bilimind.core.common.log.AppLogger

/**
 * 应用入口。
 *
 * 这里**只**做两件事：建立依赖图、安装全局异常兜底。
 * 任何业务逻辑都不该出现在 Application 里——它没有生命周期感知，
 * 放进去的东西一旦泄漏就是进程级泄漏。
 */
class BiliMindApplication : Application() {

    /** 组合根。之所以用 lateinit 单例而不是 Hilt：模块数量可控，手写 DI 让依赖图显式可读。 */
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        // 冷启动恢复：把上次进程残留的「下载中/合并中」任务重置为「已暂停」，再让 UI 展示。
        // 只做数据库重置，不自动续传：用户可能正在用流量，也可能只是打开应用看一眼；
        // 恢复后由用户点「继续」，引擎会从库里读回入队时持久化的任务描述接着下载
        // （见 DownloadEngine 的 KDoc）。
        graph.restorePendingDownloadsOnStartup()
        installCrashLogger()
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
