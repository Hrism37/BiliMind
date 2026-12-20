package com.bilimind.data.llm.summarize

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.repo.ChatEvent
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [VideoChatEngineImpl] 的行为测试：引用先于答案、时间戳口径、历史裁剪与 token 预算、
 * 落库契约、检索 / 流式失败与取消路径。
 *
 * 用 fake AiProvider / RagRetriever / ChatRepository + Unconfined dispatcher，不触碰 Android 与网络。
 */
class VideoChatEngineImplTest {

    private fun chatEngine(
        provider: FakeAiProvider,
        rag: FakeRagRetriever = FakeRagRetriever(),
        repo: FakeChatRepository = FakeChatRepository(),
        clock: () -> Long = { TEST_NOW },
    ): VideoChatEngineImpl = VideoChatEngineImpl(
        provider = provider,
        rag = rag,
        chatRepository = repo,
        dispatchers = UnconfinedTestDispatchers,
        clock = clock,
    )

    private fun askEvents(
        engine: VideoChatEngineImpl,
        bvid: String = TEST_BVID,
        sessionId: Long = 7L,
        question: String = "视频里讲了什么？",
        history: List<AiMessage> = emptyList(),
        config: AiProviderConfig = testProviderConfig(),
    ): List<ChatEvent> = runBlocking {
        engine.ask(bvid, sessionId, question, history, config).toList()
    }

    /** 一段能正常出答案的流式剧本。 */
    private fun answeringProvider(): FakeAiProvider = FakeAiProvider().apply {
        streamScript = {
            emit(AiStreamEvent.Delta("回答"))
            emit(AiStreamEvent.Done(null, null))
        }
    }

    // ---------- 事件顺序、请求与落库 ----------

