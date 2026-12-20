package com.bilimind.data.llm.summarize

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.SummaryEvent
import com.bilimind.core.common.repo.SummaryStage
import com.bilimind.core.common.repo.VideoSummarizer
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
import kotlin.math.ceil

private const val TAG = "BiliSummary"

/** 配置里没有 maxContextTokens 时的保守上下文上限（DeepSeek / 兼容 API 常见值 32K）。 */
internal const val DEFAULT_CONTEXT_TOKENS: Int = 32_000

/** docs/01 §7.2：估算值 + 提示词 < 上下文 × 0.6 才走单次总结。 */
internal const val CONTEXT_SAFETY_RATIO: Double = 0.6

/** 分块目标大小（字符）。约 2000 字 ≈ 1600 token，远小于上下文 × 0.4，留足提示词与输出余量。 */
internal const val MAX_CHUNK_CHARS: Int = 2000

/** 相邻块之间保留的重叠上下文（字符），只按完整 segment 取，不会切开句子。 */
internal const val CHUNK_OVERLAP_CHARS: Int = 200

/** 上下文下限，避免异常配置（0 / 负数）导致除零或每块只剩一个字符。 */
internal const val MIN_CONTEXT_TOKENS: Int = 2_048

/** 单块最小字符数：上下文极小时也不能把块切得太碎，否则一次总结要发几十个请求。 */
internal const val MIN_CHUNK_CHARS: Int = 400

/**
 * 粗粒度 token 估算器。
 *
 * 依据 docs/01 §7.2 的口径：`cjkChars / 1.5 + latinWords × 1.3`，再整体上浮 20%。
 * 为什么这样估而不是按字数 1:1：
 * - 中文在主流 BPE 分词器里平均约 1.5 字/token（DeepSeek 官方说明约 0.6 token/字）；
 * - 英文/数字按「词」计，长单词会被切成多个 token，所以乘 1.3；
 * - 再乘 1.2 是安全系数：估算偏大只会更早触发分块，偏小则会把超长请求发给上游直接被拒。
 * 保守口径下可以记成「1 个汉字 ≤ 1 token」的硬上限，但它不是 1:1。
 */
internal object TokenEstimator {

    /** 英文/数字「词」：允许中间带常见连接符，避免把 `v2.0` / `foo-bar` 拆成多个词低估 token。 */
    private val LATIN_WORD: Regex = Regex("""[A-Za-z0-9]+(?:[._'\-][A-Za-z0-9]+)*""")

    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        var cjkChars = 0
        for (ch in text) {
            if (isCjk(ch)) cjkChars++
        }
        val latinWords = LATIN_WORD.findAll(text).count()
        val raw = cjkChars / 1.5 + latinWords * 1.3
        return ceil(raw * 1.2).toInt().coerceAtLeast(1)
    }

    /** [estimate] 的逆运算：给定 token 预算反推最多能放多少字符，用于按上下文缩放分块大小。 */
    fun charsForTokens(tokens: Int): Int {
        if (tokens <= 0) return 0
        // tokens ≈ chars / 1.5 × 1.2 = chars × 0.8  →  chars ≈ tokens / 0.8 = tokens × 1.25
        return (tokens * 1.25).toInt()
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || // CJK 统一表意文字
            code in 0x3400..0x4DBF || // CJK 扩展 A
            code in 0xF900..0xFAFF || // CJK 兼容表意文字
            code in 0x3000..0x303F || // 中文标点
            code in 0xFF00..0xFFEF // 全角符号
    }
}

/**
 * `sectionsJson` 里的一个章节。
 *
 * 形状固定为 `[{"title":"...","content":"..."}]`，由 kotlinx.serialization 编码，
 * 绝不手拼字符串（手拼在遇到引号、换行、反斜杠时会产出非法 JSON，而 UI 会静默解析失败）。
 */
@Serializable
data class SummarySection(
    val title: String,
    val content: String,
)

