package com.bilimind.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DownloadEngine] 相关的纯逻辑单测：暂停/中止信号、终局枚举与常量约定。
 *
 * 为什么只测这些：[DownloadEngine] 的 `enqueue` / `pause` / `resume` / `cancel` / `shutdown`
 * 几乎每条路径都会调用 `AppLogger`（→ `android.util.Log`），而本模块单测不允许加
 * `testOptions.unitTests.isReturnDefaultValues = true`；构造引擎还会拉起真实协程与磁盘探测。
 * 因此这里锁定不依赖 Android / 协程调度的值类型与常量——它们定义了状态机的对外契约。
 */
class DownloadEnginePureLogicTest {

    // ---------- PauseToken ----------

    @Test
    fun `PauseToken 初始状态为未暂停未中止`() {
        val token = PauseToken()
        assertFalse(token.isPaused)
        assertFalse(token.isAborted)
        assertFalse(token.shouldStop)
    }

    @Test
    fun `PauseToken pause 幂等且仅置暂停标记`() {
        val token = PauseToken()
        token.pause()
        token.pause()
        assertTrue(token.isPaused)
        assertFalse(token.isAborted)
        assertTrue(token.shouldStop)
    }

    @Test
    fun `PauseToken abort 仅置中止标记`() {
        val token = PauseToken()
        token.abort()
        assertTrue(token.isAborted)
        assertFalse(token.isPaused)
        assertTrue(token.shouldStop)
    }

    @Test
    fun `PauseToken 先 pause 后 abort 两个标记都保留`() {
        val token = PauseToken()
        token.pause()
        token.abort()
        assertTrue(token.isPaused)
        assertTrue(token.isAborted)
        assertTrue(token.shouldStop)
    }

    @Test
    fun `PauseToken 先 abort 后 pause 两个标记都保留`() {
        val token = PauseToken()
        token.abort()
        token.pause()
        assertTrue(token.isAborted)
        assertTrue(token.isPaused)
        assertTrue(token.shouldStop)
    }

    // ---------- DownloadOutcome ----------

    @Test
    fun `DownloadOutcome 定义完成暂停中止三种终局`() {
        assertEquals(
            listOf("COMPLETED", "PAUSED", "ABORTED"),
            DownloadOutcome.values().map { it.name },
        )
        assertEquals(3, DownloadOutcome.values().size)
    }

    // ---------- 常量约定 ----------

    @Test
    fun `DownloadEngine 并发与空间预留常量符合设计`() {
        assertEquals(2, DownloadEngine.DEFAULT_MAX_CONCURRENT_TASKS)
        assertEquals(50L * 1024L * 1024L, DownloadEngine.MIN_FREE_RESERVE_BYTES)
    }

    @Test
    fun `ChunkedDownloader 缓冲重试与退避常量符合设计`() {
        assertEquals(64 * 1024, ChunkedDownloader.BUFFER_SIZE)
        assertEquals(3, ChunkedDownloader.MAX_RETRIES)
        assertEquals(1_000L, ChunkedDownloader.BACKOFF_BASE_MILLIS)
        assertEquals(250L, ChunkedDownloader.JITTER_MILLIS)
        assertEquals(1_000L, ChunkedDownloader.CHUNK_FLUSH_INTERVAL_MILLIS)
    }

    @Test
    fun `下载临时文件与断点记录后缀保持约定`() {
        // ChunkProgressStore 的路径由 targetPath + CHUNK_PROGRESS_SUFFIX 拼出；
        // 改名或换目录都会让旧进度文件失效，这里显式钉住。
        assertEquals(".part", PART_SUFFIX)
        assertEquals(".part.chunks", CHUNK_PROGRESS_SUFFIX)
    }
}
