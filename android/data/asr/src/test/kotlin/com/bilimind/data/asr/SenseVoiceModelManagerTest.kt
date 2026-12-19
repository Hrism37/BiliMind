package com.bilimind.data.asr

import com.bilimind.core.common.repo.LocalAsrModelFile
import com.bilimind.core.common.repo.LocalAsrModelInfo
import com.bilimind.core.common.repo.LocalAsrModelState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/**
 * SenseVoice 本地模型下载器的纯 JVM 单测。
 *
 * 用内存流实现 [ModelFileFetcher]，覆盖：状态流、顺序下载、Range/206 续传、200 忽略 Range
 * 时从头重写、截断保留 `.part` 并可续传、超大 `.part` 作废、HTTP 错误可重试性、字节校验、
 * 取消保留 `.part`、删除与刷新。不访问真实网络，不依赖 Android。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SenseVoiceModelManagerTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("sensevoice-model-test-").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    // --- 测试工具 -----------------------------------------------------------

    private fun manifest(vararg files: LocalAsrModelFile): LocalAsrModelInfo =
        LocalAsrModelInfo(label = "test-model", files = files.toList())

    private fun file(name: String, size: Int): LocalAsrModelFile =
        LocalAsrModelFile(name = name, sizeBytes = size.toLong(), url = "https://example.test/$name")

    private fun bytes(n: Int, seed: Int = 0): ByteArray =
        ByteArray(n) { ((it + seed) % 251).toByte() }

    private fun response(code: Int, data: ByteArray, contentRange: String? = null): ModelFetchResult =
        ModelFetchResult(code = code, contentRange = contentRange, body = ByteArrayInputStream(data))

    private class FakeFetcher(
        var handler: suspend (url: String, rangeStart: Long) -> ModelFetchResult,
    ) : ModelFileFetcher {
        val requests = mutableListOf<Pair<String, Long>>()

        override suspend fun fetch(url: String, rangeStart: Long): ModelFetchResult {
            requests += url to rangeStart
            return handler(url, rangeStart)
        }
    }

    private fun manager(fetcher: ModelFileFetcher, info: LocalAsrModelInfo, scope: kotlinx.coroutines.CoroutineScope): SenseVoiceModelManager =
        SenseVoiceModelManager(modelDir = dir, fetcher = fetcher, scope = scope, info = info)

    // --- 清单常量与初始状态 --------------------------------------------------

    @Test
    fun defaultSpec_hasExpectedFilesAndSizes() {
        val info = SenseVoiceModelSpec.defaultInfo
        assertEquals("SenseVoice-Small int8 (2024-07-17)", info.label)
        assertEquals(2, info.files.size)
        assertEquals("model.int8.onnx", info.files[0].name)
        assertEquals(239_233_841L, info.files[0].sizeBytes)
        assertEquals("tokens.txt", info.files[1].name)
        assertEquals(315_894L, info.files[1].sizeBytes)
        assertEquals(239_549_735L, info.totalBytes)
        assertTrue(info.files.all { it.url.startsWith("https://hf-mirror.com/") })
    }

    @Test
    fun initialState_isNotInstalled_whenNothingOnDisk() = runTest {
        val m = manager(FakeFetcher { _, _ -> error("不应发起请求") }, manifest(file("a.bin", 4)), this)
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)
    }

    @Test
    fun initialState_isInstalled_whenAllFilesMatchOnDisk() = runTest {
        val m0 = manifest(file("a.bin", 4), file("b.bin", 3))
        File(dir, "a.bin").writeBytes(bytes(4))
        File(dir, "b.bin").writeBytes(bytes(3))
        val m = manager(FakeFetcher { _, _ -> error("不应发起请求") }, m0, this)
        assertEquals(LocalAsrModelState.Installed(7L), m.state.value)
    }

    @Test
    fun initialState_isNotInstalled_whenSizesMismatch() = runTest {
        val m0 = manifest(file("a.bin", 4))
        File(dir, "a.bin").writeBytes(bytes(3))
        val m = manager(FakeFetcher { _, _ -> error("不应发起请求") }, m0, this)
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)
    }

    // --- 下载成功与进度 ------------------------------------------------------

    @Test
    fun download_downloadsFilesInOrder_andEmitsProgress() = runTest {
        val info = manifest(file("a.bin", 4), file("b.bin", 3))
        val a = bytes(4, seed = 1)
        val b = bytes(3, seed = 2)
        val fetcher = FakeFetcher { url, start ->
            assertEquals(0L, start)
            when {
                url.endsWith("/a.bin") -> response(200, a)
                url.endsWith("/b.bin") -> response(200, b)
                else -> error("unexpected url $url")
            }
        }
        val m = manager(fetcher, info, this)
        val states = mutableListOf<LocalAsrModelState>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { m.state.collect { states += it } }

        m.download()
        advanceUntilIdle()

        assertEquals(LocalAsrModelState.Installed(7L), m.state.value)
        assertArrayEquals(a, File(dir, "a.bin").readBytes())
        assertArrayEquals(b, File(dir, "b.bin").readBytes())
        assertFalse(File(dir, "a.bin.part").exists())
        assertFalse(File(dir, "b.bin.part").exists())
        // 顺序：先 a 后 b，均从 0 开始。
        assertEquals(listOf("https://example.test/a.bin" to 0L, "https://example.test/b.bin" to 0L), fetcher.requests)
        // 进度事件：至少有一次 Downloading，且最终落定 Installed。
        assertTrue(states.any { it is LocalAsrModelState.Downloading })
        assertTrue(states.any { it is LocalAsrModelState.Downloading && it.progress > 0f })
        assertEquals(LocalAsrModelState.Installed(7L), states.last())
        collector.cancel()
    }

    @Test
    fun download_isNoOp_whenAlreadyInstalledOrDownloading() = runTest {
        val info = manifest(file("a.bin", 4))
        File(dir, "a.bin").writeBytes(bytes(4))
        val fetcher = FakeFetcher { _, _ -> error("已安装不应再下载") }
        val m = manager(fetcher, info, this)

        m.download() // 已安装
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertTrue(fetcher.requests.isEmpty())

        // 正在下载时再次 download() 不应发起第二次请求。
        val freshDirInfo = manifest(file("c.bin", 4))
        val gate = CompletableDeferred<Unit>()
        val slowFetcher = FakeFetcher { _, _ ->
            gate.await()
            response(200, bytes(4))
        }
        val m2 = manager(slowFetcher, freshDirInfo, this)
        m2.download()
        runCurrent()
        m2.download()
        runCurrent()
        assertEquals(1, slowFetcher.requests.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.Installed(4L), m2.state.value)
    }

    // --- 续传分支 ------------------------------------------------------------

    @Test
    fun download_resumesFromExistingPart_withRangeAnd206() = runTest {
        val info = manifest(file("a.bin", 4))
        val full = bytes(4, seed = 7)
        File(dir, "a.bin.part").writeBytes(full.copyOfRange(0, 2))

        val fetcher = FakeFetcher { _, start ->
            assertEquals(2L, start)
            response(206, full.copyOfRange(2, 4), contentRange = "bytes 2-3/4")
        }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertEquals(listOf("https://example.test/a.bin" to 2L), fetcher.requests)
        assertArrayEquals(full, File(dir, "a.bin").readBytes())
        assertFalse(File(dir, "a.bin.part").exists())
    }

    @Test
    fun download_restartsFromZero_whenServerIgnoresRangeWith200() = runTest {
        val info = manifest(file("a.bin", 4))
        val full = bytes(4, seed = 9)
        // 旧 .part 内容不可信（模拟换源/坏数据）——200 时必须以响应体覆盖整个文件。
        File(dir, "a.bin.part").writeBytes(byteArrayOf(0x7f, 0x7f))

        val fetcher = FakeFetcher { _, start ->
            assertEquals(2L, start)
            response(200, full)
        }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertArrayEquals(full, File(dir, "a.bin").readBytes())
        assertFalse(File(dir, "a.bin.part").exists())
    }

    @Test
    fun download_discardsPartForRandomData_when206StartMismatches() = runTest {
        val info = manifest(file("a.bin", 4))
        File(dir, "a.bin.part").writeBytes(bytes(2))
        val fetcher = FakeFetcher { _, _ ->
            // 请求从 2 开始，服务端却返回从 0 开始的区间（Content-Range 不匹配）。
            response(206, bytes(4), contentRange = "bytes 0-3/4")
        }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val state = m.state.value
        assertTrue("期望 Failed，实际 $state", state is LocalAsrModelState.Failed)
        assertTrue((state as LocalAsrModelState.Failed).retryable)
        assertTrue(state.message.contains("续传响应不匹配"))
        // 不可信的 .part 已作废。
        assertFalse(File(dir, "a.bin.part").exists())
    }

    @Test
    fun download_restarts_whenPartLargerThanDeclaredSize() = runTest {
        val info = manifest(file("a.bin", 4))
        val full = bytes(4, seed = 3)
        File(dir, "a.bin.part").writeBytes(bytes(6)) // 比声明大小还大
        val fetcher = FakeFetcher { _, start ->
            assertEquals(0L, start)
            response(200, full)
        }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertArrayEquals(full, File(dir, "a.bin").readBytes())
    }

    // --- 失败分支 ------------------------------------------------------------

    @Test
    fun download_keepsPartAndFailsRetryable_onTruncatedBody_thenResumes() = runTest {
        val info = manifest(file("a.bin", 4))
        val full = bytes(4, seed = 5)
        var attempt = 0
        val fetcher = FakeFetcher { _, start ->
            attempt += 1
            if (attempt == 1) {
                assertEquals(0L, start)
                response(200, full.copyOfRange(0, 2)) // 连接中途断开：只给 2 字节
            } else {
                assertEquals(2L, start)
                response(206, full.copyOfRange(2, 4), contentRange = "bytes 2-3/4")
            }
        }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val failed = m.state.value as LocalAsrModelState.Failed
        assertTrue(failed.retryable)
        assertTrue(failed.message.contains("不完整"))
        // 保留 .part（2 字节），不落正式名。
        assertEquals(2L, File(dir, "a.bin.part").length())
        assertFalse(File(dir, "a.bin").exists())

        m.download() // 重试续传
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertArrayEquals(full, File(dir, "a.bin").readBytes())
        assertEquals(listOf(0L, 2L), fetcher.requests.map { it.second })
    }

    @Test
    fun download_failsRetryable_whenBodyExceedsDeclaredSize() = runTest {
        val info = manifest(file("a.bin", 4))
        val fetcher = FakeFetcher { _, _ -> response(200, bytes(6)) }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val failed = m.state.value as LocalAsrModelState.Failed
        assertTrue(failed.retryable)
        assertTrue(failed.message.contains("超出预期大小"))
        assertFalse(File(dir, "a.bin").exists())
    }

    @Test
    fun download_failsNonRetryable_on4xx() = runTest {
        val info = manifest(file("a.bin", 4))
        val fetcher = FakeFetcher { _, _ -> response(404, ByteArray(0)) }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val failed = m.state.value as LocalAsrModelState.Failed
        assertFalse(failed.retryable)
        assertTrue(failed.message.contains("404"))
    }

    @Test
    fun download_failsRetryable_on5xx() = runTest {
        val info = manifest(file("a.bin", 4))
        val fetcher = FakeFetcher { _, _ -> response(503, ByteArray(0)) }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val failed = m.state.value as LocalAsrModelState.Failed
        assertTrue(failed.retryable)
        assertTrue(failed.message.contains("503"))
    }

    @Test
    fun download_failsRetryable_onNetworkException() = runTest {
        val info = manifest(file("a.bin", 4))
        val fetcher = FakeFetcher { _, _ -> throw java.io.IOException("connection reset") }
        val m = manager(fetcher, info, this)
        m.download()
        advanceUntilIdle()

        val failed = m.state.value as LocalAsrModelState.Failed
        assertTrue(failed.retryable)
        // 不把技术异常文案直接暴露给用户。
        assertFalse(failed.message.contains("connection reset"))
    }

    // --- 取消 / 删除 / 刷新 ---------------------------------------------------

    @Test
    fun cancel_keepsPart_andReturnsToNotInstalled() = runTest {
        val info = manifest(file("a.bin", 4))
        val full = bytes(4, seed = 11)
        File(dir, "a.bin.part").writeBytes(full.copyOfRange(0, 2))

        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val fetcher = FakeFetcher { _, start ->
            calls += 1
            if (calls == 1) {
                gate.await() // 永远挂起直到被取消
                error("不应到达")
            } else {
                assertEquals(2L, start)
                response(206, full.copyOfRange(2, 4), contentRange = "bytes 2-3/4")
            }
        }
        val m = manager(fetcher, info, this)
        m.download()
        runCurrent()
        assertTrue(m.state.value is LocalAsrModelState.Downloading)

        m.cancel()
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)
        // 取消保留 .part 供下次续传。
        assertEquals(2L, File(dir, "a.bin.part").length())

        // 再次 download() 应续传并完成。
        m.download()
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)
        assertArrayEquals(full, File(dir, "a.bin").readBytes())
    }

    @Test
    fun delete_removesInstalledFilesAndParts() = runTest {
        val info = manifest(file("a.bin", 4), file("b.bin", 3))
        File(dir, "a.bin").writeBytes(bytes(4))
        File(dir, "b.bin").writeBytes(bytes(3))
        File(dir, "c.bin.part").writeBytes(bytes(1)) // 无关残留不归本清单管，不应被误删

        val m = manager(FakeFetcher { _, _ -> error("不应下载") }, info, this)
        assertEquals(LocalAsrModelState.Installed(7L), m.state.value)

        m.delete()
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)
        assertFalse(File(dir, "a.bin").exists())
        assertFalse(File(dir, "b.bin").exists())
        assertTrue(File(dir, "c.bin.part").exists())
    }

    @Test
    fun delete_whileDownloading_cancelsAndCleans() = runTest {
        val info = manifest(file("a.bin", 4))
        val gate = CompletableDeferred<Unit>()
        val fetcher = FakeFetcher { _, _ ->
            gate.await()
            response(200, bytes(4))
        }
        val m = manager(fetcher, info, this)
        m.download()
        runCurrent()
        assertTrue(m.state.value is LocalAsrModelState.Downloading)

        m.delete()
        advanceUntilIdle()
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)
        assertFalse(File(dir, "a.bin.part").exists())
        assertFalse(File(dir, "a.bin").exists())
    }

    @Test
    fun refresh_detectsInstalledAfterExternalWrite_andKeepsProgressWhileDownloading() = runTest {
        val info = manifest(file("a.bin", 4))
        val m = manager(FakeFetcher { _, _ -> error("不应下载") }, info, this)
        assertEquals(LocalAsrModelState.NotInstalled, m.state.value)

        File(dir, "a.bin").writeBytes(bytes(4))
        m.refresh()
        assertEquals(LocalAsrModelState.Installed(4L), m.state.value)

        // 下载进行中 refresh() 不能把状态冲回 NotInstalled。
        File(dir, "a.bin").delete()
        val gate = CompletableDeferred<Unit>()
        val slow = manager(
            FakeFetcher { _, _ ->
                gate.await()
                response(200, bytes(4))
            },
            // 用磁盘上不存在的文件名，避免 slow 初始即为 Installed 而让 download() 成为空操作。
            manifest(file("c.bin", 4)),
            this,
        )
        slow.download()
        runCurrent()
        assertTrue(slow.state.value is LocalAsrModelState.Downloading)
        slow.refresh()
        assertTrue(slow.state.value is LocalAsrModelState.Downloading)
        slow.cancel()
        advanceUntilIdle()
    }
}
