package com.bilimind.data.llm.summarize

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.ChatEvent
import com.bilimind.core.common.repo.ChatRepository
import com.bilimind.core.common.repo.RagRetriever
import com.bilimind.core.common.repo.VideoChatEngine
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private const val TAG = "BiliChat"

/**
 * 检索片段条数上限。
 *
 * 说明：docs/01 §8.1 写的是 K=12，但 task-14 明确要求 `topK = 8`，且 `RagRetriever.retrieve`
 * 的默认值就是 8——接口契约以 8 为准；若以后要提到 12，只改这一个常量即可。
 */
internal const val CHAT_TOP_K: Int = 8

/** 「近 6 轮对话」= 6 问 + 6 答 = 最近 12 条消息（docs/01 §8.1）；超过就只保留最近这么多条。 */
internal const val CHAT_MAX_HISTORY_MESSAGES: Int = 12

/**
 * 每条历史消息除正文外的角色与格式开销（role、换行、聊天模板前缀）的估算 token。
 * 不按 0 算是因为多轮对话里这些开销会随条数线性累积，长会话下不可忽略。
 */
internal const val CHAT_MESSAGE_OVERHEAD_TOKENS: Int = 8

/**
 * 没检索到任何片段时给模型的明确指示。
 *
 * 为什么必须写死这句：如果只丢一个空的片段区块，模型很可能转而去用自身知识补充视频内容，
 * 违反 docs/01 §8.2「视频未提及时明确说视频中未提及」的底线；空片段恰恰是最容易露馅的情形。
 */
internal const val CHAT_EMPTY_FRAGMENTS_NOTE: String =
    "（本次检索没有命中任何与问题相关的转写片段。请直接回答「视频中未提及」，不要猜测视频内容。）"

/**
 * 一条落库的引用记录，形状与 `ChatMessage.citationsJson` 的 KDoc 对齐：
 * `[{segmentId, startTime, endTime, quote}]`。
 *
 * 为什么不用 `RetrievedSegment` 直接序列化：它的 `score`、`timestampType` 对展示引用没有用，
 * 且 `score` 是内部排序依据，不该固化进历史消息里；四个展示字段足够 UI 画引用 chip。
 */
@Serializable
internal data class ChatCitation(
    val segmentId: String,
    val startTime: Long? = null,
    val endTime: Long? = null,
    val quote: String,
)

/** 把检索片段编码成 `ChatMessage.citationsJson`。用 kotlinx.serialization 生成，绝不手拼字符串。 */
internal object ChatCitations {

    private val json: Json = Json { encodeDefaults = false; ignoreUnknownKeys = true }

    fun encode(segments: List<RetrievedSegment>): String {
        val records = segments.map { segment ->
            // UNKNOWN 表示转写稿没有可信时间：即使上游带了 startTime，也不能让它进入引用记录，
            // 否则 UI 会把误填的时间当真实时间展示（「不伪造时间」是聊天引用的硬约束）。
            val hasReliableTime = segment.timestampType != TimestampType.UNKNOWN
            ChatCitation(
                segmentId = segment.segmentId,
                startTime = segment.startTime.takeIf { hasReliableTime },
                endTime = segment.endTime.takeIf { hasReliableTime },
                // quote 保留完整片段文本：截断会让历史记录里点引用看到的不是原话。
                quote = segment.text.trim(),
            )
        }
        return json.encodeToString(ListSerializer(ChatCitation.serializer()), records)
    }
}

/**
 * 对话 prompt 的拼装与裁剪。
 *
 * 为什么独立成 object 而不是塞进 Engine：prompt 的预算与截断规则是纯函数，测试可以直接断言
 * 「UNKNOWN 片段不带时间」「历史超限只留最近几条且不以助手消息开头」，不用起协程收集事件流。
 */
internal object ChatContextBuilder {