/**
 * 从最终 Markdown 总结里切出结构化章节，并编码成合法 JSON。
 *
 * 为什么不再额外调一次 LLM 产出 JSON：最终总结是流式吐给用户看的，如果流里是 JSON
 * 用户看到的就是一堆括号；再调一次既拖慢 Done 的返回又多一份失败点。固定二级标题
 * 骨架是提示词里硬性要求的，按 `## ` 确定性切分即可，解析结果永远可预测。
 */
internal object SummarySections {

    private val json: Json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** 只认 `## ` 开头的二级标题，`### ` 属于章节内部的子标题，原样留在章节 content 里。 */
    private val H2: Regex = Regex("""^##\s+(.+?)\s*$""")

    /** 模型不按标题输出时的兜底章节名。 */
    private const val FALLBACK_TITLE: String = "总结"

    /** 标题前若有多余文字（模型没按骨架来），单独收进这一节，不丢内容。 */
    private const val PREAMBLE_TITLE: String = "概述"

    fun parse(markdown: String): List<SummarySection> {
        val text = markdown.trim()
        if (text.isEmpty()) return emptyList()

        val sections = ArrayList<SummarySection>()
        val preamble = StringBuilder()
        val body = StringBuilder()
        var currentTitle: String? = null

        fun flush() {
            val title = currentTitle ?: return
            sections.add(SummarySection(title = title, content = body.toString().trim()))
        }

        for (rawLine in text.lines()) {
            val line = rawLine.trimEnd()
            val match = H2.matchEntire(line.trim())
            if (match != null) {
                flush()
                currentTitle = match.groupValues[1].trim()
                body.clear()
            } else if (currentTitle == null) {
                preamble.appendLine(line)
            } else {
                body.appendLine(line)
            }
        }
        flush()

        val nonBlank = sections.filter { it.content.isNotBlank() }
        if (nonBlank.isEmpty()) {
            // 模型没按 `## ` 输出（或只输出了空标题）：整段文本塞进一节，保证 UI 仍能看到内容。
            return listOf(SummarySection(title = FALLBACK_TITLE, content = text))
        }

        val pre = preamble.toString().trim()
        return if (pre.isNotEmpty()) {
            listOf(SummarySection(title = PREAMBLE_TITLE, content = pre)) + nonBlank
        } else {
            nonBlank
        }
    }

    fun encode(sections: List<SummarySection>): String =
        json.encodeToString(ListSerializer(SummarySection.serializer()), sections)
}

/**
 * 一个转写块：完整 segment 列表（含与上一块重叠的前缀）+ 重叠条数。
 *
 * 为什么把重叠前缀也放进来而不是只在 prompt 里拼：块对象自包含，测试可以直接断言
 * 「块边界落在 segment 边界上」「重叠只来自上一块末尾」。
 */
internal data class TranscriptChunk(
    val index: Int,
    val segments: List<TranscriptSegment>,
    val overlapSegmentCount: Int,
) {
    /** 本块真正负责的片段（去掉重叠前缀）。 */
    val body: List<TranscriptSegment> get() = segments.drop(overlapSegmentCount)

    val overlap: List<TranscriptSegment> get() = segments.take(overlapSegmentCount)
}

/**
 * 按转写片段边界切块。
 *
 * 为什么按 segment 切而不是按字符硬切：转写片段是语义最小单位，从句子中间切开会让
 * 两块都只看到半句话，摘要各自断章取义。宁可单块略短。
 * 单个 segment 本身就超长时，只能让它独占一块（不切文本），这是唯一会超 maxChars 的情况。
 */
internal object TranscriptChunker {

