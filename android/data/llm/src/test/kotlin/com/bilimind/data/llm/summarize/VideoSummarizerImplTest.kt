package com.bilimind.data.llm.summarize

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.AiChatResponse
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.SummaryEvent
import com.bilimind.core.common.repo.SummaryStage
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [VideoSummarizerImpl] 的行为测试：事件顺序、单次 / Map-Reduce 分流、流式 Delta 透传、
 * 各种失败与取消路径、SummaryDoc 组装与 sectionsJson 合法性。
 *
 * 全部用 fake AiProvider + Unconfined dispatcher，不需要 Android 运行时，也不需要真实网络。
 */
class VideoSummarizerImplTest {

    private fun summarizer(
        provider: FakeAiProvider,
        clock: () -> Long = { TEST_NOW },
    ): VideoSummarizerImpl = VideoSummarizerImpl(
        provider = provider,
        dispatchers = UnconfinedTestDispatchers,
        clock = clock,
    )

    private fun collectEvents(
        provider: FakeAiProvider,
        transcript: Transcript,
        config: AiProviderConfig = testProviderConfig(),
        partIds: List<Long> = listOf(TEST_PART_ID),
        video: VideoInfo = testVideo(),
        clock: () -> Long = { TEST_NOW },
    ): List<SummaryEvent> = runBlocking {
        summarizer(provider, clock).summarize(video, partIds, transcript, config).toList()
    }

    // ---------- 短文本：单次总结 ----------

