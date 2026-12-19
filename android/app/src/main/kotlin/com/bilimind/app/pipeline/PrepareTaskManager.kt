package com.bilimind.app.pipeline

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.Transcript
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 一次「准备（字幕检查 → 音频下载 → 转写）」任务的可观察状态。
 *
 * 为什么独立于 [PrepareEvent]：事件流是单次消费的冷流，页面重建/退到后台再回来会丢事件；
 * 任务状态是热状态，任何页面在任何时候订阅都能拿到当前进度和终态。
 */
sealed interface PrepareStatus {
    /** 还没启动。 */
    data object Idle : PrepareStatus

    /** 进行中；[fraction] 是整条流程的 0..1，[label] 直接展示给用户。 */
    data class Running(
        val stage: PrepareStage,
        val fraction: Float,
        val label: String,
    ) : PrepareStatus

    /** 转写稿已落库。 */
    data class Done(val transcript: Transcript, val viaSubtitle: Boolean) : PrepareStatus

    data class Failed(val error: AppError) : PrepareStatus

    /** 用户显式取消（离开页面不算取消）。 */
    data object Cancelled : PrepareStatus
}

/**
 * 应用级「准备任务」管理器。
 *
 * 关键设计：准备流程的生命周期归应用所有，不归准备页的 ViewModel 所有。
 * 以前 `PrepareViewModel.onCleared()` 会取消任务，用户切到下载页/退到后台就把正在
 * 转写的音频任务杀掉，而下载页的任务行仍是 COMPLETED，导致「下载完成但转写/解析不可用」。
 * 现在：
 * - 任务在应用级 [CoroutineScope] 中运行，离开准备页不会中断；
 * - 同一 `bvid + partId` 同时只有一个任务，重复进入页面复用同一状态；
 * - 只有用户点「取消」才会真正取消；
 * - 失败/取消后再次进入准备页可以看到上次结果，并手动重试（不会偷偷重跑）。
 *
 * 任务状态只保存在内存：进程被杀后重新进入会从 Idle 开始，靠缓存的音频/已有转写稿
 * 继续或复用（`TranscribeCoordinator` 会跳过已下载完成的音频）。
 */
