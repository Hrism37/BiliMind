package com.bilimind.app.di

import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.download.DownloadEngine
import kotlinx.coroutines.flow.Flow

/**
 * 给下载页 UI 用的 [DownloadRepository] 门面：**用户动作走引擎，观察与入队走仓库**。
 *
 * 为什么需要这层：
 * - `:feature:download` 只能依赖 `:core:common` 的接口，不能直接 import `:data:download` 的引擎；
 * - 而 `DownloadRepositoryImpl` 的 `pause/resume/cancel` 只会改数据库状态。若下载页把
 *   「暂停」只写进库，正在跑的引擎协程并不会收到 [PauseToken][com.bilimind.data.download.PauseToken]，
 *   下一轮进度回写还会把状态翻回 DOWNLOADING；「取消」也不会清理 `.part` 临时文件。
 * - [DownloadEngine] 已经实现了正确的「先落库再发信号 / 先 abort 再删行」顺序，这里只是把
 *   同一进程里用户意图路由到它，不复制任何状态机规则。
 *
 * 注意与引擎内部的 `tasks` 不是同一个对象：引擎构造时拿的是 `DownloadRepositoryImpl`
 * 本身，它回写进度时直接走数据库，不经过本类，因此不会出现「decorator → 引擎 → decorator」
 * 的递归。
 */
internal class EngineBackedDownloadRepository(
    private val delegate: DownloadRepository,
    private val engine: DownloadEngine,
) : DownloadRepository {

    override fun observeTasks(): Flow<List<DownloadTaskView>> = delegate.observeTasks()

    override fun observeTask(taskId: String): Flow<DownloadTaskView?> = delegate.observeTask(taskId)

    override suspend fun enqueue(spec: DownloadSpec): AppResult<String> = delegate.enqueue(spec)

    /**
     * 读回持久化的任务描述：观察与读库归仓库，页面/诊断可直接用它核对续传所需字段。
     */
    override suspend fun loadSpec(taskId: String): DownloadSpec? = delegate.loadSpec(taskId)

    /**
     * 暂停：委托引擎。引擎先落库（状态机校验失败会如实返回 Failure），成功后再通知协程暂停。
     * 对「库里存在但本进程没跑过」的任务（如重启后残留），只改状态不报错，语义一致。
     */
    override suspend fun pause(taskId: String): AppResult<Unit> = engine.pause(taskId)

    /**
     * 继续/重试：委托引擎。
     *
     * 同进程内引擎持有 `specCache`，可以直接续跑；进程重启后缓存已失，引擎会通过
     * `DownloadRepository.loadSpec` 从库里读回入队时持久化的 `url` / 脱敏 `headers` /
     * 块数 / 并发，再按 `.part` 与进度文件断点续传。只有任务记录缺失时才会如实返回
     * 「缺少下载地址，请重新添加这个下载任务」，不会假装恢复成功。
     */
    override suspend fun resume(taskId: String): AppResult<Unit> = engine.resume(taskId)

    /**
     * 取消/删除：委托引擎。引擎会先读 taskId 的临时文件路径，再 abort 协程、删行、
     * 清 `.part` 与进度文件，避免页面删除后磁盘残留。
     */
    override suspend fun cancel(taskId: String): AppResult<Unit> = engine.cancel(taskId)

    /** 启动恢复：委托引擎（内部再调仓库的 `restorePending`，并打一条日志）。 */
    override suspend fun restorePending(): AppResult<Int> {
        AppLogger.i(TAG, "下载页触发启动恢复：重置残留的下载中/合并中任务")
        return engine.restorePending()
    }

    // --- 引擎回报入口：本类不承担这些写入，直接委托给持久层实现 -----------------

    override suspend fun updateProgress(taskId: String, downloadedBytes: Long): AppResult<Unit> =
        delegate.updateProgress(taskId, downloadedBytes)

    override suspend fun updateState(
        taskId: String,
        state: DownloadState,
        errorText: String?,
    ): AppResult<Unit> = delegate.updateState(taskId, state, errorText)

    override suspend fun updateChunkProgress(
        chunkId: String,
        downloadedBytes: Long,
        state: ChunkState,
    ): AppResult<Unit> = delegate.updateChunkProgress(chunkId, downloadedBytes, state)

    override suspend fun updateRangeSupported(taskId: String, supported: Boolean): AppResult<Unit> =
        delegate.updateRangeSupported(taskId, supported)

    private companion object {
        const val TAG = "DownloadUiRepo"
    }
}