    @Test
    fun `短文本单次总结事件序列正确且 Delta 累积等于 Done 的 content`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("## 一句话概括\n"))
            emit(AiStreamEvent.Delta("这是总结。\n## 章节拆解\n- 要点"))
            emit(AiStreamEvent.Done(null, null))
        }
        val transcript = testTranscript(
            listOf(
                testSegment(0, "大家好，今天我们聊聊 RAG。", startTime = 5_000L, timestampType = TimestampType.SENTENCE_LEVEL),
                testSegment(1, "它分为检索和生成两步。", startTime = 30_000L, timestampType = TimestampType.SENTENCE_LEVEL),
            ),
        )

        val events = collectEvents(provider, transcript)

        assertEquals(9, events.size)
        assertEquals(SummaryEvent.Stage(SummaryStage.ESTIMATING_TOKENS, 0f), events[0])
        assertEquals(SummaryEvent.Stage(SummaryStage.ESTIMATING_TOKENS, 1f), events[1])
        assertEquals(SummaryEvent.Stage(SummaryStage.CHUNK_SUMMARIZING, 0f), events[2])
        assertEquals(SummaryEvent.Delta("## 一句话概括\n"), events[3])
        assertEquals(SummaryEvent.Delta("这是总结。\n## 章节拆解\n- 要点"), events[4])
        assertEquals(SummaryEvent.Stage(SummaryStage.CHUNK_SUMMARIZING, 1f), events[5])
        assertEquals(SummaryEvent.Stage(SummaryStage.FINALIZING, 0f), events[6])
        assertEquals(SummaryEvent.Stage(SummaryStage.FINALIZING, 1f), events[7])

        val done = events.last() as SummaryEvent.Done
        val doc = done.doc
        assertEquals(TEST_BVID, doc.videoId)
        assertEquals(listOf(TEST_PART_ID), doc.partIds)
        assertEquals("DeepSeek 测试", doc.modelLabel)
        assertEquals("## 一句话概括\n这是总结。\n## 章节拆解\n- 要点", doc.content)
        assertEquals(TEST_NOW, doc.createdAt)
        assertEquals("v1", doc.promptVersion)
        assertEquals(TranscriptSource.BILIBILI_SUBTITLE, doc.transcriptSource)

        // Delta 逐条累积必须等于最终正文：UI 流式显示与落库内容不能不一致
        val streamed = events.filterIsInstance<SummaryEvent.Delta>().joinToString("") { it.text }
        assertEquals(doc.content, streamed)

        // sectionsJson 必须是合法 JSON 数组，UI 直接解析
        val sections = Json.decodeFromString(ListSerializer(SummarySection.serializer()), doc.sectionsJson)
        assertEquals(listOf("一句话概括", "章节拆解"), sections.map { it.title })
        assertEquals("这是总结。", sections[0].content)
        assertEquals("- 要点", sections[1].content)

        // 短文本只走一次流式调用，不触发分块 chat
        assertEquals(1, provider.streamRequests.size)
        assertTrue(provider.chatRequests.isEmpty())
        val request = provider.streamRequests.single()
        assertTrue(request.stream)
        assertEquals("deepseek-chat", request.modelId)
        assertEquals(0.3, request.temperature, 1e-9)
        assertEquals(2048, request.maxOutputTokens)
        // role 映射：system 提示词在前，用户内容在后
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), request.messages.map { it.role })
        assertEquals(SummaryPrompts.SUMMARY_SYSTEM, request.messages[0].content)
        val userPrompt = request.messages[1].content
        assertTrue(userPrompt.contains("[00:00:05] 大家好，今天我们聊聊 RAG。"))
        assertTrue(userPrompt.contains("[00:00:30] 它分为检索和生成两步。"))
        assertTrue("提示词应带视频元信息", userPrompt.contains("三分钟讲清楚 RAG 是什么"))
    }

    @Test
    fun `模型未输出二级标题时 sectionsJson 仍是合法 JSON 且兜底为一节总结`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("模型没有按标题输出，只给了一段话。"))
            emit(AiStreamEvent.Done(null, null))
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "视频里讲了 RAG。"))))

        val doc = (events.last() as SummaryEvent.Done).doc
        assertEquals("模型没有按标题输出，只给了一段话。", doc.content)
        val sections = Json.decodeFromString(ListSerializer(SummarySection.serializer()), doc.sectionsJson)
        assertEquals(1, sections.size)
        assertEquals("总结", sections[0].title)
        assertEquals("模型没有按标题输出，只给了一段话。", sections[0].content)
    }

    // ---------- 长文本：Map-Reduce ----------

    @Test
    fun `长文本按段边界切块分块总结后归并 进度单调且分块阶段不产生 Delta`() {
        val provider = FakeAiProvider()
        // 每块摘要用递增内容，便于断言归并提示词确实带上了全部 3 段笔记
        var chatCalls = 0
        provider.chatHandler = { _ ->
            chatCalls += 1
            AppResult.Success(
                AiChatResponse(text = "第${chatCalls}段要点\n- 内容", promptTokens = null, completionTokens = null),
            )
        }
        provider.streamScript = {
            emit(AiStreamEvent.Delta("## 一句话概括\n"))
            emit(AiStreamEvent.Delta("合并后的总结"))
            emit(AiStreamEvent.Done(null, null))
        }
        // 12 段 × 150 字 = 1800 字；maxContextTokens=2048 时单次预算仅 1228 token，必然走 Map-Reduce。
        // 每块上限 maxChunkChars=767 → 每块 5 / 5 / 2 段，块 2、3 各带 1 段重叠。
        val segments = (0 until 12).map { index -> testSegment(index, "第${index}段内容".padEnd(150, '字')) }
        val config = testProviderConfig(maxContextTokens = 2048)

        val events = collectEvents(provider, testTranscript(segments), config = config)

        // CHUNK 进度：0 → 1/3 → 2/3 → 1，单调递增且最终到 1.0
        val chunkStages = events.filterIsInstance<SummaryEvent.Stage>().filter { it.stage == SummaryStage.CHUNK_SUMMARIZING }
        assertEquals(listOf(0f, 1f / 3f, 2f / 3f, 1f), chunkStages.map { it.fraction })
        assertEquals(1.0f, chunkStages.last().fraction, 0f)

        // 分块笔记阶段模型输出绝不能被当作 Delta 暴露给 UI；首个 Delta 出现在 REDUCING 开始之后
        val reducingStart = events.indexOfFirst {
            it is SummaryEvent.Stage && it.stage == SummaryStage.REDUCING && it.fraction == 0f
        }
        assertTrue("必须有 REDUCING 阶段", reducingStart >= 0)
        val firstDelta = events.indexOfFirst { it is SummaryEvent.Delta }
        assertTrue("首个 Delta 必须在归并阶段之后", firstDelta > reducingStart)
        assertTrue("分块阶段不能有 Delta", events.take(reducingStart).none { it is SummaryEvent.Delta })

        // 3 次非流式分块调用，每次都是 [SYSTEM, USER] 且原始转写只出现在 USER 里
        assertEquals(3, provider.chatRequests.size)
        assertTrue("分块摘要用非流式 chat，避免把中间稿暴露成 Delta", provider.chatRequests.all { !it.stream })
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), provider.chatRequests[0].messages.map { it.role })
        assertEquals(SummaryPrompts.CHUNK_SYSTEM, provider.chatRequests[0].messages[0].content)
        assertEquals("deepseek-chat", provider.chatRequests[0].modelId)

        val firstPrompt = provider.chatRequests[0].messages[1].content
        assertTrue(firstPrompt.contains("第 1 / 3 块"))
        assertFalse("第一块没有重叠", firstPrompt.contains("【重叠片段"))
        assertTrue(firstPrompt.contains("第0段内容"))

        val secondPrompt = provider.chatRequests[1].messages[1].content
        assertTrue(secondPrompt.contains("第 2 / 3 块"))
        assertTrue("第二块应带上一块末尾的重叠片段", secondPrompt.contains("【重叠片段（仅衔接，不要重复总结）】"))
        assertTrue("重叠片段来自上一块最后一段", secondPrompt.contains("第4段内容"))
        assertFalse("第二块正文从第5段开始，不能重复第0段", secondPrompt.contains("第0段内容"))

        val thirdPrompt = provider.chatRequests[2].messages[1].content
        assertTrue(thirdPrompt.contains("第 3 / 3 块"))
        assertTrue(thirdPrompt.contains("第11段内容"))
        assertFalse(thirdPrompt.contains("第5段内容"))

        // 归并阶段：唯一一次流式调用，USER 提示词带 3 段笔记
        assertEquals(1, provider.streamRequests.size)
        val finalRequest = provider.streamRequests.single()
        assertTrue(finalRequest.stream)
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), finalRequest.messages.map { it.role })
        assertEquals(SummaryPrompts.SUMMARY_SYSTEM, finalRequest.messages[0].content)
        val reducePrompt = finalRequest.messages[1].content
        assertTrue(reducePrompt.contains("【第 1 段笔记】\n第1段要点\n- 内容"))
        assertTrue(reducePrompt.contains("【第 2 段笔记】\n第2段要点\n- 内容"))
        assertTrue(reducePrompt.contains("【第 3 段笔记】\n第3段要点\n- 内容"))

        // 最终文档：sectionsJson 合法、Delta 累积等于 content
        val doc = (events.last() as SummaryEvent.Done).doc
        assertEquals("## 一句话概括\n合并后的总结", doc.content)
        val streamed = events.filterIsInstance<SummaryEvent.Delta>().joinToString("") { it.text }
        assertEquals(doc.content, streamed)
        val sections = Json.decodeFromString(ListSerializer(SummarySection.serializer()), doc.sectionsJson)
        assertEquals(1, sections.size)
        assertEquals("一句话概括", sections[0].title)
        assertEquals("合并后的总结", sections[0].content)
        assertEquals(TEST_NOW, doc.createdAt)
    }

    @Test
    fun `分块调用返回 Failure 时立即 Failed 且不再继续后续块与归并`() {
        val provider = FakeAiProvider()
        var chatCalls = 0
        provider.chatHandler = { _ ->
            chatCalls += 1
            if (chatCalls == 2) {
                AppResult.Failure(
                    AppError(
                        code = ErrorCode.PROVIDER_UNSUPPORTED,
                        message = "分块服务不可用",
                        detail = "provider_disabled",
                    ),
                )
            } else {
                AppResult.Success(AiChatResponse(text = "第${chatCalls}段笔记", promptTokens = null, completionTokens = null))
            }
        }
        val segments = (0 until 12).map { index -> testSegment(index, "第${index}段内容".padEnd(150, '字')) }

        val events = collectEvents(provider, testTranscript(segments), config = testProviderConfig(maxContextTokens = 2048))

        assertEquals(2, chatCalls)
        assertTrue("第二块失败后不应再调归并", provider.streamRequests.isEmpty())
        assertTrue(events.none { it is SummaryEvent.Delta })
        assertTrue(events.none { it is SummaryEvent.Done })
        val failed = events.last() as SummaryEvent.Failed
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, failed.error.code)
        assertEquals("分块服务不可用", failed.error.message)
        assertEquals("provider_disabled", failed.error.detail)
    }

    @Test
    fun `分块调用抛 CancellationException 时向上传播且不吞成 Failed`() {
        val provider = FakeAiProvider()
        provider.chatHandler = { throw CancellationException("分块被取消") }
        val segments = (0 until 12).map { index -> testSegment(index, "第${index}段内容".padEnd(150, '字')) }

        val events = mutableListOf<SummaryEvent>()
        try {
            runBlocking {
                summarizer(provider)
                    .summarize(testVideo(), listOf(TEST_PART_ID), testTranscript(segments), testProviderConfig(maxContextTokens = 2048))
                    .collect { events.add(it) }
            }
            fail("取消必须向上传播")
        } catch (e: CancellationException) {
            assertEquals("分块被取消", e.message)
        }
        assertEquals(1, provider.chatRequests.size)
        assertTrue("取消不能伪装成业务失败", events.none { it is SummaryEvent.Failed })
        assertTrue(events.none { it is SummaryEvent.Done })
    }

    @Test
    fun `分块摘要为空时 Failed 并标记可重试`() {
        val provider = FakeAiProvider()
        provider.chatHandler = { AppResult.Success(AiChatResponse(text = "   ", promptTokens = null, completionTokens = null)) }
        val segments = (0 until 12).map { index -> testSegment(index, "第${index}段内容".padEnd(150, '字')) }

        val events = collectEvents(provider, testTranscript(segments), config = testProviderConfig(maxContextTokens = 2048))

        assertEquals(1, provider.chatRequests.size)
        assertTrue(provider.streamRequests.isEmpty())
        val failed = events.last() as SummaryEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("模型返回了空的分块摘要，请重试", failed.error.message)
        assertEquals("empty_chunk_note", failed.error.detail)
        assertTrue(failed.error.retryable)
    }

    // ---------- 流式失败与取消 ----------

    @Test
    fun `流式 Error 事件透传为 Failed 且先前的 Delta 保留`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("部分内容"))
            emit(
                AiStreamEvent.Error(
                    AppError(
                        code = ErrorCode.RATE_LIMITED,
                        message = "请求过于频繁",
                        detail = "429",
                        retryable = true,
                    ),
                ),
            )
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))))

        assertEquals(listOf(SummaryEvent.Delta("部分内容")), events.filterIsInstance<SummaryEvent.Delta>())
        assertTrue(events.none { it is SummaryEvent.Done })
        val failed = events.last() as SummaryEvent.Failed
        assertEquals(ErrorCode.RATE_LIMITED, failed.error.code)
        assertEquals("请求过于频繁", failed.error.message)
        assertEquals("429", failed.error.detail)
        assertTrue(failed.error.retryable)
    }

    @Test
    fun `流式阶段抛普通异常时转为可重试的 Failed 而不崩溃`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("半截"))
            throw IllegalStateException("连接中断")
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))))

        assertEquals(listOf(SummaryEvent.Delta("半截")), events.filterIsInstance<SummaryEvent.Delta>())
        assertTrue(events.none { it is SummaryEvent.Done })
        val failed = events.last() as SummaryEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("生成总结时发生异常，请重试", failed.error.message)
        assertTrue(failed.error.retryable)
        assertTrue(failed.error.detail?.contains("stream_exception") == true)
        assertTrue(failed.error.detail?.contains("连接中断") == true)
    }

    @Test
    fun `流式阶段取消时 CancellationException 传播且不产生 Failed 或 Done`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("半截"))
            throw CancellationException("用户取消")
        }

        val events = mutableListOf<SummaryEvent>()
        try {
            runBlocking {
                summarizer(provider)
                    .summarize(testVideo(), listOf(TEST_PART_ID), testTranscript(listOf(testSegment(0, "短内容"))), testProviderConfig())
                    .collect { events.add(it) }
            }
            fail("取消必须向上传播")
        } catch (e: CancellationException) {
            assertEquals("用户取消", e.message)
        }
        assertTrue(events.any { it is SummaryEvent.Delta })
        assertTrue("取消不能落成 Failed", events.none { it is SummaryEvent.Failed })
        assertTrue(events.none { it is SummaryEvent.Done })
    }

    @Test
    fun `思考过程转发为 SummaryEvent Reasoning 且不进入总结正文`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Reasoning("先思考"))
            emit(AiStreamEvent.Delta("## 一句话概括\n正文"))
            emit(AiStreamEvent.Done(null, null))
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))))

        assertEquals(
            "先思考",
            events.filterIsInstance<SummaryEvent.Reasoning>().joinToString("") { it.text },
        )
        val done = events.last() as SummaryEvent.Done
        assertFalse("思考过程不能进入总结正文", done.doc.content.contains("先思考"))
        assertTrue(done.doc.content.contains("正文"))
    }

    @Test
    fun `只有思考没有总结正文时失败并提示关闭深度思考`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Reasoning("想"))
            emit(AiStreamEvent.Done(null, null))
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))))

        assertTrue(events.any { it is SummaryEvent.Reasoning })
        assertTrue(events.none { it is SummaryEvent.Delta })
        val failed = events.last() as SummaryEvent.Failed
        assertEquals("reasoning_only", failed.error.detail)
        assertEquals("模型只返回了思考过程，没有最终回答，请重试或关闭深度思考", failed.error.message)
    }

    @Test
    fun `模型没有返回任何内容时 Failed 且不产生 Delta`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            // 实现只透传非空 Delta（空白片段照常累积、由收尾的 isBlank 判定兜底），
            // 这里用空串覆盖「一个有效增量都没有」的空回答场景。
            emit(AiStreamEvent.Delta(""))
            emit(AiStreamEvent.Done(null, null))
        }

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))))

        assertTrue("空 Delta 不应透传给 UI", events.none { it is SummaryEvent.Delta })
        assertTrue(events.none { it is SummaryEvent.Done })
        val failed = events.last() as SummaryEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("模型没有返回总结内容，请重试", failed.error.message)
        assertEquals("empty_summary", failed.error.detail)
        assertTrue(failed.error.retryable)
    }

    // ---------- 前置校验与字段兜底 ----------

    @Test
    fun `空转写稿直接 Failed 且不发起任何模型调用`() {
        val provider = FakeAiProvider()

        val events = collectEvents(provider, testTranscript(emptyList()))

        assertEquals(1, events.size)
        val failed = events[0] as SummaryEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("没有可用的转写内容，无法生成总结", failed.error.message)
        assertEquals("empty_transcript", failed.error.detail)
        assertFalse(failed.error.retryable)
        assertTrue(provider.streamRequests.isEmpty())
        assertTrue(provider.chatRequests.isEmpty())
    }

    @Test
    fun `提供方被禁用时直接 Failed 且不发起任何模型调用`() {
        val provider = FakeAiProvider()
        val config = testProviderConfig(disabledReason = "已在设置中停用该提供方")

        val events = collectEvents(provider, testTranscript(listOf(testSegment(0, "短内容"))), config = config)

        assertEquals(1, events.size)
        val failed = events[0] as SummaryEvent.Failed
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, failed.error.code)
        assertEquals("已在设置中停用该提供方", failed.error.message)
        assertEquals("provider_disabled", failed.error.detail)
        assertFalse(failed.error.retryable)
        assertTrue(provider.streamRequests.isEmpty())
        assertTrue(provider.chatRequests.isEmpty())
    }

    @Test
    fun `videoId partIds modelLabel 为空时按转写稿与 modelId 兜底并透传 clock 和来源`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("总结正文"))
            emit(AiStreamEvent.Done(null, null))
        }
        val video = testVideo().copy(bvid = "   ")
        val config = testProviderConfig(modelId = "custom-model", displayName = "")
        val transcript = testTranscript(listOf(testSegment(0, "只有一句")), source = TranscriptSource.LOCAL_ASR)

        val events = collectEvents(provider, transcript, config = config, partIds = emptyList(), video = video, clock = { 999L })

        val doc = (events.last() as SummaryEvent.Done).doc
        assertEquals(TEST_BVID, doc.videoId)
        assertEquals(listOf(TEST_PART_ID), doc.partIds)
        assertEquals("custom-model", doc.modelLabel)
        assertEquals(999L, doc.createdAt)
        assertEquals("v1", doc.promptVersion)
        assertEquals(TranscriptSource.LOCAL_ASR, doc.transcriptSource)
    }

    @Test
    fun `CHUNK_LEVEL 转写不输出任何时间戳且以段号定位`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("## 一句话概括\n总结"))
            emit(AiStreamEvent.Done(null, null))
        }
        val transcript = testTranscript(
            listOf(testSegment(0, "仅有分块时间的片段", startTime = 5_000L, timestampType = TimestampType.CHUNK_LEVEL)),
        )

        collectEvents(provider, transcript)

        val prompt = provider.streamRequests.single().messages[1].content
        assertTrue(prompt.contains("第1段：仅有分块时间的片段"))
        assertFalse("CHUNK_LEVEL 的分块边界时间不能写进提示词", prompt.contains("[00:00:05]"))
        assertTrue(prompt.contains("不要输出任何具体时间"))
        assertFalse("分块时间不是句级时间戳，不能声称时间戳可靠", prompt.contains("时间戳可靠"))
    }
}
