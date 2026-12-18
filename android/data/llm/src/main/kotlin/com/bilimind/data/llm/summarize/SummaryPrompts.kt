package com.bilimind.data.llm.summarize

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.VideoInfo

/**
 * 总结提示词依赖的时间戳精度模式。
 *
 * 为什么单独定义而不是直接用 [TimestampType]：时间戳精度是**逐片段**的，
 * 但提示词是**整次总结**只用一种口径——混着标注会让模型把分块边界时间当成
 * 句级时间输出（docs/01 §7.3 明确禁止）。所以先归并成全转写稿的单一模式。
 */
internal enum class SummaryTimestampMode {
    /** 有真实句级时间戳（[TimestampType.SENTENCE_LEVEL] 且 startTime 非空）。 */
    SENTENCE,

    /** 只有音频分块边界时间（[TimestampType.CHUNK_LEVEL]），不能当句级时间用。 */
    CHUNK,

    /** 完全没有时间信息（[TimestampType.UNKNOWN]）。 */
    NONE,
}

/** 归并整份转写的精度模式。只要有一个真实句级时间，就按句级模式渲染（缺失的片段用「第 N 段」兜底）。 */
internal fun timestampModeOf(segments: List<TranscriptSegment>): SummaryTimestampMode = when {
    segments.any { it.timestampType == TimestampType.SENTENCE_LEVEL && it.startTime != null } ->
        SummaryTimestampMode.SENTENCE

    segments.any { it.timestampType == TimestampType.CHUNK_LEVEL && it.startTime != null } ->
        SummaryTimestampMode.CHUNK

    else -> SummaryTimestampMode.NONE
}

/**
 * 把毫秒格式化成 `[HH:MM:SS]` 形式的时间文本（不含方括号）。
 *
 * 统一用 `HH:MM:SS` 而不是「不足 1 小时就 `MM:SS`」：总结与对话两处的引用、
 * 片段 chip 跳转、日志排查都按同一个形状比对，少一种分支就少一类对不上的 bug。
 */
internal fun formatTimestamp(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val s = totalSeconds % 60L
    return h.toString().padStart(2, '0') +
        ":" + m.toString().padStart(2, '0') +
        ":" + s.toString().padStart(2, '0')
}

/** 把任意非预期异常包成可展示的 [AppError]，保留 detail 供排查（已由日志层统一脱敏）。 */
internal fun unexpectedAppError(message: String, detail: String, cause: Throwable): AppError = AppError(
    code = ErrorCode.UNKNOWN,
    message = message,
    detail = detail + ": " + (cause.message ?: cause::class.java.simpleName),
    retryable = true,
    cause = cause,
)

/**
 * 总结与对话的提示词常量与拼接函数。
 *
 * 为什么集中在这个文件：提示词是产品行为的一部分（防幻觉纪律、时间戳口径、
 * 引用编号规则都写死在文字里），散落在引擎逻辑里改一句就会漏改另一句；
 * 集中放置便于随 [SummaryPrompts.PROMPT_VERSION] 一起做版本追溯。
 */
internal object SummaryPrompts {

    /**
     * 提示词版本号，随 [com.bilimind.core.common.model.SummaryDoc.promptVersion] 落库。
     * 改任何一段提示词文字都应递增它，否则历史总结无法区分是哪版提示词产出的。
     */
    const val PROMPT_VERSION: String = "v1"

    /**
     * 总结主提示词（单次总结与最终 Reduce 共用）。
     *
     * 每条纪律都对应一个已知失败模式，不是凑字数：
     * - 第 1 条（不得引入视频未提及内容）是 docs/01 §7.3 的防幻觉底线；
     * - 第 2 条针对 ASR/字幕的同音错字，避免模型「顺手纠正」成原文没有的事实；
     * - 第 4/5 条的固定二级标题是 sectionsJson 能被稳定解析出章节的前提。
     */
    val SUMMARY_SYSTEM: String = """
        你是 BiliMind 的视频转写稿总结助手，负责把视频转写稿整理成结构化中文总结。以下纪律不可违反：
        1. 只能依据用户消息中给出的转写文本作答，不得引入视频未提及的信息，也不得凭常识补全数字、人名、时间或结论。
        2. 转写文本来自语音识别或自动字幕，可能有同音错字、断句错误与口语重复。遇到明显识别错误时按最保守的字面含义转述，不要编造原意；确实无法理解的内容写「转写不清」，但不要漏掉可读的事实。
        3. 全程使用简体中文；输出 Markdown，不要寒暄、不要解释你在做什么、不要出现「以下是总结」之类的开场白。
        4. 最终总结必须严格包含以下二级标题，顺序与文字都不要改动；某节确实没有内容就写「无」，不要删掉标题：
        ## 一句话概括
        ## 内容概览
        ## 章节拆解
        ## 关键论据
        ## 结论
        ## 值得进一步研究的问题
        5. 「一句话概括」只写一句话；「内容概览」写 200-400 字连贯段落；「章节拆解」下用 `### 章节标题` 逐个列章节，章节内用 `- ` 列要点，章节顺序必须与视频时间顺序一致，绝不能按重要性重排。
    """.trimIndent()

