package com.bilimind.app.pipeline

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 准备任务状态机的回归测试，锁定这次「下载完成但无法上传/解析」的根因：
 * - 任务生命周期属于应用作用域，不随页面释放取消；
 * - 同一任务重复 ensureStarted 不会重复启动；
 * - 失败终态保留（不自动重跑），显式 restart 才会重新开始；
 * - 用户显式 cancel 才进入 Cancelled。
 */
class PrepareTaskManagerTest {

    private fun transcript(): Transcript = Transcript(
        videoId = "BV1test",
        partId = 100L,
        source = TranscriptSource.CLOUD_ASR,
        segments = listOf(
            TranscriptSegment(
                segmentId = "seg_000_0",
                videoId = "BV1test",
                partId = 100L,
                orderIndex = 0,
                startTime = 0L,
                endTime = 1000L,
                text = "你好",
                provider = "deepseek",
                model = "deepseek-asr",
                timestampType = TimestampType.SENTENCE_LEVEL,
            ),
        ),
        language = "zh",
        createdAt = 0L,
    )

    @Test
    fun `ensureStarted 会启动一次并到达 Done，重复调用不重跑`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var starts = 0
        val manager = PrepareTaskManager(
            prepareFlow = { _, _ ->
                starts += 1
                flow {
                    emit(PrepareEvent.Stage(PrepareStage.TRANSCRIBING, 0.5f, "识别中"))
                    emit(PrepareEvent.Done(transcript(), viaSubtitle = false))
                }
            },
            scope = scope,
        )
        manager.ensureStarted("BV1test", 100L)
        manager.ensureStarted("BV1test", 100L)
        delay(10)
        assertEquals(1, starts)
        assertTrue(manager.observe("BV1test", 100L).value is PrepareStatus.Done)
        scope.cancel()
    }

    @Test
    fun `失败后保持 Failed，不自动重试；restart 才重新开始`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var starts = 0
        val manager = PrepareTaskManager(
            prepareFlow = { _, _ ->
                starts += 1
                flow {
                    emit(
                        PrepareEvent.Failed(
                            AppError(ErrorCode.NETWORK, "网络不可用", retryable = true),
                        ),
                    )
                }
            },
            scope = scope,
        )
        val state = manager.observe("BV1test", 100L)
        manager.ensureStarted("BV1test", 100L)
        delay(10)
        assertTrue(state.value is PrepareStatus.Failed)
        manager.ensureStarted("BV1test", 100L)
        delay(10)
        assertEquals(1, starts)
        manager.restart("BV1test", 100L)
        delay(10)
        assertEquals(2, starts)
        scope.cancel()
    }

    @Test
    fun `用户取消进入 Cancelled，进行中的任务被停掉`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = MutableSharedFlow<PrepareEvent>()
        val manager = PrepareTaskManager(
            prepareFlow = { _, _ -> gate },
            scope = scope,
        )
        val state = manager.observe("BV1test", 100L)
        manager.ensureStarted("BV1test", 100L)
        delay(10)
        assertTrue(state.value is PrepareStatus.Running)
        assertTrue(manager.isRunning("BV1test", 100L))
        manager.cancel("BV1test", 100L)
        delay(10)
        assertEquals(PrepareStatus.Cancelled, state.value)
        scope.cancel()
    }

    @Test
    fun `流结束但没有终态时落到 Failed，不停在 Running`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val manager = PrepareTaskManager(
            prepareFlow = { _, _ -> flow { emit(PrepareEvent.Stage(PrepareStage.SUBTITLE, 0.1f, "检查中")) } },
            scope = scope,
        )
        val state = manager.observe("BV1test", 100L)
        manager.ensureStarted("BV1test", 100L)
        delay(10)
        assertTrue(state.value is PrepareStatus.Failed)
        scope.cancel()
    }
}
