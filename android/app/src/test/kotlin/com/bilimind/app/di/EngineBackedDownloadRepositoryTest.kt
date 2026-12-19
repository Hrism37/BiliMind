package com.bilimind.app.di

import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.download.DownloadEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EngineBackedDownloadRepository] 的接线单测。
 *
 * 用「假仓库 + 真实 [DownloadEngine]」驱动：测的是装饰器把**用户动作**路由给引擎、
 * 把**观察与引擎回报**委托给持久层这一层接线，而不是重新实现一遍引擎状态机。
 */
class EngineBackedDownloadRepositoryTest {

    private class FakeDownloadRepository : DownloadRepository {
        val pauseCalls = mutableListOf<String>()
        val resumeCalls = mutableListOf<String>()
        val cancelCalls = mutableListOf<String>()
        var restoreCalls = 0
        val tasks = MutableStateFlow<List<DownloadTaskView>>(emptyList())

        override fun observeTasks(): Flow<List<DownloadTaskView>> = tasks

        override fun observeTask(taskId: String): Flow<DownloadTaskView?> = MutableStateFlow(null)

        override suspend fun enqueue(spec: DownloadSpec): AppResult<String> =
            AppResult.Success("task-${spec.taskId}")

        override suspend fun pause(taskId: String): AppResult<Unit> {
            pauseCalls += taskId
            return AppResult.Success(Unit)
        }

        override suspend fun resume(taskId: String): AppResult<Unit> {
            resumeCalls += taskId
            return AppResult.Success(Unit)
        }

        override suspend fun cancel(taskId: String): AppResult<Unit> {
            cancelCalls += taskId
            return AppResult.Success(Unit)
        }

        override suspend fun restorePending(): AppResult<Int> {
            restoreCalls += 1
            return AppResult.Success(2)
        }

        override suspend fun updateProgress(taskId: String, downloadedBytes: Long): AppResult<Unit> =
            AppResult.Success(Unit)

        override suspend fun updateState(
            taskId: String,
            state: DownloadState,
            errorText: String?,
        ): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun updateChunkProgress(
            chunkId: String,
            downloadedBytes: Long,
            state: ChunkState,
        ): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun updateRangeSupported(taskId: String, supported: Boolean): AppResult<Unit> =
            AppResult.Success(Unit)
    }

    private fun setup(): Pair<FakeDownloadRepository, EngineBackedDownloadRepository> {
        val repo = FakeDownloadRepository()
        val engine = DownloadEngine(
            tasks = repo,
            dispatchers = DefaultAppDispatchers,
        )
        return repo to EngineBackedDownloadRepository(repo, engine)
    }

    @Test
    fun pause_isRoutedToEngineWhichCallsRepository() = runBlocking {
        val (repo, decorator) = setup()

        val result = decorator.pause("t1")

        assertTrue(result is AppResult.Success)
        assertEquals(listOf("t1"), repo.pauseCalls)
    }

    @Test
    fun cancel_isRoutedToEngineWhichDeletesTaskRow() = runBlocking {
        val (repo, decorator) = setup()

        val result = decorator.cancel("t2")

        assertTrue(result is AppResult.Success)
        assertEquals(listOf("t2"), repo.cancelCalls)
    }

    @Test
    fun resume_withoutCachedSpec_failsHonestlyAndDoesNotFlipState() = runBlocking {
        val (repo, decorator) = setup()

        // 进程重启后 specCache 为空：引擎必须返回明确的失败，而不是假装恢复成功。
        val result = decorator.resume("t3")

        assertTrue(result is AppResult.Failure)
        assertEquals(ErrorCode.DOWNLOAD_INCOMPLETE, (result as AppResult.Failure).error.code)
        assertTrue("未缓存 spec 时不应把状态机推进到 DOWNLOADING", repo.resumeCalls.isEmpty())
    }

    @Test
    fun restorePending_isRoutedToEngine() = runBlocking {
        val (repo, decorator) = setup()

        val result = decorator.restorePending()

        assertTrue(result is AppResult.Success)
        assertEquals(2, (result as AppResult.Success).data)
        assertEquals(1, repo.restoreCalls)
    }

    @Test
    fun observe_delegatesToRepository() = runBlocking {
        val (repo, decorator) = setup()

        assertEquals(emptyList<DownloadTaskView>(), decorator.observeTasks().first())
        assertEquals(null, decorator.observeTask("t4").first())

        repo.tasks.value = emptyList()
        assertTrue(decorator.observeTasks().first().isEmpty())
    }
}
