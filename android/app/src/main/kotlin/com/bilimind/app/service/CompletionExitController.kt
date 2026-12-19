package com.bilimind.app.service

/**
 * 「完成通知发出后 1 分钟内没回到前台就结束进程」的纯状态机。
 *
 * - 通知在后台发出：安排一个定时退出；若期间应用回到前台（含画中画/小窗）则取消计时，不杀；
 * - 通知发出时应用就在前台：不安排退出（在前台时不杀）；
 * - 后台连续发出多条通知：以最后一条的发出时间重新计时，避免一直有任务完成就把退出无限推后；
 * - 时钟与调度器均可注入，便于纯 JVM 单测。
 */
class CompletionExitController(
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    private val killApp: () -> Unit,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    fun interface CancelHandle {
        fun cancel()
    }

    interface Scheduler {
        fun schedule(delayMs: Long, action: () -> Unit): CancelHandle
    }

    private val lock = Any()
    private var foreground = false
    private var pendingHandle: CancelHandle? = null
    private var pendingToken: Any? = null
    private var lastNotificationPostedAtMs: Long? = null

    /** 最近一次完成通知发出的时间（毫秒，来源为注入时钟）。 */
    val lastCompletionNotificationPostedAt: Long?
        get() = synchronized(lock) { lastNotificationPostedAtMs }

    /** 当前是否有待执行的自动退出计时。 */
    val hasPendingExit: Boolean
        get() = synchronized(lock) { pendingToken != null }

    val isForeground: Boolean
        get() = synchronized(lock) { foreground }

    fun onAppForegrounded() {
        synchronized(lock) {
            foreground = true
            cancelPendingLocked()
        }
    }

    fun onAppBackgrounded() {
        synchronized(lock) {
            foreground = false
        }
    }

    /** 标记一次「转写/总结完成通知已发出」。 */
    fun onCompletionNotificationPosted() {
        val now = clock()
        val token = Any()
        val handle: CancelHandle
        synchronized(lock) {
            lastNotificationPostedAtMs = now
            if (foreground) {
                // 在前台时通知不触发自动退出；也不留残余计时。
                cancelPendingLocked()
                return
            }
            cancelPendingLocked()
            pendingToken = token
            handle = scheduler.schedule(timeoutMs) {
                val shouldKill = synchronized(lock) {
                    if (pendingToken === token) {
                        pendingToken = null
                        pendingHandle = null
                        !foreground
                    } else {
                        false
                    }
                }
                if (shouldKill) killApp()
            }
            pendingHandle = handle
        }
    }

    private fun cancelPendingLocked() {
        pendingHandle?.cancel()
        pendingHandle = null
        pendingToken = null
    }

    companion object {
        /** 默认 1 分钟。 */
        const val DEFAULT_TIMEOUT_MS: Long = 60_000L
    }
}