    /** 分块笔记提示词。分块只是中间产物，所以只要求可合并的要点列表，不要求最终章节结构。 */
    val CHUNK_SYSTEM: String = """
        你是 BiliMind 的视频转写稿分块笔记助手。硬性纪律：
        1. 只能依据给定文本整理，不得引入文本中没有的信息。
        2. 转写来自语音识别，可能有同音错字；理解不确定时按保守的字面含义处理，不要编造。
        3. 使用简体中文；只输出 Markdown 要点列表，不要开场白、不要评价、不要总结陈词。
    """.trimIndent()

    /** 分层 Reduce 的笔记合并提示词（只有笔记总量仍超上下文时才用到）。 */
    val NOTE_MERGE_SYSTEM: String = """
        你是 BiliMind 的视频转写稿笔记合并助手。硬性纪律：
        1. 只能合并给定笔记中已有的信息，不得补充笔记之外的内容。
        2. 使用简体中文；只输出 Markdown 要点列表，按输入顺序组织，不要开场白。
        3. 相同要点合并去重，但不得丢弃任何一条独有信息。
    """.trimIndent()

    /**
     * 视频对话的 system 提示词。
     *
     * 第 1 条（只根据片段回答）与第 2 条（通用知识必须标注）来自 docs/01 §8.2 的回答纪律；
     * 第 3 条要求引用编号，是 UI 把回答里的 [1] 映射回可点击片段 chip 的依据；
     * 第 5 条不编造时间戳，对应「不能把分块时间写成句级时间」的同一类约束。
     */
    val CHAT_SYSTEM: String = """
        你是 BiliMind 的视频对话助手，帮助用户理解他们正在看的 B 站视频。回答纪律（必须遵守）：
        1. 只能根据用户消息里【视频转写片段】提供的内容回答关于视频的问题；片段中没有提到的，必须明确回答「视频中未提及」，不得猜测、不得编造视频内容。
        2. 如果确实需要用你自己的通用知识补充，必须在补充内容前标注「（补充：来自通用知识，非视频内容）」，把视频内容与外部知识区分开。
        3. 引用视频内容时，在句末用方括号标注片段编号，例如 [1] 或 [1][3]；编号必须对应【视频转写片段】里的序号，不要引用不存在的编号。
        4. 使用简体中文，直接回答，不要复述问题，不要寒暄；转写文本来自语音识别，可能有同音错字，理解不确定时按保守字面含义处理。
        5. 不要编造时间戳：回答中只能提及片段里明确给出的时间。
    """.trimIndent()

    /** 视频元信息块。简介只取前 200 字，避免把大段简介也塞进上下文。 */
    fun videoMeta(video: VideoInfo): String = buildString {
        appendLine("【视频信息】")
        appendLine("标题：${video.title.ifBlank { "（无标题）" }}")
        appendLine("UP主：${video.ownerName.ifBlank { "（未知）" }}")
        appendLine("时长：${formatTimestamp(video.durationMs)}")
        if (video.desc.isNotBlank()) {
            appendLine("简介：${video.desc.take(200)}")
        }
    }

    /** 按时间戳精度给出的统一口径说明，单次总结 / 分块 / Reduce 三处共用，避免各写各的。 */
    fun timestampInstruction(mode: SummaryTimestampMode): String = when (mode) {
        SummaryTimestampMode.SENTENCE ->
            "时间戳可靠：转写行首的 `[HH:MM:SS]` 是真实句级时间，引用或标注时间时只能使用这些时间，不要自己编造。"

        SummaryTimestampMode.CHUNK ->
            "只有音频分块边界时间、没有句级时间戳：不要输出任何具体时间；需要定位时写「第 N 段」。"

        SummaryTimestampMode.NONE ->
            "转写文本没有任何时间信息：不要输出任何时间或时间戳；需要定位时写「第 N 段」。"
    }

    /** 单次总结（短文本）的用户提示词。 */
    fun singleSummaryPrompt(
        video: VideoInfo,
        mode: SummaryTimestampMode,
        transcriptBlock: String,
    ): String = buildString {
        appendLine(videoMeta(video))
        appendLine(timestampInstruction(mode))
        appendLine("请严格按系统要求的结构总结下面这段完整的视频转写稿。")
        appendLine("【转写文本】")
        appendLine("---")
        appendLine(transcriptBlock)
        appendLine("---")
    }