    fun buildChunks(
        segments: List<TranscriptSegment>,
        maxChars: Int = MAX_CHUNK_CHARS,
        overlapChars: Int = CHUNK_OVERLAP_CHARS,
    ): List<TranscriptChunk> {
        if (segments.isEmpty()) return emptyList()
        val safeMax = maxChars.coerceAtLeast(1)
        val safeOverlap = overlapChars.coerceIn(0, safeMax / 2)

        val chunks = ArrayList<TranscriptChunk>()
        var cursor = 0
        var previous: List<TranscriptSegment> = emptyList()

        while (cursor < segments.size) {
            // 从上一块末尾倒着取完整 segment 作重叠前缀，总长不超过 overlapChars。
            val overlap = ArrayList<TranscriptSegment>()
            if (safeOverlap > 0 && previous.isNotEmpty()) {
                var overlapLen = 0
                for (i in previous.indices.reversed()) {
                    val len = previous[i].text.length
                    if (overlapLen + len > safeOverlap) break
                    overlap.add(0, previous[i])
                    overlapLen += len
                }
            }

            val body = ArrayList<TranscriptSegment>()
            var chars = overlap.sumOf { it.text.length }
            while (cursor < segments.size) {
                val seg = segments[cursor]
                val len = seg.text.length
                // body 为空时无条件收下当前 segment：单个 segment 再长也不能拆文本。
                if (body.isNotEmpty() && chars + len > safeMax) break
                body.add(seg)
                chars += len
                cursor++
                if (chars >= safeMax) break
            }

            val combined = overlap + body
            chunks.add(
                TranscriptChunk(
                    index = chunks.size,
                    segments = combined,
                    overlapSegmentCount = overlap.size,
                ),
            )
            previous = combined
        }
        return chunks
    }
}

/** 估算与切块的结果，一次算好供整个总结流程复用（避免边发事件边重复扫描转写文本）。 */
internal data class SummaryPlan(
    val singlePass: Boolean,
    val timestampMode: SummaryTimestampMode,
    val estimatedTokens: Int,
    val contextWindow: Int,
    val maxChunkChars: Int,
    val chunks: List<TranscriptChunk>,
)

/**
 * [VideoSummarizer] 实现：短文本单次总结，长文本 Map-Reduce 分块总结。
 *
 * 事件约定（UI 进度条与流式正文都依赖它）：
 * - `Stage(ESTIMATING_TOKENS, 0f → 1f)`
 * - 单次路径：`Stage(CHUNK_SUMMARIZING, 0f → 1f)`，期间 `Delta` 就是最终正文；
 * - 分块路径：`Stage(CHUNK_SUMMARIZING, i/K)` **每完成一块就发一次**，
 *   之后 `Stage(REDUCING, 0f → 1f)`，期间 `Delta` 是最终正文；
 * - 两条路径都以 `Stage(FINALIZING, 0f → 1f)` 收尾，然后 `Done(doc)`；
 * - 任何失败只发一次 `Failed(error)` 并结束流；取消时 `CancellationException` 原样抛出。
 *
 * 所有 `Delta` 都来自最终正文那一次流式调用，`Done.doc.content` 等于 `Delta` 累积结果。
 * 分块笔记（中间产物）不对外发 Delta：它们不是给用户看的摘要，混进流式正文会让
 * UI 先把一堆「第 N 段笔记」显示出来再被最终总结覆盖，体验更差。
 */
