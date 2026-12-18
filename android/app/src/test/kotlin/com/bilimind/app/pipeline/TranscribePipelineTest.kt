package com.bilimind.app.pipeline

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.common.repo.AudioExtractor
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.asr.AsrTimedSegment
import com.bilimind.data.asr.AsrTranscription
import com.bilimind.data.asr.DetailedAsrProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TranscribePipeline] 的流式行为测试。
 *
 * 用假实现（不依赖 Mockito / Android 运行时）驱动真实管线，覆盖：
 * 正常多块、UNKNOWN、CHUNK_LEVEL、句级降级、空文本、overlap 去重、提取/切分/识别/保存失败、
 * 空 chunk、未知 provider、非 Detailed 回退、取消透传、未预期异常兜底。
 */
class TranscribePipelineTest {

    // ---------- 正常多块 ----------

    @Test
    fun `正常多块_逐块识别并按全局时间轴落库`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 60_000L, 0),
            chunk("seg_001", 60_000L, 120_000L, 1),
        )
        val provider = FakeDetailedAsrProvider { audioChunk ->
            when (audioChunk.chunkId) {
                "seg_000" -> AppResult.Success(
                    AsrTranscription(
                        text = "第一句第二句",
                        timestampType = TimestampType.SENTENCE_LEVEL,
                        segments = listOf(
                            AsrTimedSegment("第一句", 0L, 2_000L, TimestampType.SENTENCE_LEVEL),
                            AsrTimedSegment("第二句", 2_000L, 5_000L, TimestampType.SENTENCE_LEVEL),
                        ),
                    ),
                )
                "seg_001" -> AppResult.Success(
                    AsrTranscription(
                        text = "第三句第四句",
                        timestampType = TimestampType.SENTENCE_LEVEL,
                        segments = listOf(
                            // 块内相对时间：应加上 chunk.startMs（60_000）。
                            AsrTimedSegment("第三句", 100L, 1_500L, TimestampType.SENTENCE_LEVEL),
                            // 已是绝对时间：不能再加一次 chunk.startMs。
                            AsrTimedSegment("第四句", 62_000L, 63_500L, TimestampType.SENTENCE_LEVEL),
                        ),
                    ),
                )
                else -> AppResult.Failure(AppError(ErrorCode.UNKNOWN, "未预期的 chunkId=${audioChunk.chunkId}"))
            }
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()
        val before = System.currentTimeMillis()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(6, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertStage(stages[3], TranscribeStage.TRANSCRIBING, 0.50f)
        assertStage(stages[4], TranscribeStage.TRANSCRIBING, 0.90f)
        assertStage(stages[5], TranscribeStage.SAVING, 0.95f)
        assertTrue(events.last() is TranscribeEvent.Done)

        val transcript = successOutcome(events).transcript
        assertEquals("BV1test", transcript.videoId)
        assertEquals(7L, transcript.partId)
        assertEquals(TranscriptSource.LOCAL_ASR, transcript.source)
        assertEquals("zh", transcript.language)
        assertTrue(transcript.createdAt >= before && transcript.createdAt <= System.currentTimeMillis())
        assertEquals(4, transcript.segments.size)

        val s0 = transcript.segments[0]
        assertSegment(s0, 0, "第一句", 0L, 2_000L, TimestampType.SENTENCE_LEVEL)
        assertEquals("sensevoice_local", s0.provider)
        assertEquals("sensevoice-small", s0.model)
        assertSegment(transcript.segments[1], 1, "第二句", 2_000L, 5_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[2], 2, "第三句", 60_100L, 61_500L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[3], 3, "第四句", 62_000L, 63_500L, TimestampType.SENTENCE_LEVEL)

        assertEquals(1, repository.saveCalls)
        assertEquals(transcript, repository.savedTranscript)
        assertEquals(1, extractor.extractCalls)
        assertEquals(1, extractor.splitCalls)
        assertEquals("/tmp/out/audio_16k.wav", extractor.lastAudioPath)
        assertEquals(60_000L, extractor.lastSplitChunkTargetMs)
        assertEquals(0L, extractor.lastSplitOverlapMs)
        assertEquals(listOf("seg_000", "seg_001"), provider.recognizedChunks.map { it.chunkId })
        assertEquals(0, provider.transcribeCalls)
    }

    // ---------- 时间戳可信度 ----------

    @Test
    fun `UNKNOWN段即使上游给了时间也保持null`() {
        val chunks = listOf(chunk("seg_000", 0L, 30_000L, 0))
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(
                AsrTranscription(
                    text = "不知道时间",
                    timestampType = TimestampType.UNKNOWN,
                    segments = listOf(AsrTimedSegment("不知道时间", 1_000L, 5_000L, TimestampType.UNKNOWN)),
                ),
            )
        }
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { provider },
            transcribeRequest(provider.id),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(1, transcript.segments.size)
        assertSegment(transcript.segments[0], 0, "不知道时间", null, null, TimestampType.UNKNOWN)
        assertEquals(1, repository.saveCalls)
    }

    @Test
    fun `CHUNK_LEVEL使用块边界且云端provider落CLOUD_ASR`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 60_000L, 0),
            chunk("seg_001", 60_000L, 120_000L, 1),
        )
        val provider = FakeDetailedAsrProvider(id = TranscribePipeline.PROVIDER_ID_DEEPSEEK) { audioChunk ->
            val text = "块${audioChunk.orderIndex}"
            AppResult.Success(
                AsrTranscription(
                    text = text,
                    timestampType = TimestampType.CHUNK_LEVEL,
                    segments = listOf(AsrTimedSegment(text, audioChunk.startMs, audioChunk.endMs, TimestampType.CHUNK_LEVEL)),
                ),
            )
        }
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { provider },
            transcribeRequest("deepseek"),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(TranscriptSource.CLOUD_ASR, transcript.source)
        assertEquals(2, transcript.segments.size)
        val s0 = transcript.segments[0]
        assertSegment(s0, 0, "块0", 0L, 60_000L, TimestampType.CHUNK_LEVEL)
        assertEquals("deepseek", s0.provider)
        assertEquals("deepseek-asr", s0.model)
        assertSegment(transcript.segments[1], 1, "块1", 60_000L, 120_000L, TimestampType.CHUNK_LEVEL)
    }

    @Test
    fun `句级缺时间降级块级_越界时间降UNKNOWN_绝不用块边界冒充句级`() {
        val chunks = listOf(chunk("seg_000", 60_000L, 120_000L, 0))
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(
                AsrTranscription(
                    text = "混合",
                    timestampType = TimestampType.SENTENCE_LEVEL,
                    segments = listOf(
                        AsrTimedSegment("缺时间", null, null, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("越界", 500_000L, 501_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("负值", -10L, 1_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("相对", 500L, 2_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("绝对", 62_000L, 63_500L, TimestampType.SENTENCE_LEVEL),
                    ),
                ),
            )
        }
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { provider },
            transcribeRequest(provider.id),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(5, transcript.segments.size)
        assertSegment(transcript.segments[0], 0, "缺时间", 60_000L, 120_000L, TimestampType.CHUNK_LEVEL)
        assertSegment(transcript.segments[1], 1, "越界", null, null, TimestampType.UNKNOWN)
        assertSegment(transcript.segments[2], 2, "负值", null, null, TimestampType.UNKNOWN)
        assertSegment(transcript.segments[3], 3, "相对", 60_500L, 62_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[4], 4, "绝对", 62_000L, 63_500L, TimestampType.SENTENCE_LEVEL)
    }

    @Test
    fun `空文本段被丢弃_orderIndex连续且segmentId稳定`() {
        val chunks = listOf(chunk("seg_000", 0L, 30_000L, 0))
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(
                AsrTranscription(
                    text = "有效一有效二",
                    timestampType = TimestampType.SENTENCE_LEVEL,
                    segments = listOf(
                        AsrTimedSegment("   ", 0L, 1_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("  有效一  ", 1_000L, 2_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("", 2_000L, 3_000L, TimestampType.UNKNOWN),
                        AsrTimedSegment("有效二", 2_500L, 4_000L, TimestampType.SENTENCE_LEVEL),
                    ),
                ),
            )
        }
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { provider },
            transcribeRequest(provider.id),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(2, transcript.segments.size)
        assertSegment(transcript.segments[0], 0, "有效一", 1_000L, 2_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[1], 1, "有效二", 2_500L, 4_000L, TimestampType.SENTENCE_LEVEL)
    }

    // ---------- overlap 去重 ----------

    @Test
    fun `overlap重叠区短段丢弃_跨出重叠区与边界后保留`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 60_000L, 0),
            chunk("seg_001", 58_000L, 118_000L, 1),
        )
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { overlapTestProvider() },
            transcribeRequest("sensevoice_local", overlapMs = 2_000L),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(
            listOf("前块句一", "前块句二", "跨出句", "边界后句", "无时间句"),
            transcript.segments.map { it.text },
        )
        assertSegment(transcript.segments[0], 0, "前块句一", 0L, 1_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[1], 1, "前块句二", 58_000L, 59_500L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[2], 2, "跨出句", 59_500L, 62_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[3], 3, "边界后句", 60_000L, 61_000L, TimestampType.SENTENCE_LEVEL)
        assertSegment(transcript.segments[4], 4, "无时间句", null, null, TimestampType.UNKNOWN)
    }

    @Test
    fun `overlap为0时不丢弃任何段`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 60_000L, 0),
            chunk("seg_001", 58_000L, 118_000L, 1),
        )
        val repository = FakeTranscriptRepository()
        val events = collectEvents(
            pipelineWith(FakeAudioExtractor(splitResult = AppResult.Success(chunks)), repository) { overlapTestProvider() },
            transcribeRequest("sensevoice_local", overlapMs = 0L),
        )

        val transcript = successOutcome(events).transcript
        assertEquals(listOf("前块句一", "前块句二", "重复句", "跨出句", "边界后句", "无时间句"), transcript.segments.map { it.text })
    }

    // ---------- 提取 / 切分失败 ----------

    @Test
    fun `音频提取失败时返回Failed且不切分不识别不落库`() {
        val error = AppError(ErrorCode.AUDIO_EXTRACT_FAILED, "音频提取失败，请重试", detail = "extract failed", retryable = true)
        val extractor = FakeAudioExtractor(
            extractResult = AppResult.Failure(error),
            splitResult = AppResult.Success(emptyList()),
        )
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        assertEquals(1, stagesOf(events).size)
        assertStage(stagesOf(events)[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertEquals(error, failureOf(events).error)
        assertEquals(1, extractor.extractCalls)
        assertEquals(0, extractor.splitCalls)
        assertEquals(0, provider.recognizedChunks.size)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
        assertTrue(events.last() is TranscribeEvent.Failed)
    }

    @Test
    fun `音频切分失败时返回Failed且不识别不落库`() {
        val error = AppError(ErrorCode.AUDIO_EXTRACT_FAILED, "音频切分失败，请重试", detail = "split failed", retryable = false)
        val extractor = FakeAudioExtractor(
            extractResult = AppResult.Success("/tmp/out/audio_16k.wav"),
            splitResult = AppResult.Failure(error),
        )
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(2, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertEquals(error, failureOf(events).error)
        assertEquals(1, extractor.splitCalls)
        assertEquals(0, provider.recognizedChunks.size)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    @Test
    fun `空chunk列表返回Failed且不落库不发Done`() {
        val extractor = FakeAudioExtractor(
            extractResult = AppResult.Success("/tmp/out/audio_16k.wav"),
            splitResult = AppResult.Success(emptyList()),
        )
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(2, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertTrue(stages.none { it.stage == TranscribeStage.SAVING })
        val failed = failureOf(events)
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, failed.error.code)
        assertTrue(failed.error.message.isNotBlank())
        assertEquals(0, provider.recognizedChunks.size)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    // ---------- ASR / 保存失败 ----------

    @Test
    fun `ASR识别失败立即Failed且不识别后续块`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 30_000L, 0),
            chunk("seg_001", 30_000L, 60_000L, 1),
        )
        val error = AppError(ErrorCode.ASR_TIMEOUT, "识别超时，请重试", retryable = true)
        val provider = FakeDetailedAsrProvider { audioChunk ->
            if (audioChunk.chunkId == "seg_000") {
                AppResult.Failure(error)
            } else {
                AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
            }
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(3, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertEquals(error, failureOf(events).error)
        assertEquals(listOf("seg_000"), provider.recognizedChunks.map { it.chunkId })
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    @Test
    fun `保存失败时返回仓库错误且不发Done`() {
        val chunks = listOf(chunk("seg_000", 0L, 20_000L, 0))
        val saveError = AppError(ErrorCode.DB_WRITE_FAILED, "保存转写失败，请重试", retryable = true)
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(
                AsrTranscription(
                    text = "保存失败测试",
                    timestampType = TimestampType.SENTENCE_LEVEL,
                    segments = listOf(AsrTimedSegment("保存失败测试", 0L, 1_000L, TimestampType.SENTENCE_LEVEL)),
                ),
            )
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository(saveResult = AppResult.Failure(saveError))

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(5, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertStage(stages[3], TranscribeStage.TRANSCRIBING, 0.90f)
        assertStage(stages[4], TranscribeStage.SAVING, 0.95f)
        assertEquals(saveError, failureOf(events).error)
        assertEquals(1, repository.saveCalls)
        assertNull(repository.savedTranscript)
        assertTrue(events.none { it is TranscribeEvent.Done })
        assertTrue(events.last() is TranscribeEvent.Failed)
    }

    @Test
    fun `所有块都没有有效文本时不落库不发SAVING`() {
        val chunks = listOf(chunk("seg_000", 0L, 30_000L, 0))
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("   ", TimestampType.UNKNOWN, emptyList()))
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(4, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertStage(stages[3], TranscribeStage.TRANSCRIBING, 0.90f)
        assertTrue(stages.none { it.stage == TranscribeStage.SAVING })
        val failed = failureOf(events)
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertTrue(failed.error.message.contains("没有识别到有效语音内容"))
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    // ---------- 取消与兜底 ----------

    @Test
    fun `提取阶段取消异常透传_不包装成Failed`() {
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val extractor = FakeAudioExtractor(extractThrowable = CancellationException("用户取消转写"))
        val repository = FakeTranscriptRepository()
        val emitted = mutableListOf<TranscribeEvent>()
        var cancelled = false

        try {
            runBlocking {
                pipelineWith(extractor, repository) { provider }
                    .transcribe(transcribeRequest(provider.id))
                    .collect { event -> emitted.add(event) }
            }
        } catch (e: CancellationException) {
            cancelled = true
            assertEquals("用户取消转写", e.message)
        }

        assertTrue("取消异常必须原样透传，不能包装成 Failed", cancelled)
        assertTrue("取消时不得发 Failed", emitted.none { it is TranscribeEvent.Failed })
        assertTrue("取消时不得发 Done", emitted.none { it is TranscribeEvent.Done })
        assertEquals(1, extractor.extractCalls)
        assertEquals(0, provider.recognizedChunks.size)
        assertEquals(0, repository.saveCalls)
    }

    @Test
    fun `识别阶段取消异常透传_不包装成Failed`() {
        val chunks = listOf(chunk("seg_000", 0L, 30_000L, 0))
        val provider = FakeDetailedAsrProvider { _ -> throw CancellationException("用户取消识别") }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()
        val emitted = mutableListOf<TranscribeEvent>()
        var cancelled = false

        try {
            runBlocking {
                pipelineWith(extractor, repository) { provider }
                    .transcribe(transcribeRequest(provider.id))
                    .collect { event -> emitted.add(event) }
            }
        } catch (e: CancellationException) {
            cancelled = true
            assertEquals("用户取消识别", e.message)
        }

        assertTrue("取消异常必须原样透传，不能包装成 Failed", cancelled)
        assertTrue("取消时不得发 Failed", emitted.none { it is TranscribeEvent.Failed })
        assertTrue("取消时不得发 Done", emitted.none { it is TranscribeEvent.Done })
        assertEquals(0, repository.saveCalls)
    }

    @Test
    fun `未预期异常被兜底为Failed且保留cause`() {
        val extractor = FakeAudioExtractor(extractThrowable = IllegalStateException("boom"))
        val provider = FakeDetailedAsrProvider { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        val failed = failureOf(events)
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertTrue(failed.error.retryable)
        assertTrue(failed.error.cause is IllegalStateException)
        assertTrue(failed.error.detail.orEmpty().contains("IllegalStateException"))
        assertEquals(1, extractor.extractCalls)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
        assertTrue(events.last() is TranscribeEvent.Failed)
    }

    // ---------- provider 装配 ----------

    @Test
    fun `provider工厂返回的id与请求不一致时Failed且不开始提取`() {
        val provider = FakeDetailedAsrProvider(id = TranscribePipeline.PROVIDER_ID_SENSEVOICE_LOCAL) { _ ->
            AppResult.Success(AsrTranscription("不应出现", TimestampType.UNKNOWN, emptyList()))
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(listOf(chunk("seg_000", 0L, 30_000L, 0))))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(
            pipelineWith(extractor, repository) { _ -> provider },
            transcribeRequest("local_typo"),
        )

        assertStagesMonotonic(events)
        assertEquals(1, stagesOf(events).size)
        assertStage(stagesOf(events)[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        val failed = failureOf(events)
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, failed.error.code)
        assertEquals(0, extractor.extractCalls)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    @Test
    fun `provider工厂抛异常时兜底为Failed且保留cause`() {
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(listOf(chunk("seg_000", 0L, 30_000L, 0))))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(
            pipelineWith(extractor, repository) { _ -> throw IllegalStateException("密钥读取失败") },
            transcribeRequest("sensevoice_local"),
        )

        val failed = failureOf(events)
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertTrue(failed.error.retryable)
        assertTrue(failed.error.cause is IllegalStateException)
        assertEquals(1, stagesOf(events).size)
        assertEquals(0, extractor.extractCalls)
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    // ---------- 非 Detailed 回退 ----------

    @Test
    fun `非Detailed提供者走transcribe回退_整块文本用块边界且不伪造句级`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 30_000L, 0),
            chunk("seg_001", 30_000L, 60_000L, 1),
        )
        val provider = FakePlainAsrProvider { audioChunk ->
            if (audioChunk.chunkId == "seg_000") {
                listOf(
                    AsrEvent.Progress(0f),
                    AsrEvent.Progress(0.5f),
                    // Text 事件不携带起止时间：SENTENCE_LEVEL 无法恢复，只能降为 CHUNK_LEVEL。
                    AsrEvent.Text("回退一", TimestampType.SENTENCE_LEVEL),
                    AsrEvent.Progress(1f),
                )
            } else {
                listOf(
                    AsrEvent.Progress(0.5f),
                    AsrEvent.Text("回退二", TimestampType.CHUNK_LEVEL),
                    AsrEvent.Progress(1f),
                )
            }
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(8, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertStage(stages[3], TranscribeStage.TRANSCRIBING, 0.30f)
        assertStage(stages[4], TranscribeStage.TRANSCRIBING, 0.50f)
        assertStage(stages[5], TranscribeStage.TRANSCRIBING, 0.70f)
        assertStage(stages[6], TranscribeStage.TRANSCRIBING, 0.90f)
        assertStage(stages[7], TranscribeStage.SAVING, 0.95f)

        val transcript = successOutcome(events).transcript
        assertEquals(TranscriptSource.CLOUD_ASR, transcript.source)
        assertEquals(2, transcript.segments.size)
        val s0 = transcript.segments[0]
        assertSegment(s0, 0, "回退一", 0L, 30_000L, TimestampType.CHUNK_LEVEL)
        assertEquals("plain_cloud", s0.provider)
        assertEquals("plain_cloud", s0.model)
        assertSegment(transcript.segments[1], 1, "回退二", 30_000L, 60_000L, TimestampType.CHUNK_LEVEL)
        assertEquals(listOf("seg_000", "seg_001"), provider.transcribedChunks.map { it.chunkId })
    }

    @Test
    fun `非Detailed的Error事件立即Failed且不再处理后续块`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 30_000L, 0),
            chunk("seg_001", 30_000L, 60_000L, 1),
        )
        val timeoutError = AppError(ErrorCode.PROVIDER_TIMEOUT, "识别服务超时，请重试", retryable = true)
        val provider = FakePlainAsrProvider { audioChunk ->
            if (audioChunk.chunkId == "seg_000") {
                listOf(AsrEvent.Progress(0.2f), AsrEvent.Error(timeoutError))
            } else {
                listOf(AsrEvent.Text("不应出现", TimestampType.CHUNK_LEVEL))
            }
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        assertStagesMonotonic(events)
        val stages = stagesOf(events)
        assertEquals(4, stages.size)
        assertStage(stages[0], TranscribeStage.EXTRACTING_AUDIO, 0f)
        assertStage(stages[1], TranscribeStage.SPLITTING_AUDIO, 0.05f)
        assertStage(stages[2], TranscribeStage.TRANSCRIBING, 0.10f)
        assertStage(stages[3], TranscribeStage.TRANSCRIBING, 0.18f)
        assertEquals(timeoutError, failureOf(events).error)
        assertEquals(listOf("seg_000"), provider.transcribedChunks.map { it.chunkId })
        assertEquals(0, repository.saveCalls)
        assertTrue(events.none { it is TranscribeEvent.Done })
    }

    // ---------- 边界：Detailed 空 segments / 乱序 chunks ----------

    @Test
    fun `Detailed的segments为空但text非空时补一段_类型按原类型降级`() {
        val chunks = listOf(
            chunk("seg_000", 0L, 20_000L, 0),
            chunk("seg_001", 20_000L, 40_000L, 1),
        )
        val provider = FakeDetailedAsrProvider { audioChunk ->
            if (audioChunk.chunkId == "seg_000") {
                AppResult.Success(AsrTranscription("全文一", TimestampType.CHUNK_LEVEL, emptyList()))
            } else {
                AppResult.Success(AsrTranscription("全文二", TimestampType.UNKNOWN, emptyList()))
            }
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        val transcript = successOutcome(events).transcript
        assertEquals(2, transcript.segments.size)
        assertSegment(transcript.segments[0], 0, "全文一", 0L, 20_000L, TimestampType.CHUNK_LEVEL)
        assertSegment(transcript.segments[1], 1, "全文二", null, null, TimestampType.UNKNOWN)
        assertEquals(TranscriptSource.LOCAL_ASR, transcript.source)
    }

    @Test
    fun `乱序chunks按orderIndex排序后识别与组装`() {
        val chunks = listOf(
            chunk("seg_001", 30_000L, 60_000L, 1),
            chunk("seg_000", 0L, 30_000L, 0),
        )
        val provider = FakeDetailedAsrProvider { audioChunk ->
            val text = "块${audioChunk.orderIndex}"
            AppResult.Success(
                AsrTranscription(
                    text = text,
                    timestampType = TimestampType.CHUNK_LEVEL,
                    segments = listOf(AsrTimedSegment(text, audioChunk.startMs, audioChunk.endMs, TimestampType.CHUNK_LEVEL)),
                ),
            )
        }
        val extractor = FakeAudioExtractor(splitResult = AppResult.Success(chunks))
        val repository = FakeTranscriptRepository()

        val events = collectEvents(pipelineWith(extractor, repository) { provider }, transcribeRequest(provider.id))

        val transcript = successOutcome(events).transcript
        assertEquals(listOf("seg_000", "seg_001"), provider.recognizedChunks.map { it.chunkId })
        assertEquals(listOf("块0", "块1"), transcript.segments.map { it.text })
        assertSegment(transcript.segments[0], 0, "块0", 0L, 30_000L, TimestampType.CHUNK_LEVEL)
        assertSegment(transcript.segments[1], 1, "块1", 30_000L, 60_000L, TimestampType.CHUNK_LEVEL)
    }

    // ================= 假实现 =================

    private class FakeAudioExtractor(
        private val extractResult: AppResult<String> = AppResult.Success("/tmp/out/audio_16k.wav"),
        private val splitResult: AppResult<List<AudioChunk>> = AppResult.Success(emptyList()),
        private val extractThrowable: Throwable? = null,
    ) : AudioExtractor {
        var extractCalls: Int = 0
        var splitCalls: Int = 0
        var lastAudioPath: String? = null
        var lastSplitChunkTargetMs: Long? = null
        var lastSplitOverlapMs: Long? = null

        override suspend fun extract(videoPath: String, outDir: String): AppResult<String> {
            extractCalls++
            val failure = extractThrowable
            if (failure != null) throw failure
            return extractResult
        }

        override suspend fun split(
            audioPath: String,
            outDir: String,
            chunkTargetMs: Long,
            overlapMs: Long,
        ): AppResult<List<AudioChunk>> {
            splitCalls++
            lastAudioPath = audioPath
            lastSplitChunkTargetMs = chunkTargetMs
            lastSplitOverlapMs = overlapMs
            return splitResult
        }

        override suspend fun durationMs(path: String): AppResult<Long> = AppResult.Success(0L)
    }

    private class FakeDetailedAsrProvider(
        override val id: String = TranscribePipeline.PROVIDER_ID_SENSEVOICE_LOCAL,
        private val handler: suspend (AudioChunk) -> AppResult<AsrTranscription>,
    ) : DetailedAsrProvider {
        override val displayName: String get() = "Fake Detailed ASR"
        val recognizedChunks: MutableList<AudioChunk> = mutableListOf()
        var transcribeCalls: Int = 0

        override fun isReady(): Flow<Boolean> = flowOf(true)

        override suspend fun prepare(): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun recognize(chunk: AudioChunk): AppResult<AsrTranscription> {
            recognizedChunks.add(chunk)
            return handler(chunk)
        }

        override fun transcribe(chunk: AudioChunk): Flow<AsrEvent> = flow {
            transcribeCalls++
            emit(AsrEvent.Error(AppError(ErrorCode.UNKNOWN, "detailed provider 不应调用 transcribe 回退路径")))
        }
    }

    private class FakePlainAsrProvider(
        override val id: String = "plain_cloud",
        private val eventsFor: (AudioChunk) -> List<AsrEvent>,
    ) : AsrProvider {
        override val displayName: String get() = "Fake Plain ASR"
        val transcribedChunks: MutableList<AudioChunk> = mutableListOf()

        override fun isReady(): Flow<Boolean> = flowOf(true)

        override suspend fun prepare(): AppResult<Unit> = AppResult.Success(Unit)

        override fun transcribe(chunk: AudioChunk): Flow<AsrEvent> = flow {
            transcribedChunks.add(chunk)
            for (event in eventsFor(chunk)) {
                emit(event)
            }
        }
    }

    private class FakeTranscriptRepository(
        private val saveResult: AppResult<Unit> = AppResult.Success(Unit),
    ) : TranscriptRepository {
        var saveCalls: Int = 0
        var savedTranscript: Transcript? = null

        override suspend fun getTranscript(bvid: String, cid: Long): Transcript? = null

        override fun observeTranscript(bvid: String, cid: Long): Flow<Transcript?> = flowOf<Transcript?>(null)

        override suspend fun saveTranscript(transcript: Transcript): AppResult<Unit> {
            saveCalls++
            val result = saveResult
            if (result is AppResult.Failure) return result
            savedTranscript = transcript
            return AppResult.Success(Unit)
        }

        override suspend fun deleteTranscript(bvid: String, cid: Long): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun searchSegments(bvid: String, keyword: String, limit: Int): List<TranscriptSegment> = emptyList()
    }

    // ================= 测试辅助 =================

    private fun pipelineWith(
        extractor: AudioExtractor,
        repository: TranscriptRepository,
        factory: suspend (String) -> AsrProvider,
    ): TranscribePipeline = TranscribePipeline(
        extractor = extractor,
        asrProviderFactory = factory,
        transcriptRepository = repository,
    )

    private fun transcribeRequest(
        asrProviderId: String,
        overlapMs: Long = 0L,
        language: String? = "zh",
    ): TranscribeRequest = TranscribeRequest(
        bvid = "BV1test",
        partId = 7L,
        videoPath = "/tmp/video.m4s",
        outDir = "/tmp/out",
        asrProviderId = asrProviderId,
        chunkTargetMs = 60_000L,
        overlapMs = overlapMs,
        language = language,
    )

    private fun chunk(
        chunkId: String,
        startMs: Long,
        endMs: Long,
        orderIndex: Int,
    ): AudioChunk = AudioChunk(
        chunkId = chunkId,
        filePath = "/tmp/out/$chunkId.wav",
        startMs = startMs,
        endMs = endMs,
        orderIndex = orderIndex,
        sampleRate = 16_000,
    )

    private fun overlapTestProvider(): FakeDetailedAsrProvider = FakeDetailedAsrProvider { audioChunk ->
        when (audioChunk.chunkId) {
            "seg_000" -> AppResult.Success(
                AsrTranscription(
                    text = "前块",
                    timestampType = TimestampType.SENTENCE_LEVEL,
                    segments = listOf(
                        AsrTimedSegment("前块句一", 0L, 1_000L, TimestampType.SENTENCE_LEVEL),
                        AsrTimedSegment("前块句二", 58_000L, 59_500L, TimestampType.SENTENCE_LEVEL),
                    ),
                ),
            )
            "seg_001" -> AppResult.Success(
                AsrTranscription(
                    text = "后块",
                    timestampType = TimestampType.SENTENCE_LEVEL,
                    segments = listOf(
                        // 与上一块重叠：start 58_000 < prev.end 60_000 且 duration 1500 <= overlap 2000 → 丢弃。
                        AsrTimedSegment("重复句", 58_000L, 59_500L, TimestampType.SENTENCE_LEVEL),
                        // 跨出重叠区：duration 2500 > 2000 → 保留。
                        AsrTimedSegment("跨出句", 59_500L, 62_000L, TimestampType.SENTENCE_LEVEL),
                        // 起点恰在上一块结束处：start >= prev.end → 保留。
                        AsrTimedSegment("边界后句", 60_000L, 61_000L, TimestampType.SENTENCE_LEVEL),
                        // UNKNOWN 无法定位重叠区：保留。
                        AsrTimedSegment("无时间句", null, null, TimestampType.UNKNOWN),
                    ),
                ),
            )
            else -> AppResult.Failure(AppError(ErrorCode.UNKNOWN, "未预期的 chunkId=${audioChunk.chunkId}"))
        }
    }

    private fun collectEvents(
        pipeline: TranscribePipeline,
        request: TranscribeRequest,
    ): List<TranscribeEvent> = runBlocking { pipeline.transcribe(request).toList() }

    private fun successOutcome(events: List<TranscribeEvent>): TranscribeEvent.Done {
        val doneEvents = events.filterIsInstance<TranscribeEvent.Done>()
        require(doneEvents.size == 1) { "期望恰好一个 Done 事件，实际：$events" }
        return doneEvents[0]
    }

    private fun failureOf(events: List<TranscribeEvent>): TranscribeEvent.Failed {
        val failedEvents = events.filterIsInstance<TranscribeEvent.Failed>()
        require(failedEvents.size == 1) { "期望恰好一个 Failed 事件，实际：$events" }
        return failedEvents[0]
    }

    private fun stagesOf(events: List<TranscribeEvent>): List<TranscribeEvent.Stage> =
        events.filterIsInstance<TranscribeEvent.Stage>()

    private fun assertStage(
        actual: TranscribeEvent.Stage,
        expectedStage: TranscribeStage,
        expectedFraction: Float,
    ) {
        assertEquals(expectedStage, actual.stage)
        assertEquals(expectedFraction, actual.fraction, FRACTION_DELTA)
    }

    private fun assertStagesMonotonic(events: List<TranscribeEvent>) {
        var lastFraction = -1f
        for (event in events) {
            if (event !is TranscribeEvent.Stage) continue
            assertTrue(
                "fraction 必须在 [0,1] 内，实际 ${event.fraction}",
                event.fraction >= 0f && event.fraction <= 1f,
            )
            assertTrue(
                "fraction 必须单调不减：$lastFraction -> ${event.fraction}",
                event.fraction >= lastFraction - FRACTION_DELTA,
            )
            lastFraction = event.fraction
        }
    }

    private fun assertSegment(
        segment: TranscriptSegment,
        orderIndex: Int,
        text: String,
        startTime: Long?,
        endTime: Long?,
        timestampType: TimestampType,
    ) {
        assertEquals(orderIndex, segment.orderIndex)
        assertEquals("BV1test-7-$orderIndex", segment.segmentId)
        assertEquals("BV1test", segment.videoId)
        assertEquals(7L, segment.partId)
        assertEquals(text, segment.text)
        assertEquals(startTime, segment.startTime)
        assertEquals(endTime, segment.endTime)
        assertEquals(timestampType, segment.timestampType)
    }

    private companion object {
        const val FRACTION_DELTA = 0.0001f
    }
}