    /**
     * 片段的时间标记；`null` 表示这条片段不能带时间。
     *
     * 规则来自 task-14 与 docs/01 的硬约束：只有 `timestampType != UNKNOWN` **且** `startTime != null`
     * 才拼 `[HH:MM:SS]`。UNKNOWN 的片段哪怕 startTime 意外非空也不能展示时间——那可能是上游
     * 误填的占位 0，展示出来等于伪造时间戳。
     */
    fun timestampMark(segment: RetrievedSegment): String? {
        if (segment.timestampType == TimestampType.UNKNOWN) return null
        val start = segment.startTime ?: return null
        return "[${formatTimestamp(start)}]"
    }

    /** 把检索片段渲染成带序号的片段列表；序号即模型回答里 `[n]` 引用的编号。 */
    fun fragmentsBlock(segments: List<RetrievedSegment>): String {
        if (segments.isEmpty()) return CHAT_EMPTY_FRAGMENTS_NOTE
        return segments.mapIndexed { index, segment ->
            // 片段文本里的换行会打断「一行一条片段」的编号结构，压成单行。
            val text = segment.text.trim().replace('\n', ' ')
            val time = timestampMark(segment)
            if (time != null) {
                "[${index + 1}] $time $text"
            } else {
                // 没有可信时间就只给文本，绝不补一个「0:00」或「第 N 段」之类的时间。
                "[${index + 1}] $text"
            }
        }.joinToString("\n")
    }

    /**
     * 当前这一轮的用户消息：`[视频元信息] + [Top-K 片段] + [用户问题]`。
     *
     * 为什么视频元信息只放 BVID：`VideoChatEngine.ask` 的签名里没有 `VideoInfo`（接口在
     * core/common 里定死，不能改），引擎拿不到标题/UP 主/时长；与其乱猜，不如只给确定存在的
     * BVID 作为上下文标识。
     */
    fun userPrompt(bvid: String, segments: List<RetrievedSegment>, question: String): String = buildString {
        appendLine("【视频信息】")
        appendLine("BVID：$bvid")
        appendLine()
        appendLine("【视频转写片段】")
        if (segments.isEmpty()) {
            appendLine(CHAT_EMPTY_FRAGMENTS_NOTE)
        } else {
            appendLine("下面是从该视频转写稿中检索命中并按时间顺序编号的 ${segments.size} 条片段。回答视频相关问题时只能依据这些片段，引用时写对应的编号（如 [1]）：")
            appendLine(fragmentsBlock(segments))
        }
        appendLine()
        appendLine("【用户问题】")
        append(question)
    }

    /**
     * 裁剪历史对话：保留最近 [maxMessages] 条，且总估算 token 不超过 [maxTokens]。
     *
     * 策略与理由（docs/01 §8.1「超 token 预算 → 从最早的对话轮开始丢弃，片段不动」）：
     * - 从最新消息往回累加，预算不够就停在更早的消息上：近期轮次最相关，旧轮次先丢；
     * - 历史里的 SYSTEM 消息一律丢掉：本引擎用统一的 [SummaryPrompts.CHAT_SYSTEM] 作为唯一的
     *   system 提示词，混入第二份 system 会稀释防幻觉纪律，甚至被调用方的通用助手设定覆盖；
     * - 截断后如果首条是 ASSISTANT，把它也丢掉：孤立的助手回复没有对应问题，模型可能误以为
     *   那是双方已确认的事实；它与其对应问题成对存在，丢掉问题就该一起丢掉答案。
     */
    fun trimHistory(
        history: List<AiMessage>,
        maxMessages: Int = CHAT_MAX_HISTORY_MESSAGES,
        maxTokens: Int = Int.MAX_VALUE,
    ): List<AiMessage> {
        val conversation = history.filter { it.role != ChatRole.SYSTEM }
        if (conversation.isEmpty() || maxMessages <= 0) return emptyList()

        val recent = conversation.takeLast(maxMessages)
        val kept = ArrayList<AiMessage>(recent.size)
        var used = 0
        for (i in recent.indices.reversed()) {
            val message = recent[i]
            val cost = TokenEstimator.estimate(message.content) + CHAT_MESSAGE_OVERHEAD_TOKENS
            if (used + cost > maxTokens) break
            kept.add(message)
            used += cost
        }
        kept.reverse()

        var start = 0
        while (start < kept.size && kept[start].role == ChatRole.ASSISTANT) start++
        return if (start == 0) kept else kept.subList(start, kept.size).toList()
    }

