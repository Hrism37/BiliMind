package com.bilimind.feature.download

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.ui.component.PillTone

/**
 * 下载流程的四个真实阶段。
 *
 * 为什么只用这四个：`DownloadState` 里真实存在的推进态就是
 * WAITING（排队）→ DOWNLOADING（下载）→ MERGING（合并）→ COMPLETED（完成），
 * `DownloadEngine` 的文档也是按这张表驱动的。PAUSED / FAILED 不是新阶段，
 * 而是「停在某一阶段上的中断」，由 [StageStepStatus] 表达。
 *
 * 不在这里编造「解析」「准备」之类引擎里没有的步骤：用户会看到永远不亮的假步骤，
 * 既误导又把问题藏起来。
 */
internal enum class DownloadStage(val label: String) {
    QUEUED("排队"),
    DOWNLOADING("下载"),
    MERGING("合并"),
    COMPLETED("完成"),
}

/**
 * 步骤指示里单个阶段的状态。
 *
 * DONE 与 CURRENT 分开，是为了让「已经走过」保持中性色、只有当前所在阶段用磁石青强调；
 * PAUSED / FAILED 直接标在流程停住的那一步上，用户能一眼看出是卡在下载还是卡在合并。
 */
internal enum class StageStepStatus {
    DONE,
    CURRENT,
    TODO,
    PAUSED,
    FAILED,
}

internal data class StageProgress(
    val stage: DownloadStage,
    val status: StageStepStatus,
)

/**
 * 把真实状态 + 分块字段映射成四步阶段指示。
 *
 * 两条需要解释的推导：
 * 1. **PAUSED 停在哪一步**：`pause` 只允许从 WAITING / DOWNLOADING 进入 PAUSED，
 *    所以只要已有下载字节或已完成块，就说明暂停发生在「下载」步，否则停在「排队」步；
 *    用 [downloadedBytes] / [chunkCompleted] 这两个真实字段判断，不靠猜。
 * 2. **FAILED 停在哪一步**：`DownloadEngine.completeTask` 先把状态写成 MERGING 再改名，
 *    改名失败才 markFailed；而 chunkCompleted >= chunkTotal（且 chunkTotal > 0）只有
 *    「全部块写完」时才成立，因此满足它时失败发生在「合并」步，否则在「下载」步
 *    （Range 探测失败也在下载开始前，归到下载步更贴近用户感知）。
 */
internal fun stageStepsFor(
    state: DownloadState,
    downloadedBytes: Long,
    chunkCompleted: Int,
    chunkTotal: Int,
): List<StageProgress> {
    fun step(stage: DownloadStage, status: StageStepStatus) = StageProgress(stage, status)

    val queued = DownloadStage.QUEUED
    val downloading = DownloadStage.DOWNLOADING
    val merging = DownloadStage.MERGING
    val completed = DownloadStage.COMPLETED

    return when (state) {
        DownloadState.WAITING -> listOf(
            step(queued, StageStepStatus.CURRENT),
            step(downloading, StageStepStatus.TODO),
            step(merging, StageStepStatus.TODO),
            step(completed, StageStepStatus.TODO),
        )

        DownloadState.DOWNLOADING -> listOf(
            step(queued, StageStepStatus.DONE),
            step(downloading, StageStepStatus.CURRENT),
            step(merging, StageStepStatus.TODO),
            step(completed, StageStepStatus.TODO),
        )

        DownloadState.MERGING -> listOf(
            step(queued, StageStepStatus.DONE),
            step(downloading, StageStepStatus.DONE),
            step(merging, StageStepStatus.CURRENT),
            step(completed, StageStepStatus.TODO),
        )

        // 完成时把最后一步标成 CURRENT：前几步已经中性色，留一个强调点告诉用户「走到终点了」。
        DownloadState.COMPLETED -> listOf(
            step(queued, StageStepStatus.DONE),
            step(downloading, StageStepStatus.DONE),
            step(merging, StageStepStatus.DONE),
            step(completed, StageStepStatus.CURRENT),
        )

        DownloadState.PAUSED -> {
            val started = downloadedBytes > 0L || chunkCompleted > 0
            if (started) {
                listOf(
                    step(queued, StageStepStatus.DONE),
                    step(downloading, StageStepStatus.PAUSED),
                    step(merging, StageStepStatus.TODO),
                    step(completed, StageStepStatus.TODO),
                )
            } else {
                listOf(
                    step(queued, StageStepStatus.PAUSED),
                    step(downloading, StageStepStatus.TODO),
                    step(merging, StageStepStatus.TODO),
                    step(completed, StageStepStatus.TODO),
                )
            }
        }

        DownloadState.FAILED -> {
            val mergeFailed = chunkTotal > 0 && chunkCompleted >= chunkTotal
            if (mergeFailed) {
                listOf(
                    step(queued, StageStepStatus.DONE),
                    step(downloading, StageStepStatus.DONE),
                    step(merging, StageStepStatus.FAILED),
                    step(completed, StageStepStatus.TODO),
                )
            } else {
                listOf(
                    step(queued, StageStepStatus.DONE),
                    step(downloading, StageStepStatus.FAILED),
                    step(merging, StageStepStatus.TODO),
                    step(completed, StageStepStatus.TODO),
                )
            }
        }
    }
}