class VideoSummarizerImpl(
    private val provider: AiProvider,
    private val dispatchers: AppDispatchers,
    // 默认用系统时钟；单测可注入固定时间以便断言 SummaryDoc.createdAt 可复现。
    private val clock: () -> Long = { System.currentTimeMillis() },
) : VideoSummarizer {

    override suspend fun summarize(
        video: VideoInfo,
        partIds: List<Long>,
        transcript: Transcript,
        providerConfig: AiProviderConfig,
    ): Flow<SummaryEvent> = flow {
        val disabled = providerConfig.disabledReason
        if (disabled != null) {
            emit(
                SummaryEvent.Failed(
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

        if (transcript.segments.isEmpty()) {
            emit(
                SummaryEvent.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "没有可用的转写内容，无法生成总结",
                        detail = "empty_transcript",
                        retryable = false,
                    ),
                ),
            )
            return@flow
        }

        emit(SummaryEvent.Stage(SummaryStage.ESTIMATING_TOKENS, 0f))
        val plan = withContext(dispatchers.default) { buildPlan(transcript, providerConfig) }
        emit(SummaryEvent.Stage(SummaryStage.ESTIMATING_TOKENS, 1f))
        AppLogger.i(
            TAG,
            "总结规划：估算=${plan.estimatedTokens} tokens，上下文=${plan.contextWindow}，" +
                "单次=${plan.singlePass}，块数=${plan.chunks.size}",
        )

        val content: String? = if (plan.singlePass) {
            summarizeSinglePass(video, transcript, plan, providerConfig)
        } else {
            summarizeMapReduce(video, transcript, plan, providerConfig)
        }
        if (content == null) return@flow

        finalizeAndEmit(video, partIds, transcript, providerConfig, content)
    }.flowOn(dispatchers.io)

    // ------------------------------------------------------------------
    // 估算与规划
    // ------------------------------------------------------------------

    private fun buildPlan(transcript: Transcript, providerConfig: AiProviderConfig): SummaryPlan {
        val mode = timestampModeOf(transcript.segments)
        val contextWindow = (providerConfig.maxContextTokens ?: DEFAULT_CONTEXT_TOKENS)
            .coerceAtLeast(MIN_CONTEXT_TOKENS)

        val rendered = SummaryPrompts.renderSegmentsForSummary(transcript.segments, mode)
        val estimatedTokens = TokenEstimator.estimate(rendered)
        // 提示词开销：system 正文 + 模板/元信息/指令的固定余量（用估算器算，不拍脑袋写 500）。
        val promptOverhead = TokenEstimator.estimate(SummaryPrompts.SUMMARY_SYSTEM) + 400

        val singlePassBudget = (contextWindow * CONTEXT_SAFETY_RATIO).toInt()
        val singlePass = estimatedTokens + promptOverhead < singlePassBudget

        // 分块上限同时受「2000 字」与「上下文 × 0.4」两者约束，上下文很小时按预算缩小。
        val chunkBudgetTokens = (contextWindow * CONTEXT_SAFETY_RATIO).toInt() / 2
        val maxCharsByBudget = TokenEstimator.charsForTokens(chunkBudgetTokens)
        val maxChunkChars = minOf(MAX_CHUNK_CHARS, maxOf(MIN_CHUNK_CHARS, maxCharsByBudget))

        val chunks = if (singlePass) {
            emptyList()
        } else {
            TranscriptChunker.buildChunks(transcript.segments, maxChunkChars, CHUNK_OVERLAP_CHARS)
        }
        return SummaryPlan(
            singlePass = singlePass,
            timestampMode = mode,
            estimatedTokens = estimatedTokens,
            contextWindow = contextWindow,
            maxChunkChars = maxChunkChars,
            chunks = chunks,
        )
    }

    // ------------------------------------------------------------------
    // 单次总结路径
    // ------------------------------------------------------------------

    private suspend fun FlowCollector<SummaryEvent>.summarizeSinglePass(
        video: VideoInfo,
        transcript: Transcript,
        plan: SummaryPlan,
        providerConfig: AiProviderConfig,
    ): String? {
        val block = SummaryPrompts.renderSegmentsForSummary(transcript.segments, plan.timestampMode)
        val messages = listOf(
            AiMessage(ChatRole.SYSTEM, SummaryPrompts.SUMMARY_SYSTEM),
            AiMessage(ChatRole.USER, SummaryPrompts.singleSummaryPrompt(video, plan.timestampMode, block)),
        )
        emit(SummaryEvent.Stage(SummaryStage.CHUNK_SUMMARIZING, 0f))
        val text = streamFinalSummary(providerConfig, messages)
        if (text == null) return null
        emit(SummaryEvent.Stage(SummaryStage.CHUNK_SUMMARIZING, 1f))
        return text
    }

    // ------------------------------------------------------------------
    // 分块 Map-Reduce 路径
    // ------------------------------------------------------------------

    private suspend fun FlowCollector<SummaryEvent>.summarizeMapReduce(
        video: VideoInfo,
        transcript: Transcript,
        plan: SummaryPlan,
        providerConfig: AiProviderConfig,
    ): String? {
        val chunks = plan.chunks
        if (chunks.isEmpty()) {
            emit(
                SummaryEvent.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "转写内容切块失败，无法生成总结",
                        detail = "empty_chunks",
                        retryable = false,
                    ),
                ),
            )
            return null
        }

        emit(SummaryEvent.Stage(SummaryStage.CHUNK_SUMMARIZING, 0f))
        val notes = ArrayList<String>(chunks.size)
        for (chunk in chunks) {
            val note = summarizeChunk(video, chunk, chunks.size, plan, providerConfig)
            if (note == null) return null
            notes.add(note)
            // 每完成一块立刻推一次进度：这是 UI 进度条唯一的数据来源，不能等全部完成才发。
            emit(
                SummaryEvent.Stage(
                    SummaryStage.CHUNK_SUMMARIZING,
                    notes.size.toFloat() / chunks.size.toFloat(),
                ),
            )
        }

        emit(SummaryEvent.Stage(SummaryStage.REDUCING, 0f))

        // 笔记总量仍超上下文时做分层 Reduce（树形两两合并，保持时间顺序）。
        val collapsed = collapseNotesIfNeeded(video, plan, providerConfig, notes)
        if (collapsed == null) return null

        val messages = listOf(
            AiMessage(ChatRole.SYSTEM, SummaryPrompts.SUMMARY_SYSTEM),
            AiMessage(ChatRole.USER, SummaryPrompts.reduceSummaryPrompt(video, plan.timestampMode, collapsed)),
        )
        val text = streamFinalSummary(providerConfig, messages)
        if (text == null) return null
        emit(SummaryEvent.Stage(SummaryStage.REDUCING, 1f))
        return text
    }

    /** 单块摘要（中间产物，不对外发 Delta）。返回 null 表示已经发出 `Failed`。 */
    private suspend fun FlowCollector<SummaryEvent>.summarizeChunk(
        video: VideoInfo,
        chunk: TranscriptChunk,
        chunkCount: Int,
        plan: SummaryPlan,
        providerConfig: AiProviderConfig,
    ): String? {
        val mode = plan.timestampMode
        val overlapBlock = if (chunk.overlap.isNotEmpty()) {
            SummaryPrompts.renderSegmentsForSummary(chunk.overlap, mode)
        } else {
            ""
        }
        val bodyBlock = SummaryPrompts.renderSegmentsForSummary(chunk.body, mode)
        val messages = listOf(
            AiMessage(ChatRole.SYSTEM, SummaryPrompts.CHUNK_SYSTEM),
            AiMessage(
                ChatRole.USER,
                SummaryPrompts.chunkNotesPrompt(
                    video = video,
                    mode = mode,
                    chunkIndex = chunk.index + 1,
                    chunkCount = chunkCount,
                    transcriptBlock = bodyBlock,
                    overlapBlock = overlapBlock,
                ),
            ),
        )
        val request = AiChatRequest(
            messages = messages,
            modelId = providerConfig.modelId,
            temperature = providerConfig.temperature,
            maxOutputTokens = providerConfig.maxOutputTokens,
            // 分块笔记是中间结果，用非流式接口一次取回即可（WorkBuddy 内部也会聚合成整段）。
            stream = false,
        )

        val note: String = try {
            when (val result = provider.chat(providerConfig, request)) {
                is AppResult.Failure -> {
                    AppLogger.w(TAG, "第 ${chunk.index + 1}/$chunkCount 块摘要失败：${result.error.logLine()}")
                    emit(SummaryEvent.Failed(result.error))
                    return null
                }

                is AppResult.Success -> result.data.text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = unexpectedAppError("分块总结失败，请重试", "chunk_exception", e)
            AppLogger.w(TAG, "第 ${chunk.index + 1}/$chunkCount 块摘要异常：${error.logLine()}")
            emit(SummaryEvent.Failed(error))
            return null
        }

        if (note.isBlank()) {
            val error = AppError(
                code = ErrorCode.UNKNOWN,
                message = "模型返回了空的分块摘要，请重试",
                detail = "empty_chunk_note",
                retryable = true,
            )
            AppLogger.w(TAG, "第 ${chunk.index + 1}/$chunkCount 块摘要为空")
            emit(SummaryEvent.Failed(error))
            return null
        }
        return note
    }

    /**
     * 笔记总量超出模型上下文时，按「两两合并」逐层压缩，保持时间顺序。
     *
     * 为什么两两合并：顺序相邻的两块在时间上连续，合并后语义最不容易串；同时层数是
     * O(log K)，不会退化成多轮串行请求。返回 null 表示已经发出 `Failed`。
     */
    private suspend fun FlowCollector<SummaryEvent>.collapseNotesIfNeeded(
        video: VideoInfo,
        plan: SummaryPlan,
        providerConfig: AiProviderConfig,
        notes: List<String>,
    ): List<String>? {
        var current = notes
        val budget = (plan.contextWindow * CONTEXT_SAFETY_RATIO).toInt()
        val overhead = TokenEstimator.estimate(SummaryPrompts.SUMMARY_SYSTEM) + 600

        while (current.size > 1) {
            val joinedTokens = TokenEstimator.estimate(current.joinToString("\n\n"))
            if (joinedTokens + overhead <= budget) break

            val next = ArrayList<String>()
            var i = 0
            while (i < current.size) {
                val pair = current.subList(i, minOf(i + 2, current.size))
                if (pair.size == 1) {
                    next.add(pair[0])
                    i += 2
                    continue
                }
                val block = pair.mapIndexed { idx, note -> "-- 子笔记 ${idx + 1} --\n$note" }
                    .joinToString("\n\n")
                val messages = listOf(
                    AiMessage(ChatRole.SYSTEM, SummaryPrompts.NOTE_MERGE_SYSTEM),
                    AiMessage(ChatRole.USER, SummaryPrompts.mergeNotesPrompt(video, plan.timestampMode, block)),
                )
                val request = AiChatRequest(
                    messages = messages,
                    modelId = providerConfig.modelId,
                    temperature = providerConfig.temperature,
                    maxOutputTokens = providerConfig.maxOutputTokens,
                    stream = false,
                )
                val merged: String = try {
                    when (val result = provider.chat(providerConfig, request)) {
                        is AppResult.Failure -> {
                            AppLogger.w(TAG, "笔记分层合并失败：${result.error.logLine()}")
                            emit(SummaryEvent.Failed(result.error))
                            return null
                        }

                        is AppResult.Success -> result.data.text
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val error = unexpectedAppError("合并分块笔记失败，请重试", "merge_notes_exception", e)
                    AppLogger.w(TAG, "笔记分层合并异常：${error.logLine()}")
                    emit(SummaryEvent.Failed(error))
                    return null
                }
                // 合并结果为空时保留原始子笔记：宁可多占点上下文，也不能把内容丢掉。
                next.add(merged.ifBlank { block })
                i += 2
            }

            // 理论上 pair 合并一定变小；万一没变小就停，避免死循环。
            if (next.size >= current.size) break
            current = next
        }
        return current
    }

    // ------------------------------------------------------------------
    // 最终正文流式生成（Delta 原样透传）
    // ------------------------------------------------------------------

    /**
     * 调 `provider.streamChat` 生成最终正文，并把每个 `Delta` 原样 emit 出去。
     * 返回完整文本；返回 null 表示已经发出 `Failed`。
     */
    private suspend fun FlowCollector<SummaryEvent>.streamFinalSummary(
        providerConfig: AiProviderConfig,
        messages: List<AiMessage>,
    ): String? {
        val request = AiChatRequest(
            messages = messages,
            modelId = providerConfig.modelId,
            temperature = providerConfig.temperature,
            maxOutputTokens = providerConfig.maxOutputTokens,
            stream = true,
        )
        val text = StringBuilder()
        var sawReasoning = false
        var streamError: AppError? = null

        try {
            provider.streamChat(providerConfig, request).collect { event ->
                when (event) {
                    is AiStreamEvent.Delta -> {
                        if (event.text.isNotEmpty()) {
                            text.append(event.text)
                            emit(SummaryEvent.Delta(event.text))
                        }
                    }

                    // 思考过程单独转发，UI 用来展示「正在思考」；不进入最终总结内容。
                    is AiStreamEvent.Reasoning -> {
                        if (event.text.isNotEmpty()) {
                            sawReasoning = true
                            emit(SummaryEvent.Reasoning(event.text))
                        }
                    }

                    is AiStreamEvent.Done -> Unit
                    is AiStreamEvent.Error -> streamError = event.error
                }
            }
        } catch (e: CancellationException) {
            // 用户离开页面必须真的停下来：取消不是错误，原样抛出去。
            throw e
        } catch (e: Exception) {
            streamError = unexpectedAppError("生成总结时发生异常，请重试", "stream_exception", e)
        }

        val error = streamError
        if (error != null) {
            AppLogger.w(TAG, "总结流式生成失败：${error.logLine()}")
            emit(SummaryEvent.Failed(error))
            return null
        }

        val content = text.toString()
        if (content.isBlank()) {
            val empty = AppError(
                code = ErrorCode.UNKNOWN,
                message = if (sawReasoning) {
                    "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考"
                } else {
                    "模型没有返回总结内容，请重试"
                },
                detail = if (sawReasoning) "reasoning_only" else "empty_summary",
                retryable = true,
            )
            AppLogger.w(TAG, "总结流结束但内容为空")
            emit(SummaryEvent.Failed(empty))
            return null
        }
        return content
    }

    // ------------------------------------------------------------------
    // FINALIZING：切章节、编码 JSON、组装 SummaryDoc
    // ------------------------------------------------------------------

    private suspend fun FlowCollector<SummaryEvent>.finalizeAndEmit(
        video: VideoInfo,
        partIds: List<Long>,
        transcript: Transcript,
        providerConfig: AiProviderConfig,
        content: String,
    ) {
        emit(SummaryEvent.Stage(SummaryStage.FINALIZING, 0f))

        val sections = SummarySections.parse(content)
        val sectionsJson = SummarySections.encode(sections)

        val doc = SummaryDoc(
            // 优先用本次解析到的视频 bvid；万一为空退回转写自带的 videoId，保证引用不丢。
            videoId = if (video.bvid.isNotBlank()) video.bvid else transcript.videoId,
            // 用户没指定分 P 时按「总结的就是这一份转写所属的分 P」落库。
            partIds = if (partIds.isNotEmpty()) partIds else listOf(transcript.partId),
            modelLabel = if (providerConfig.displayName.isNotBlank()) {
                providerConfig.displayName
            } else {
                providerConfig.modelId
            },
            content = content,
            sectionsJson = sectionsJson,
            createdAt = clock(),
            promptVersion = SummaryPrompts.PROMPT_VERSION,
            transcriptSource = transcript.source,
        )

        emit(SummaryEvent.Stage(SummaryStage.FINALIZING, 1f))
        emit(SummaryEvent.Done(doc))
    }
}