class PrepareTaskManager(
    /**
     * 启动一次准备流程的入口。抽成 lambda（而不是直接持有 TranscribeCoordinator）
     * 让状态机本身可以在纯 JVM 单测里驱动，不需要 Android 媒体/网络依赖。
     */
    private val prepareFlow: (bvid: String, partId: Long) -> Flow<PrepareEvent>,
    private val scope: CoroutineScope,
) {
    private class Task(
        val state: MutableStateFlow<PrepareStatus>,
    ) {
        /**
         * 每次启动/取消都自增：被取消的旧协程可能稍后才跑完 catch/finally，
         * 只允许「当前这一代」任务的回调写状态，避免旧任务把新任务的 Running/Done 覆盖掉。
         */
        val generation = AtomicInteger(0)
        @Volatile var job: Job? = null
    }

    private val lock = Any()
    private val tasks = ConcurrentHashMap<String, Task>()

    private fun keyOf(bvid: String, partId: Long): String = "$bvid:$partId"

    private fun taskOf(bvid: String, partId: Long): Task =
        tasks.computeIfAbsent(keyOf(bvid, partId)) { Task(MutableStateFlow(PrepareStatus.Idle)) }

    /** 观察某个视频分 P 的准备状态。只观察，不启动任务。 */
    fun observe(bvid: String, partId: Long): StateFlow<PrepareStatus> = taskOf(bvid, partId).state.asStateFlow()

    /** 页面进入时调用：只有 Idle 才启动，已有进行中/已完成/失败的任务原样展示。 */
    fun ensureStarted(bvid: String, partId: Long) {
        val task = taskOf(bvid, partId)
        synchronized(lock) {
            if (task.job?.isActive == true) return
            if (task.state.value !is PrepareStatus.Idle) return
            launch(task, bvid, partId)
        }
    }

    /** 显式重试：取消旧任务（如有）后从头开始。 */
    fun restart(bvid: String, partId: Long) {
        val task = taskOf(bvid, partId)
        synchronized(lock) {
            task.generation.incrementAndGet()
            task.job?.cancel()
            launch(task, bvid, partId)
        }
    }

    /** 用户显式取消。 */
    fun cancel(bvid: String, partId: Long) {
        val task = tasks[keyOf(bvid, partId)] ?: return
        synchronized(lock) {
            task.generation.incrementAndGet()
            task.job?.cancel()
            task.job = null
            task.state.value = PrepareStatus.Cancelled
        }
        TranscribeTaskHooks.cancelled(bvid, partId)
    }

    /** 当前是否有一个进行中的准备任务（供下载页/总结页判断能否直接复用）。 */
    fun isRunning(bvid: String, partId: Long): Boolean =
        tasks[keyOf(bvid, partId)]?.job?.isActive == true

    private fun launch(task: Task, bvid: String, partId: Long) {
        val state = task.state
        val generation = task.generation.incrementAndGet()
        fun current() = task.generation.get() == generation
        state.value = PrepareStatus.Running(PrepareStage.SUBTITLE, 0f, "准备中…")
        var lastReportLabel = ""
        var lastReportPercent = -1
        var lastReportAtMs = 0L
        fun reportProgress(label: String, fraction: Float) {
            val clamped = fraction.coerceIn(0f, 1f)
            val percent = (clamped * 100).toInt()
            val now = System.nanoTime() / 1_000_000L
            if (label == lastReportLabel && percent == lastReportPercent) return
            // 进度回调可能非常密集（音频逐帧解码），通知更新按「阶段变化或 ≥1% 且 ≥500ms」节流。
            if (label == lastReportLabel && now - lastReportAtMs < NOTIFY_THROTTLE_MS) return
            lastReportLabel = label
            lastReportPercent = percent
            lastReportAtMs = now
            TranscribeTaskHooks.progress(bvid, partId, label, clamped)
        }
        reportProgress("准备中…", 0f)
        task.job = scope.launch {
            try {
                prepareFlow(bvid, partId).collect { event ->
                    if (!current()) return@collect
                    when (event) {
                        is PrepareEvent.Stage -> {
                            val fraction = event.fraction.coerceIn(0f, 1f)
                            state.value = PrepareStatus.Running(
                                stage = event.stage,
                                fraction = fraction,
                                label = event.label,
                            )
                            reportProgress(event.label, fraction)
                        }
                        is PrepareEvent.Done -> {
                            state.value = PrepareStatus.Done(event.transcript, event.viaSubtitle)
                            TranscribeTaskHooks.finished(bvid, partId, true)
                        }
                        is PrepareEvent.Failed -> {
                            state.value = PrepareStatus.Failed(event.error)
                            TranscribeTaskHooks.finished(bvid, partId, false)
                        }
                    }
                }
                // 流结束却没有终态（provider 违约）：不要停在 Running 让 UI 永远转圈。
                if (current() && state.value is PrepareStatus.Running) {
                    state.value = PrepareStatus.Failed(
                        AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "准备过程意外结束，请重试",
                            detail = "prepare_stream_ended_without_terminal",
                            retryable = true,
                        ),
                    )
                    TranscribeTaskHooks.finished(bvid, partId, false)
                }
            } catch (e: CancellationException) {
                if (current() && state.value is PrepareStatus.Running) {
                    state.value = PrepareStatus.Cancelled
                    TranscribeTaskHooks.finished(bvid, partId, false)
                }
            } catch (e: Throwable) {
                if (current()) {
                    state.value = PrepareStatus.Failed(
                        AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "准备过程出错，请重试",
                            detail = e::class.java.simpleName,
                            retryable = true,
                        ),
                    )
                    TranscribeTaskHooks.finished(bvid, partId, false)
                }
            }
        }
    }

    private companion object {
        const val NOTIFY_THROTTLE_MS = 500L
    }
}