    /**
     * 组装一次对话请求的完整 messages：`[system] + [裁剪后的历史] + [本轮用户消息]`。
     *
     * 预算口径与总结侧共用 [CONTEXT_SAFETY_RATIO]：`上下文 × 0.6` 里先扣掉 system 正文、
     * 本轮用户消息（含片段）与输出预留（maxOutputTokens），剩下的才分给历史对话。
     * 片段本身永不裁剪——它是回答的唯一依据，宁可丢掉全部历史也不能丢片段。
     */
    fun buildMessages(
        bvid: String,
        segments: List<RetrievedSegment>,
        history: List<AiMessage>,
        question: String,
        contextWindowTokens: Int,
        maxOutputTokens: Int,
    ): List<AiMessage> {
        val systemText = SummaryPrompts.CHAT_SYSTEM
        val prompt = userPrompt(bvid, segments, question)

        val window = contextWindowTokens.coerceAtLeast(MIN_CONTEXT_TOKENS)
        val usable = (window * CONTEXT_SAFETY_RATIO).toInt()
        val fixed = TokenEstimator.estimate(systemText) +
            TokenEstimator.estimate(prompt) +
            maxOutputTokens.coerceAtLeast(0)
        if (fixed > usable) {
            // 不直接失败：0.6 是保守安全系数，实际上下文窗口可能仍放得下；只放弃历史换取空间。
            AppLogger.w(
                TAG,
                "对话上下文预算紧张：固定开销估算 $fixed tokens 超过安全预算 $usable（窗口 $window），本轮不带历史对话",
            )
        }
        val historyBudget = (usable - fixed).coerceAtLeast(0)
        val trimmed = trimHistory(history, CHAT_MAX_HISTORY_MESSAGES, historyBudget)

        val messages = ArrayList<AiMessage>(trimmed.size + 2)
        messages.add(AiMessage(role = ChatRole.SYSTEM, content = systemText))
        messages.addAll(trimmed)
        messages.add(AiMessage(role = ChatRole.USER, content = prompt))
        return messages
    }
}

/**
 * [VideoChatEngine] 实现：本地检索 Top-K 片段 → 组装受预算约束的 prompt → 流式回答。
 *
 * 事件约定：
 * - **先** `Citations(segments)`（在调用模型之前发，UI 才能在答案出现前展示引用了哪些片段）；
 * - 期间每个模型增量原样转发为 `Delta(text)`；
 * - 结束时先 best-effort 落库助手消息，再发 `Done(fullText, promptTokens, completionTokens)`，
 *   `fullText` 等于所有 `Delta` 拼接结果；
 * - 任何失败只发一次 `Failed(error)` 并结束流；取消时 `CancellationException` 原样抛出。
 *
 * 持久化契约：本引擎只负责把**助手回复**（含引用 JSON）写入 [chatRepository]；
 * 用户提问由调用方在发问时自己 `appendMessage`，避免重复落库。`sessionId <= 0` 表示会话尚未
 * 落库（例如刚进入页面还没发过消息），此时跳过持久化，不影响本次回答。
 */
