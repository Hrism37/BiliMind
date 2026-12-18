package com.bilimind.data.llm.summarize

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiChatResponse
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.ChatRepository
import com.bilimind.core.common.repo.RagRetriever
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/**
 * summarize 单测共享的 fake 与固定数据。
 *
 * 为什么放一个文件：总结引擎与对话引擎的测试都需要同一套 fake AiProvider / AppDispatchers，
 * 复制两份会在改接口时只改一半。这里全部是纯 JVM 对象，不触碰 Android 运行时。
 */

internal const val TEST_BVID: String = "BV1xx411c7mD"
internal const val TEST_PART_ID: Long = 42L

/** 固定的测试时间，方便断言 createdAt 而不是写「大于 0」。 */
internal const val TEST_NOW: Long = 1_700_000_000_000L

/**
 * 全部用 `Dispatchers.Unconfined`：测试里不需要真正切换线程，flowOn / withContext 会就地执行，
 * 这样可以直接用 runBlocking 收集事件，而不引入 coroutines-test 依赖。
 */
internal object UnconfinedTestDispatchers : AppDispatchers {
    override val io: CoroutineDispatcher = Dispatchers.Unconfined
    override val default: CoroutineDispatcher = Dispatchers.Unconfined
    override val main: CoroutineDispatcher = Dispatchers.Unconfined
}

internal fun testProviderConfig(
    modelId: String = "deepseek-chat",
    displayName: String = "DeepSeek 测试",
    maxContextTokens: Int? = 32_000,
    maxOutputTokens: Int = 2048,
    temperature: Double = 0.3,
    disabledReason: String? = null,
): AiProviderConfig = AiProviderConfig(
    id = "provider-test",
    kind = ProviderKind.DEEPSEEK,
    displayName = displayName,
    baseUrl = "https://example.invalid/v1",
    modelId = modelId,
    hasKey = true,
    supportsStream = true,
    supportsMultiTurn = true,
    maxContextTokens = maxContextTokens,
    temperature = temperature,
    maxOutputTokens = maxOutputTokens,
    timeoutMs = 30_000L,
    isDefaultForSummary = true,
    isDefaultForChat = true,
    disabledReason = disabledReason,
)

internal fun testVideo(): VideoInfo = VideoInfo(
    bvid = TEST_BVID,
    aid = 123_456L,
    title = "三分钟讲清楚 RAG 是什么",
    ownerName = "测试UP主",
    coverUrl = null,
    desc = "这是一个用于单元测试的视频简介。",
    durationMs = 180_000L,
    parts = emptyList(),
    subtitleTracks = emptyList(),
    fetchedAt = 0L,
)

internal fun testSegment(
    orderIndex: Int,
    text: String,
    startTime: Long? = null,
    timestampType: TimestampType = TimestampType.UNKNOWN,
    partId: Long = TEST_PART_ID,
): TranscriptSegment = TranscriptSegment(
    segmentId = "$TEST_BVID-$partId-$orderIndex",
    videoId = TEST_BVID,
    partId = partId,
    orderIndex = orderIndex,
    startTime = startTime,
    endTime = startTime?.plus(3_000L),
    text = text,
    provider = "test-provider",
    model = "test-model",
    timestampType = timestampType,
)

internal fun testTranscript(
    segments: List<TranscriptSegment>,
    source: TranscriptSource = TranscriptSource.BILIBILI_SUBTITLE,
): Transcript = Transcript(
    videoId = TEST_BVID,
    partId = TEST_PART_ID,
    source = source,
    segments = segments,
    language = "zh-CN",
    createdAt = 0L,
)

internal fun testRetrievedSegment(
    index: Int,
    text: String,
    startTime: Long? = null,
    endTime: Long? = null,
    timestampType: TimestampType = TimestampType.UNKNOWN,
): RetrievedSegment = RetrievedSegment(
    segmentId = "$TEST_BVID-$TEST_PART_ID-$index",
    startTime = startTime,
    endTime = endTime,
    text = text,
    score = 1.0 - index * 0.05,
    timestampType = timestampType,
)

/**
 * 可控的假 AiProvider。
 *
 * - [streamScript] 直接在 flow 里执行，测试可以逐条 emit，也可以中途 `throw CancellationException`
 *   或普通异常来验证取消与异常路径；
 * - [chatHandler] 返回 AppResult，用来模拟分块笔记成功 / 失败，并记录请求供断言。
 */
internal class FakeAiProvider : AiProvider {
    override val id: String = "fake-provider"
    override val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE

    val streamRequests: MutableList<AiChatRequest> = mutableListOf()
    val chatRequests: MutableList<AiChatRequest> = mutableListOf()

    /** 流式剧本。默认只发一个空 Done（引擎会把它判成「空内容」失败），测试里按需覆盖。 */
    var streamScript: suspend FlowCollector<AiStreamEvent>.() -> Unit = {
        emit(AiStreamEvent.Done(null, null))
    }

    /** 非流式 chat 的返回值；默认返回一段可用的分块笔记。 */
    var chatHandler: (AiChatRequest) -> AppResult<AiChatResponse> = {
        AppResult.Success(
            AiChatResponse(text = "本段主题：默认笔记\n- 要点一", promptTokens = null, completionTokens = null),
        )
    }

    override fun streamChat(config: AiProviderConfig, request: AiChatRequest): Flow<AiStreamEvent> = flow {
        streamRequests.add(request)
        streamScript.invoke(this)
    }

    override suspend fun chat(config: AiProviderConfig, request: AiChatRequest): AppResult<AiChatResponse> {
        chatRequests.add(request)
        return chatHandler(request)
    }
}

/** 记录检索入参的假 RagRetriever；[failure] 非空时抛出它来模拟检索故障。 */
internal class FakeRagRetriever : RagRetriever {
    var result: List<RetrievedSegment> = emptyList()
    var failure: Throwable? = null
    val calls: MutableList<RagCall> = mutableListOf()

    override suspend fun retrieve(bvid: String, question: String, topK: Int): List<RetrievedSegment> {
        calls.add(RagCall(bvid = bvid, question = question, topK = topK))
        failure?.let { throw it }
        return result
    }
}

internal data class RagCall(val bvid: String, val question: String, val topK: Int)

/** 内存版 ChatRepository，只实现对话引擎用到的 appendMessage，其余方法给最小实现。 */
internal class FakeChatRepository : ChatRepository {
    val appended: MutableList<ChatMessage> = mutableListOf()
    var appendResult: AppResult<Long> = AppResult.Success(1L)
    var appendFailure: Throwable? = null

    override fun observeMessages(sessionId: Long): Flow<List<ChatMessage>> = flowOf(emptyList())

    override suspend fun ensureSession(bvid: String): Long = 1L

    override suspend fun sessionFor(bvid: String): Long? = null

    override suspend fun appendMessage(message: ChatMessage): AppResult<Long> {
        appendFailure?.let { throw it }
        appended.add(message)
        return appendResult
    }

    override suspend fun clearSession(sessionId: Long): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun deleteSessionFor(bvid: String): AppResult<Unit> = AppResult.Success(Unit)
}