    /**
     * 分块笔记的用户提示词。
     *
     * @param overlapBlock 与上一块重叠的衔接片段（仅作上下文，不参与本块记录）。
     */
    fun chunkNotesPrompt(
        video: VideoInfo,
        mode: SummaryTimestampMode,
        chunkIndex: Int,
        chunkCount: Int,
        transcriptBlock: String,
        overlapBlock: String,
    ): String = buildString {
        appendLine(videoMeta(video))
        appendLine("这是整段视频转写稿的第 $chunkIndex / $chunkCount 块（按时间先后切分）。")
        appendLine(timestampInstruction(mode))
        appendLine("请把本块转写整理成要点笔记，供后续合并总结：")
        appendLine("- 第一行写「本段主题：……」")
        appendLine("- 用「- 」逐条列出关键事实、观点、论据、例子、数字、专有名词与结论，保持时间先后顺序")
        appendLine("- 不要写与本块内容无关的空话，不要输出最终总结的结构标题")
        if (overlapBlock.isNotBlank()) {
            appendLine()
            appendLine("下面「重叠片段」只是与上一块衔接的上下文，不要重复记录它的内容，只记录「本块正文」。")
            appendLine("【重叠片段（仅衔接，不要重复总结）】")
            appendLine(overlapBlock)
        }
        appendLine()
        appendLine("【本块正文】")
        appendLine("---")
        appendLine(transcriptBlock)
        appendLine("---")
    }

    /** 最终 Reduce 的用户提示词：按顺序拼接各块笔记，不重排（docs/01 §7.2）。 */
    fun reduceSummaryPrompt(
        video: VideoInfo,
        mode: SummaryTimestampMode,
        notes: List<String>,
    ): String = buildString {
        appendLine(videoMeta(video))
        appendLine(timestampInstruction(mode))
        appendLine("下面是把该视频转写稿按时间顺序切块后得到的 ${notes.size} 段要点笔记，已按时间先后排列，禁止重排：")
        notes.forEachIndexed { index, note ->
            appendLine()
            appendLine("【第 ${index + 1} 段笔记】")
            appendLine(note)
        }
        appendLine()
        appendLine("请把这些笔记合并成最终的视频总结，严格按系统要求的二级标题结构输出：")
        appendLine("- 章节必须按笔记的先后顺序（即视频时间顺序）组织，绝不能按重要性重排")
        appendLine("- 相同要点合并去重，但不得遗漏任何一段笔记中的独有信息")
        appendLine("- 只能使用笔记中出现的信息，不得补充笔记之外的内容")
        appendLine("- 最终总结里不要出现「笔记」「本段笔记」之类的字样")
        if (mode == SummaryTimestampMode.SENTENCE) {
            appendLine("- 时间只能沿用笔记里已出现的 `[HH:MM:SS]` 标记，不要编造新时间")
        }
    }

    /** 分层 Reduce 的子笔记合并提示词。 */
    fun mergeNotesPrompt(
        video: VideoInfo,
        mode: SummaryTimestampMode,
        notesBlock: String,
    ): String = buildString {
        appendLine(videoMeta(video))
        appendLine(timestampInstruction(mode))
        appendLine("下面是一组按时间顺序排列的子笔记，请合并成一份更紧凑的要点笔记：保留时间先后顺序，不重排、不丢弃独有信息：")
        appendLine()
        appendLine(notesBlock)
    }

    /**
     * 把片段渲染成给模型看的转写文本块。
     *
     * - SENTENCE 模式：有真实句级时间的行加 `[HH:MM:SS]`；个别缺失时间的行退化成「第 N 段」，
     *   绝不给它编一个时间；
     * - CHUNK 模式：只给「第 N 段」，不暴露分块边界时间（docs/01 §7.3）；
     * - NONE 模式：只给文本。
     */
    fun renderSegmentsForSummary(
        segments: List<TranscriptSegment>,
        mode: SummaryTimestampMode,
    ): String = segments.joinToString("\n") { segment ->
        val text = segment.text.trim().replace('\n', ' ')
        when (mode) {
            SummaryTimestampMode.SENTENCE -> {
                val start = segment.startTime
                if (start != null && segment.timestampType == TimestampType.SENTENCE_LEVEL) {
                    "[${formatTimestamp(start)}] $text"
                } else {
                    "第${segment.orderIndex + 1}段：$text"
                }
            }

            SummaryTimestampMode.CHUNK -> "第${segment.orderIndex + 1}段：$text"
            SummaryTimestampMode.NONE -> text
        }
    }
}