class VideoChatEngineImpl(
    private val provider: AiProvider,
    private val rag: RagRetriever,
    private val chatRepository: ChatRepository,
    private val dispatchers: AppDispatchers,
    // 默认用系统时钟；单测可注入固定时间以便断言落库 ChatMessage.createdAt 可复现。
    private val clock: () -> Long = { System.currentTimeMillis() },
) : VideoChatEngine {

    override suspend fun ask(
        bvid: String,
        sessionId: Long,
        question: String,
        history: List<AiMessage>,
        providerConfig: AiProviderConfig,
    ): Flow<ChatEvent> = flow {
        // 先做不花钱的参数校验，避免无效检索与无效请求。
        val disabled = providerConfig.disabledReason
        if (disabled != null) {
            emit(
                ChatEvent.Failed(
                    AppError(
                        code = ErrorCode.PROVIDER_UNSUPPORTED,
                        message = disabled,
                        detail = "provider_disabled",
                        retryable = false,
                    ),
                ),
            )
            return@flow
        }
        if (providerConfig.modelId.isBlank()) {
            emit(
                ChatEvent.Failed(
                    AppError(
                        code = ErrorCode.PROVIDER_UNSUPPORTED,
                        message = "当前没有可用的对话模型，请先在设置里选择模型",
                        detail = "blank_model",
                        retryable = false,
                    ),
                ),
            )
            return@flow
        }
        val q = question.trim()
        if (q.isEmpty()) {
            emit(
                ChatEvent.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "请输入问题后再提问",
                        detail = "blank_question",
                        retryable = false,
                    ),
                ),
            )
            return@flow
        }
        val videoId = bvid.trim()
        if (videoId.isEmpty()) {
            emit(
                ChatEvent.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "缺少视频标识，无法检索视频内容",
                        detail = "blank_bvid",
                        retryable = false,
                    ),
                ),
            )
            return@flow
        }

        // 检索失败直接失败：没有片段时回答只能是「视频中未提及」，继续下去等于给用户一个
        // 看似正常的空答案，掩盖了检索故障（例如转写还没生成）。失败比误导好。
        val segments: List<RetrievedSegment> = try {
            rag.retrieve(videoId, q, CHAT_TOP_K)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppException) {
            // 检索层已经带结构化错误（如转写缺失），透传它比重新包一个 UNKNOWN 更可诊断。
            AppLogger.w(TAG, "对话检索失败：${e.error.logLine()}")
            emit(ChatEvent.Failed(e.error))
            return@flow
        } catch (e: Exception) {
            val error = unexpectedAppError("检索视频内容失败，请重试", "retrieve_exception", e)
            AppLogger.w(TAG, "对话检索异常：${error.logLine()}")
            emit(ChatEvent.Failed(error))
            return@flow
        }

        // UI 必须在答案出现前展示引用片段，所以 Citations 一定是第一个事件。
        emit(ChatEvent.Citations(segments))

        val contextWindow = providerConfig.maxContextTokens ?: DEFAULT_CONTEXT_TOKENS
        val messages = withContext(dispatchers.default) {
            ChatContextBuilder.buildMessages(
                bvid = videoId,
                segments = segments,
                history = history,
                question = q,
                contextWindowTokens = contextWindow,
                maxOutputTokens = providerConfig.maxOutputTokens,
            )
        }
        AppLogger.i(
            TAG,
            "对话请求：bvid=$videoId，检索片段=${segments.size}，历史=${history.size} 条→保留 ${messages.size - 2} 条，" +
                "上下文=$contextWindow",
        )

        val request = AiChatRequest(
            messages = messages,
            modelId = providerConfig.modelId,
            temperature = providerConfig.temperature,
            maxOutputTokens = providerConfig.maxOutputTokens,
            // 对话必须用流式：用户要边生成边看见回答（docs/01 §8.3）。
            stream = true,
        )

        val answer = StringBuilder()
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var sawReasoning = false
        var streamError: AppError? = null

        try {
            provider.streamChat(providerConfig, request).collect { event ->
                when (event) {
                    is AiStreamEvent.Delta -> {
                        if (event.text.isNotEmpty()) {
                            answer.append(event.text)
                            // 原样转发增量：不在引擎里缓冲或改写，否则 UI 的流式观感会被破坏。
                            emit(ChatEvent.Delta(event.text))
                        }
                    }

                    // 思考过程单独转发：UI 可在正文出现前展示「正在思考」，绝不混入回答正文。
                    is AiStreamEvent.Reasoning -> {
                        if (event.text.isNotEmpty()) {
                            sawReasoning = true
                            emit(ChatEvent.Reasoning(event.text))
                        }
                    }

                    is AiStreamEvent.Done -> {
                        promptTokens = event.usagePrompt
                        completionTokens = event.usageCompletion
                    }

                    is AiStreamEvent.Error -> {
                        streamError = event.error
                    }
                }
            }
        } catch (e: CancellationException) {
            // 用户点「停止生成」或离开页面：取消是正常路径，原样抛出让上层收尾，不当作错误发 Failed。
            throw e
        } catch (e: Exception) {
            streamError = unexpectedAppError("生成回答时发生异常，请重试", "chat_stream_exception", e)
        }

        val error = streamError
        if (error != null) {
            AppLogger.w(TAG, "对话流式生成失败：${error.logLine()}")
            emit(ChatEvent.Failed(error))
            return@flow
        }

        val fullText = answer.toString()
        if (fullText.isBlank()) {
            val empty = AppError(
                code = ErrorCode.UNKNOWN,
                message = if (sawReasoning) {
                    "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考"
                } else {
                    "模型没有返回回答内容，请重试"
                },
                detail = if (sawReasoning) "reasoning_only" else "empty_answer",
                retryable = true,
            )
            AppLogger.w(TAG, "对话流结束但回答为空：bvid=$videoId")
            emit(ChatEvent.Failed(empty))
            return@flow
        }

        // 先落库再发 Done：UI 收到 Done 后若立刻重读会话消息，能读到这条回复，不会出现
        // 「Done 已到但历史里还没有」的竞态。落库失败不影响本次回答展示（只记日志）。
        persistAssistantMessage(
            sessionId = sessionId,
            content = fullText,
            modelLabel = modelLabelOf(providerConfig),
            citationsJson = ChatCitations.encode(segments),
        )

        emit(ChatEvent.Done(fullText, promptTokens, completionTokens))
    }.flowOn(dispatchers.io)

    /** 模型展示名：用户给 provider 起的显示名优先，空则退回模型 id，保证历史气泡上有可读的来源标签。 */
    private fun modelLabelOf(providerConfig: AiProviderConfig): String =
        providerConfig.displayName.ifBlank { providerConfig.modelId }

    /** best-effort 落库助手回复；不抛异常、不阻断 Done。 */
    private suspend fun persistAssistantMessage(
        sessionId: Long,
        content: String,
        modelLabel: String,
        citationsJson: String,
    ) {
        if (sessionId <= 0L) {
            AppLogger.d(TAG, "会话尚未落库（sessionId=$sessionId），跳过助手消息持久化")
            return
        }
        val message = ChatMessage(
            id = 0L,
            sessionId = sessionId,
            role = ChatRole.ASSISTANT,
            content = content,
            createdAt = clock(),
            modelLabel = modelLabel,
            citationsJson = citationsJson,
        )
        // appendMessage 已返回 AppResult，不能再套 appRunCatching（会变成 AppResult<AppResult<Long>>）；
        // 只兜实现层可能抛出的裸异常，并确保取消不被吞。
        val result: AppResult<Long> = try {
            chatRepository.appendMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppResult.Failure(unexpectedAppError("保存对话记录失败", "append_message_exception", e))
        }
        when (result) {
            is AppResult.Success -> AppLogger.d(TAG, "助手消息已保存 messageId=${result.data}")
            is AppResult.Failure -> AppLogger.w(TAG, "助手消息保存失败（不影响本次回答）：${result.error.logLine()}")
        }
    }
}