    @Test
    fun `引用先于增量且 Done 带 usage 并落库助手消息与引用`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("RAG "))
            emit(AiStreamEvent.Delta("是检索增强生成。"))
            emit(AiStreamEvent.Done(321, 45))
        }
        val rag = FakeRagRetriever()
        val segments = listOf(
            testRetrievedSegment(
                index = 0,
                text = "RAG 是检索增强生成。",
                startTime = 65_000L,
                endTime = 70_000L,
                timestampType = TimestampType.SENTENCE_LEVEL,
            ),
            testRetrievedSegment(
                index = 1,
                text = "它先检索再生成。",
                startTime = 95_000L,
                endTime = 100_000L,
                timestampType = TimestampType.CHUNK_LEVEL,
            ),
        )
        rag.result = segments
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, rag = rag, repo = repo), question = "  视频里讲了什么？  ")

        assertEquals(4, events.size)
        val citations = events[0] as ChatEvent.Citations
        assertEquals("Citations 必须是答案之前的第一个事件", segments, citations.segments)
        assertEquals(ChatEvent.Delta("RAG "), events[1])
        assertEquals(ChatEvent.Delta("是检索增强生成。"), events[2])
        val done = events[3] as ChatEvent.Done
        assertEquals("RAG 是检索增强生成。", done.fullText)
        assertEquals(321, done.promptTokens)
        assertEquals(45, done.completionTokens)

        // 检索入参：bvid 原样、问题 trim、topK=8
        assertEquals(8, CHAT_TOP_K)
        assertEquals(listOf(RagCall(TEST_BVID, "视频里讲了什么？", CHAT_TOP_K)), rag.calls)

        // 请求结构：system + user，流式，模型参数透传
        val request = provider.streamRequests.single()
        assertTrue("对话必须流式", request.stream)
        assertEquals("deepseek-chat", request.modelId)
        assertEquals(0.3, request.temperature, 1e-9)
        assertEquals(2048, request.maxOutputTokens)
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), request.messages.map { it.role })
        assertEquals(SummaryPrompts.CHAT_SYSTEM, request.messages[0].content)
        val prompt = request.messages[1].content
        assertTrue(prompt.contains("BVID：$TEST_BVID"))
        assertTrue(prompt.contains("[1] [00:01:05] RAG 是检索增强生成。"))
        assertTrue(prompt.contains("[2] [00:01:35] 它先检索再生成。"))
        assertTrue(prompt.contains("【用户问题】\n视频里讲了什么？"))
        assertFalse("用户问题两端的空白必须被去掉", prompt.contains("  视频里讲了什么？  "))

        // 落库：只写助手消息，包含引用 JSON 与模型标签
        val saved = repo.appended.single()
        assertEquals(0L, saved.id)
        assertEquals(7L, saved.sessionId)
        assertEquals(ChatRole.ASSISTANT, saved.role)
        assertEquals("RAG 是检索增强生成。", saved.content)
        assertEquals(TEST_NOW, saved.createdAt)
        assertEquals("DeepSeek 测试", saved.modelLabel)
        val savedCitations = Json.decodeFromString(ListSerializer(ChatCitation.serializer()), saved.citationsJson.orEmpty())
        assertEquals(2, savedCitations.size)
        assertEquals("$TEST_BVID-$TEST_PART_ID-0", savedCitations[0].segmentId)
        assertEquals(65_000L, savedCitations[0].startTime)
        assertEquals(70_000L, savedCitations[0].endTime)
        assertEquals("RAG 是检索增强生成。", savedCitations[0].quote)
        assertEquals(95_000L, savedCitations[1].startTime)
        assertEquals(100_000L, savedCitations[1].endTime)
    }

    // ---------- 时间戳口径 ----------

    @Test
    fun `UNKNOWN 片段即使带 startTime 也不在提示词中出现任何时间格式`() {
        val provider = answeringProvider()
        val rag = FakeRagRetriever()
        rag.result = listOf(
            testRetrievedSegment(
                index = 0,
                text = "不可信时间片段",
                startTime = 12_000L,
                endTime = 15_000L,
                timestampType = TimestampType.UNKNOWN,
            ),
            testRetrievedSegment(index = 1, text = "没有时间的片段"),
        )

        val repo = FakeChatRepository()
        val events = askEvents(chatEngine(provider, rag = rag, repo = repo))

        assertTrue(events.first() is ChatEvent.Citations)
        assertTrue(events.last() is ChatEvent.Done)
        val prompt = provider.streamRequests.single().messages[1].content
        assertTrue(prompt.contains("[1] 不可信时间片段"))
        assertTrue(prompt.contains("[2] 没有时间的片段"))
        assertFalse(
            "UNKNOWN 片段不能带任何时间格式，哪怕 startTime 非空",
            Regex("""\[\d{2}:\d{2}:\d{2}]""").containsMatchIn(prompt),
        )
        assertNull(ChatContextBuilder.timestampMark(rag.result[0]))
        // 落库的 citationsJson 也不能带不可信时间，否则 UI 从引用里照样会显示假时间。
        val saved = Json.decodeFromString(
            ListSerializer(ChatCitation.serializer()),
            repo.appended.single().citationsJson.orEmpty(),
        )
        assertEquals(2, saved.size)
        assertNull("UNKNOWN 片段的 startTime 不得进入 citationsJson", saved[0].startTime)
        assertNull("UNKNOWN 片段的 endTime 不得进入 citationsJson", saved[0].endTime)
        assertNull(saved[1].startTime)
    }

    @Test
    fun `timestampMark 仅对非 UNKNOWN 且有 startTime 的片段给出真实时间`() {
        val sentence = testRetrievedSegment(
            index = 0,
            text = "句级片段",
            startTime = 65_000L,
            endTime = 70_000L,
            timestampType = TimestampType.SENTENCE_LEVEL,
        )
        val chunk = testRetrievedSegment(
            index = 1,
            text = "分块片段",
            startTime = 3_661_000L,
            endTime = 3_700_000L,
            timestampType = TimestampType.CHUNK_LEVEL,
        )
        val chunkWithoutTime = testRetrievedSegment(
            index = 2,
            text = "分块但缺时间",
            startTime = null,
            timestampType = TimestampType.CHUNK_LEVEL,
        )

        // 服务未返回句级时间戳时必须原样使用 CHUNK_LEVEL 的真实时间
        assertEquals("[00:01:05]", ChatContextBuilder.timestampMark(sentence))
        assertEquals("[01:01:01]", ChatContextBuilder.timestampMark(chunk))
        assertNull("没有 startTime 就不能伪造时间", ChatContextBuilder.timestampMark(chunkWithoutTime))
    }

    // ---------- 无检索结果 ----------

    @Test
    fun `无检索结果时仍调用模型并在提示词里说明未检索到片段`() {
        val provider = answeringProvider()
        val rag = FakeRagRetriever()
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, rag = rag, repo = repo))

        assertEquals(3, events.size)
        val citations = events[0] as ChatEvent.Citations
        assertTrue("检索为空也要先发 Citations（空列表）", citations.segments.isEmpty())
        assertEquals(ChatEvent.Delta("回答"), events[1])
        assertEquals(ChatEvent.Done("回答", null, null), events[2])

        // 不直接 Failed：仍给模型一次机会，用明确提示语约束它回答「视频中未提及」，而不是编造
        val request = provider.streamRequests.single()
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), request.messages.map { it.role })
        val prompt = request.messages[1].content
        assertTrue(prompt.contains(CHAT_EMPTY_FRAGMENTS_NOTE))
        assertTrue(prompt.contains("【用户问题】\n视频里讲了什么？"))
        assertFalse("没有片段时不能出现片段编号提示", prompt.contains("下面是从该视频转写稿中检索命中"))

        val saved = repo.appended.single()
        val savedCitations = Json.decodeFromString(ListSerializer(ChatCitation.serializer()), saved.citationsJson.orEmpty())
        assertTrue(savedCitations.isEmpty())
    }

    // ---------- 历史裁剪与 token 预算 ----------

    @Test
    fun `历史超过 12 条时只保留最近 12 条且顺序不变`() {
        val provider = answeringProvider()
        val history = (0 until 14).map { index ->
            AiMessage(
                role = if (index % 2 == 0) ChatRole.USER else ChatRole.ASSISTANT,
                content = "历史消息$index：" + "字".repeat(20),
            )
        }

        val events = askEvents(chatEngine(provider), history = history)

        assertTrue(events.last() is ChatEvent.Done)
        val messages = provider.streamRequests.single().messages
        assertEquals(14, messages.size)
        assertEquals(ChatRole.SYSTEM, messages[0].role)
        assertEquals(history.subList(2, 14), messages.subList(1, 13))
        assertEquals(ChatRole.USER, messages[13].role)
        assertFalse("最旧的第 0 条历史应被截掉", messages.any { it.content == history[0].content })
        assertFalse("最旧的第 1 条历史应被截掉", messages.any { it.content == history[1].content })
    }

    @Test
    fun `历史中的 SYSTEM 与截断后开头的孤立 ASSISTANT 都被丢弃`() {
        val provider = answeringProvider()
        val history = listOf(
            AiMessage(ChatRole.SYSTEM, "调用方的通用助手设定"),
            AiMessage(ChatRole.ASSISTANT, "上次没头没尾的回答"),
            AiMessage(ChatRole.USER, "上次的问题"),
            AiMessage(ChatRole.ASSISTANT, "上次的回答"),
        )

        assertEquals(listOf(history[2], history[3]), ChatContextBuilder.trimHistory(history))

        val events = askEvents(chatEngine(provider), history = history)

        assertTrue(events.last() is ChatEvent.Done)
        val messages = provider.streamRequests.single().messages
        assertEquals(4, messages.size)
        // role 映射：统一 system + 历史（USER/ASSISTANT 原样）+ 本轮 USER
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER), messages.map { it.role })
        assertEquals(SummaryPrompts.CHAT_SYSTEM, messages[0].content)
        assertEquals("上次的问题", messages[1].content)
        assertEquals("上次的回答", messages[2].content)
        assertTrue("历史里的 system 不能混入请求", messages.none { it.content == "调用方的通用助手设定" })
        assertTrue("孤立 assistant 不能保留", messages.none { it.content == "上次没头没尾的回答" })
    }

    @Test
    fun `trimHistory 按 token 预算从旧到新丢弃并处理边界参数`() {
        val history = (0 until 6).map { index ->
            AiMessage(
                role = if (index % 2 == 0) ChatRole.USER else ChatRole.ASSISTANT,
                content = "历史消息$index：" + "字".repeat(30),
            )
        }
        val perMessage = TokenEstimator.estimate(history[0].content) + CHAT_MESSAGE_OVERHEAD_TOKENS

        // 预算刚好放得下最后 2 条：保留 [4, 5]
        assertEquals(
            listOf(history[4], history[5]),
            ChatContextBuilder.trimHistory(history, maxTokens = perMessage * 2),
        )
        // 预算为 0 时全部丢弃
        assertTrue(ChatContextBuilder.trimHistory(history, maxTokens = 0).isEmpty())
        // 条数上限 3 → 最近 3 条是 [3, 4, 5]，首条是 ASSISTANT，连它一起丢掉
        assertEquals(
            listOf(history[4], history[5]),
            ChatContextBuilder.trimHistory(history, maxMessages = 3),
        )
        assertTrue(ChatContextBuilder.trimHistory(emptyList()).isEmpty())
        assertTrue(ChatContextBuilder.trimHistory(history, maxMessages = 0).isEmpty())
    }

    @Test
    fun `上下文预算紧张时丢掉全部历史但片段永远保留`() {
        val segments = listOf(
            testRetrievedSegment(
                index = 0,
                text = "片段甲",
                startTime = 5_000L,
                timestampType = TimestampType.SENTENCE_LEVEL,
            ),
        )
        val history = listOf(
            AiMessage(ChatRole.USER, "历史问题"),
            AiMessage(ChatRole.ASSISTANT, "历史回答"),
        )

        val tight = ChatContextBuilder.buildMessages(
            bvid = TEST_BVID,
            segments = segments,
            history = history,
            question = "问题X",
            contextWindowTokens = 2048,
            maxOutputTokens = 2048,
        )
        assertEquals(2, tight.size)
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), tight.map { it.role })
        assertTrue(tight[1].content.contains("[1] [00:00:05] 片段甲"))
        assertTrue(tight[1].content.contains("【用户问题】\n问题X"))

        val generous = ChatContextBuilder.buildMessages(
            bvid = TEST_BVID,
            segments = segments,
            history = history,
            question = "问题X",
            contextWindowTokens = 32_000,
            maxOutputTokens = 2048,
        )
        assertEquals(4, generous.size)
        assertEquals(
            listOf(ChatRole.SYSTEM, ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER),
            generous.map { it.role },
        )
        assertEquals("历史问题", generous[1].content)
        assertEquals("历史回答", generous[2].content)
    }

    // ---------- 检索失败 ----------

    @Test
    fun `检索抛 AppException 时原样透传错误且不发 Citations 也不请求模型`() {
        val provider = FakeAiProvider()
        val rag = FakeRagRetriever()
        rag.failure = AppException(
            AppError(
                code = ErrorCode.NO_SUBTITLE,
                message = "该视频没有可用字幕",
                detail = "no_subtitle",
                retryable = false,
            ),
        )

        val events = askEvents(chatEngine(provider, rag = rag))

        assertEquals(1, events.size)
        val failed = events[0] as ChatEvent.Failed
        assertEquals(ErrorCode.NO_SUBTITLE, failed.error.code)
        assertEquals("该视频没有可用字幕", failed.error.message)
        assertEquals("no_subtitle", failed.error.detail)
        assertFalse(failed.error.retryable)
        assertTrue("检索失败时不能先发 Citations", events.none { it is ChatEvent.Citations })
        assertTrue(provider.streamRequests.isEmpty())
    }

    @Test
    fun `检索抛普通异常时转为可重试的 Failed 且 detail 含 retrieve_exception`() {
        val provider = FakeAiProvider()
        val rag = FakeRagRetriever()
        rag.failure = IllegalStateException("索引损坏")

        val events = askEvents(chatEngine(provider, rag = rag))

        assertEquals(1, events.size)
        val failed = events[0] as ChatEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("检索视频内容失败，请重试", failed.error.message)
        assertTrue(failed.error.retryable)
        assertTrue(failed.error.detail?.contains("retrieve_exception") == true)
        assertTrue(failed.error.detail?.contains("索引损坏") == true)
        assertTrue(provider.streamRequests.isEmpty())
    }

    // ---------- 流式失败、空回答与取消 ----------

    @Test
    fun `流式 Error 事件透传为 Failed 且不落库`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("部分回答"))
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
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, repo = repo))

        assertEquals(3, events.size)
        assertTrue(events[0] is ChatEvent.Citations)
        assertEquals(ChatEvent.Delta("部分回答"), events[1])
        val failed = events[2] as ChatEvent.Failed
        assertEquals(ErrorCode.RATE_LIMITED, failed.error.code)
        assertEquals("请求过于频繁", failed.error.message)
        assertEquals("429", failed.error.detail)
        assertTrue(failed.error.retryable)
        assertTrue(events.none { it is ChatEvent.Done })
        assertTrue("失败的回答不落库", repo.appended.isEmpty())
    }

    @Test
    fun `思考过程转发为 Reasoning 且不进入回答正文`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Reasoning("先想"))
            emit(AiStreamEvent.Reasoning("再答"))
            emit(AiStreamEvent.Delta("回答"))
            emit(AiStreamEvent.Done(null, null))
        }

        val events = askEvents(chatEngine(provider))

        assertEquals(
            "先想再答",
            events.filterIsInstance<ChatEvent.Reasoning>().joinToString("") { it.text },
        )
        val done = events.last() as ChatEvent.Done
        assertEquals("回答", done.fullText)
    }

    @Test
    fun `只有思考没有正文时失败并提示关闭深度思考`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Reasoning("想"))
            emit(AiStreamEvent.Done(null, null))
        }
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, repo = repo))

        assertTrue(events.any { it is ChatEvent.Reasoning })
        assertTrue(events.none { it is ChatEvent.Delta })
        val failed = events.last() as ChatEvent.Failed
        assertEquals("reasoning_only", failed.error.detail)
        assertEquals("模型只返回了思考过程，没有最终回答，请重试或关闭深度思考", failed.error.message)
        assertTrue(repo.appended.isEmpty())
    }

    @Test
    fun `回答为空时 Failed 且空 Delta 不透传也不落库`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            // 实现只透传非空 Delta；空增量不产生事件，最终由 isBlank 判定为空回答。
            emit(AiStreamEvent.Delta(""))
            emit(AiStreamEvent.Done(null, null))
        }
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, repo = repo))

        assertEquals(2, events.size)
        assertTrue(events[0] is ChatEvent.Citations)
        val failed = events[1] as ChatEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("模型没有返回回答内容，请重试", failed.error.message)
        assertEquals("empty_answer", failed.error.detail)
        assertTrue(failed.error.retryable)
        assertTrue(events.none { it is ChatEvent.Delta })
        assertTrue(events.none { it is ChatEvent.Done })
        assertTrue(repo.appended.isEmpty())
    }

    @Test
    fun `流式阶段抛普通异常时转为可重试的 Failed 且不落库`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("半截"))
            throw IllegalStateException("socket 断了")
        }
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(provider, repo = repo))

        assertEquals(3, events.size)
        assertTrue(events[0] is ChatEvent.Citations)
        assertEquals(ChatEvent.Delta("半截"), events[1])
        val failed = events[2] as ChatEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("生成回答时发生异常，请重试", failed.error.message)
        assertTrue(failed.error.retryable)
        assertTrue(failed.error.detail?.contains("chat_stream_exception") == true)
        assertTrue(failed.error.detail?.contains("socket 断了") == true)
        assertTrue(events.none { it is ChatEvent.Done })
        assertTrue(repo.appended.isEmpty())
    }

    @Test
    fun `流式阶段取消时 CancellationException 传播且不产生 Failed 或 Done 也不落库`() {
        val provider = FakeAiProvider()
        provider.streamScript = {
            emit(AiStreamEvent.Delta("半截"))
            throw CancellationException("用户停止")
        }
        val repo = FakeChatRepository()
        val events = mutableListOf<ChatEvent>()
        try {
            runBlocking {
                chatEngine(provider, repo = repo)
                    .ask(TEST_BVID, 7L, "视频里讲了什么？", emptyList(), testProviderConfig())
                    .collect { events.add(it) }
            }
            fail("取消必须向上传播")
        } catch (e: CancellationException) {
            assertEquals("用户停止", e.message)
        }
        assertEquals(2, events.size)
        assertTrue(events[0] is ChatEvent.Citations)
        assertEquals(ChatEvent.Delta("半截"), events[1])
        assertTrue("取消不能伪装成业务失败", events.none { it is ChatEvent.Failed })
        assertTrue(events.none { it is ChatEvent.Done })
        assertTrue(repo.appended.isEmpty())
    }

    // ---------- 持久化边界 ----------

    @Test
    fun `sessionId 为 0 时跳过落库但仍正常 Done`() {
        val repo = FakeChatRepository()

        val events = askEvents(chatEngine(answeringProvider(), repo = repo), sessionId = 0L)

        val done = events.last() as ChatEvent.Done
        assertEquals("回答", done.fullText)
        assertNull(done.promptTokens)
        assertNull(done.completionTokens)
        assertTrue("会话尚未落库时不应写消息", repo.appended.isEmpty())
    }

    @Test
    fun `落库返回 Failure 或抛异常都不影响 Done`() {
        val repoFailure = FakeChatRepository().apply {
            appendResult = AppResult.Failure(AppError(ErrorCode.DB_WRITE_FAILED, "磁盘已满"))
        }
        val events1 = askEvents(chatEngine(answeringProvider(), repo = repoFailure))
        assertTrue("落库失败不能让本次回答失败", events1.last() is ChatEvent.Done)
        assertEquals(1, repoFailure.appended.size)

        val repoThrow = FakeChatRepository().apply {
            appendFailure = IllegalStateException("数据库损坏")
        }
        val events2 = askEvents(chatEngine(answeringProvider(), repo = repoThrow))
        assertTrue("落库抛异常不能让本次回答失败", events2.last() is ChatEvent.Done)
        assertTrue(events2.none { it is ChatEvent.Failed })
        assertTrue(repoThrow.appended.isEmpty())
    }

    @Test
    fun `displayName 为空时 modelLabel 回落到 modelId`() {
        val repo = FakeChatRepository()
        val config = testProviderConfig(modelId = "chat-model-x", displayName = "")

        val events = askEvents(chatEngine(answeringProvider(), repo = repo), config = config)

        assertTrue(events.last() is ChatEvent.Done)
        assertEquals("chat-model-x", repo.appended.single().modelLabel)
    }

    // ---------- 前置校验 ----------

    @Test
    fun `空问题直接 Failed 且不检索也不请求模型`() {
        val provider = FakeAiProvider()
        val rag = FakeRagRetriever()

        val events = askEvents(chatEngine(provider, rag = rag), question = "   ")

        assertEquals(1, events.size)
        val failed = events[0] as ChatEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("请输入问题后再提问", failed.error.message)
        assertEquals("blank_question", failed.error.detail)
        assertFalse(failed.error.retryable)
        assertTrue(rag.calls.isEmpty())
        assertTrue(provider.streamRequests.isEmpty())
    }

    @Test
    fun `空 bvid 直接 Failed 且不检索也不请求模型`() {
        val provider = FakeAiProvider()
        val rag = FakeRagRetriever()

        val events = askEvents(chatEngine(provider, rag = rag), bvid = "   ")

        assertEquals(1, events.size)
        val failed = events[0] as ChatEvent.Failed
        assertEquals(ErrorCode.UNKNOWN, failed.error.code)
        assertEquals("缺少视频标识，无法检索视频内容", failed.error.message)
        assertEquals("blank_bvid", failed.error.detail)
        assertFalse(failed.error.retryable)
        assertTrue(rag.calls.isEmpty())
        assertTrue(provider.streamRequests.isEmpty())
    }

    @Test
    fun `提供方被禁用或模型为空时直接 Failed 且不检索`() {
        val provider = FakeAiProvider()
        val rag = FakeRagRetriever()

        val disabledEvents = askEvents(
            chatEngine(provider, rag = rag),
            config = testProviderConfig(disabledReason = "已在设置中停用该提供方"),
        )
        assertEquals(1, disabledEvents.size)
        val disabled = disabledEvents[0] as ChatEvent.Failed
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, disabled.error.code)
        assertEquals("已在设置中停用该提供方", disabled.error.message)
        assertEquals("provider_disabled", disabled.error.detail)
        assertFalse(disabled.error.retryable)

        val blankModelEvents = askEvents(
            chatEngine(provider, rag = rag),
            config = testProviderConfig(modelId = "  "),
        )
        assertEquals(1, blankModelEvents.size)
        val blankModel = blankModelEvents[0] as ChatEvent.Failed
        assertEquals(ErrorCode.PROVIDER_UNSUPPORTED, blankModel.error.code)
        assertEquals("当前没有可用的对话模型，请先在设置里选择模型", blankModel.error.message)
        assertEquals("blank_model", blankModel.error.detail)
        assertFalse(blankModel.error.retryable)

        assertTrue("前置校验失败时不能发起检索", rag.calls.isEmpty())
        assertTrue(provider.streamRequests.isEmpty())
    }
}