/**
 * 下载模式文案，全部来自真实字段，不凭状态猜：
 * - `rangeSupported` 是 `RangeProbe` 的探测结论（落库字段）。
 *   `ChunkedDownloader.Session.run` 在 false 时走 `runSequential`（单连接顺序流式），
 *   true 时走 `runChunked`（分块并发，信号量限制并发数）。
 * - 有效并发取 `min(concurrency, chunkTotal)`：信号量许可再大，块数不够也并发不起来，
 *   按实际能同时跑的连接数显示才不虚报。
 * - WAITING 且 `rangeSupported=false` 时探测还没发生（入队时该字段默认 false），
 *   此时显示「普通流式」是错的，所以单列「模式待探测」。
 */
internal fun downloadModeLabel(
    state: DownloadState,
    rangeSupported: Boolean,
    chunkTotal: Int,
    concurrency: Int,
): String = when {
    state == DownloadState.WAITING && !rangeSupported -> "模式待探测"
    !rangeSupported -> "普通流式"
    else -> {
        val effective = minOf(concurrency.coerceAtLeast(1), chunkTotal.coerceAtLeast(1))
        "分块并发 ×" + effective
    }
}

/**
 * 顶栏副标题里的任务统计。
 *
 * 为什么按「非零才显示」拼：任务少时写「进行中 0 · 已暂停 0 · 已完成 1」全是噪音；
 * 只列出真实存在的分项，空列表返回 null 让顶栏不显示副标题。
 * WAITING 归进「进行中」——它在队列里等着被调度，对用户来说仍是未完成的活。
 */
internal fun downloadSummary(rows: List<DownloadRowUi>): String? {
    if (rows.isEmpty()) return null
    var active = 0
    var paused = 0
    var done = 0
    var failed = 0
    for (row in rows) {
        when (row.state) {
            DownloadState.WAITING, DownloadState.DOWNLOADING, DownloadState.MERGING -> active++
            DownloadState.PAUSED -> paused++
            DownloadState.COMPLETED -> done++
            DownloadState.FAILED -> failed++
        }
    }
    val parts = ArrayList<String>(4)
    if (active > 0) parts.add("进行中 " + active)
    if (paused > 0) parts.add("已暂停 " + paused)
    if (done > 0) parts.add("已完成 " + done)
    if (failed > 0) parts.add("失败 " + failed)
    return parts.joinToString(" · ")
}

/**
 * 失败任务 → [AppError]，供 `ErrorCallout` 展示。
 *
 * 为什么 code 用 UNKNOWN：数据库只落 `errorText` 文案，没有保存引擎当时的 `ErrorCode`，
 * 这里不伪造具体错误码；`ErrorCallout` 只展示 `message`，code 不进入界面。
 * 为什么 retryable 恒为 true：`DownloadRepositoryImpl.resume` 的 allowedFrom 明确包含 FAILED，
 * 「失败 → 重试（resume）」是契约允许的真实路径。
 */
internal fun failureErrorOf(state: DownloadState, errorText: String?): AppError? {
    if (state != DownloadState.FAILED) return null
    return AppError(
        code = ErrorCode.UNKNOWN,
        message = errorText?.takeIf { it.isNotBlank() } ?: "下载失败，请重试",
        retryable = true,
    )
}

/** 状态胶囊色调。强调色只给「正在推进」的两步，完成/暂停/失败用语义色。 */
internal fun pillToneFor(state: DownloadState): PillTone = when (state) {
    DownloadState.WAITING -> PillTone.NEUTRAL
    DownloadState.DOWNLOADING -> PillTone.ACCENT
    DownloadState.PAUSED -> PillTone.WARNING
    DownloadState.MERGING -> PillTone.ACCENT
    DownloadState.COMPLETED -> PillTone.SUCCESS
    DownloadState.FAILED -> PillTone.DANGER
}
