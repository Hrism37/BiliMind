package com.bilimind.feature.transcript

import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TimestampType

/**
 * 转写稿导出：纯文本 / TXT / SRT / VTT。
 *
 * 为什么单独抽成纯函数对象：
 * 1. 导出内容的格式（尤其是时间码毫秒位、空行分隔、序号）最容易被播放器/字幕软件挑刺，
 *    纯函数能在 JVM 上直接单测，不依赖 Android；
 * 2. 防幻觉红线必须只在**一处**判定：只有 [TimestampType.SENTENCE_LEVEL] 且
 *    `startTime != null` 的段才是真实时间。`CHUNK_LEVEL` 的 `startTime` 是音频分块边界，
 *    不是句子的起止时间，**不能**当成句级时间写进 SRT/VTT/段首时间戳。
 *    界面上与此对应的判断是 `TranscriptUiState.reliableTimestamps`。
 *
 * 所有输出都按 `orderIndex` 稳定排序：仓库返回的列表顺序不保证可靠，
 * 而字幕时间轴必须单调递增，否则会被播放器拒绝或错位。
 */
object TranscriptExport {

    /** TXT 顶部标题行前缀。中文硬编码先集中在这里，TODO: 后续抽取到字符串资源。 */
    private const val TXT_TITLE_PREFIX = "视频转写："

    /** SRT/VTT 单个 cue 文本里不允许出现裸换行（空行会被当成 cue 结束），替换成空格。 */
    private fun sanitizeCueText(text: String): String =
        text.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim()

    /**
     * 段落的「真实句级起始时间」；不满足条件返回 null。
     *
     * 这是防幻觉判定的唯一入口：`SENTENCE_LEVEL` + 非空 `startTime` 缺一不可。
     * 负数按 0 处理（时间轴倒退无意义，交给 [TimestampFormatter] 兜底）。
     */
    private fun realStartMs(segment: TranscriptSegment): Long? {
        if (segment.timestampType != TimestampType.SENTENCE_LEVEL) return null
        return segment.startTime
    }

    /**
     * 纯文本：每段一行；有真实时间戳时行首加 `[mm:ss] `（≥1 小时为 `[h:mm:ss] `），
     * 没有则只输出正文。`CHUNK_LEVEL` / `UNKNOWN` 一律**不加**时间前缀。
     */
    fun toPlainText(segments: List<TranscriptSegment>): String =
        segments.sortedBy { it.orderIndex }.joinToString("\n") { segment ->
            val startMs = realStartMs(segment)
            if (startMs != null) {
                "[" + TimestampFormatter.formatTimestamp(startMs) + "] " + segment.text
            } else {
                segment.text
            }
        }

    /**
     * TXT 全文：顶部标题行 `视频转写：<videoId>`，空一行后接 [toPlainText]。
     * 正文为空时仍保留标题行，避免导出出「空文件」让用户以为导出失败。
     */
    fun toTxt(transcript: Transcript): String {
        val body = toPlainText(transcript.segments)
        val header = TXT_TITLE_PREFIX + transcript.videoId
        return if (body.isEmpty()) header + "\n" else header + "\n\n" + body + "\n"
    }

    /**
     * 是否可导出带时间轴的字幕（SRT/VTT）。
     *
     * 与 [toSrt] / [toVtt] 的返回 null 条件严格一致：至少存在一段
     * `SENTENCE_LEVEL` 且 `startTime != null` 且正文非空的段。
     * 界面用它在打开菜单前判断菜单项是否可用，避免为了「能不能导出」先拼一整份 SRT。
     */
    fun hasExportableSentences(transcript: Transcript): Boolean =
        transcript.segments.any { segment ->
            segment.timestampType == TimestampType.SENTENCE_LEVEL &&
                segment.startTime != null &&
                segment.text.isNotBlank()
        }

    /**
     * SRT 字幕。
     *
     * 硬约束：只有 `SENTENCE_LEVEL`（且 `startTime != null`）的段会进入结果；
     * `CHUNK_LEVEL` / `UNKNOWN` 段**绝不出现**。若过滤后一段都没有，返回 null，
     * 调用方据此禁用菜单项——宁可不导出，也不能把分块时间伪装成句级时间。
     *
     * 时间码格式 `HH:MM:SS,mmm`（SRT 用逗号做毫秒分隔）。
     */
    fun toSrt(transcript: Transcript): String? {
        val cues = timedCues(transcript.segments)
        if (cues.isEmpty()) return null
        val builder = StringBuilder()
        cues.forEachIndexed { index, cue ->
            builder.append(index + 1).append('\n')
            builder.append(formatClockTime(cue.startMs, ',')).append(" --> ")
                .append(formatClockTime(cue.endMs, ',')).append('\n')
            builder.append(sanitizeCueText(cue.text)).append('\n')
            // 最后一个 cue 后不补多余空行；cue 之间用空行分隔（SRT 规范）。
            if (index != cues.lastIndex) builder.append('\n')
        }
        return builder.toString()
    }

    /**
     * WebVTT 字幕。
     *
     * 与 [toSrt] 同样的硬约束（只导出 `SENTENCE_LEVEL` 段，否则返回 null）；
     * 首行固定 `WEBVTT`，时间码格式 `HH:MM:SS.mmm`（VTT 用点号做毫秒分隔）。
     * 不写 cue 序号：序号是可选的，略去可减少「序号与时间轴不同步」的风险。
     */
    fun toVtt(transcript: Transcript): String? {
        val cues = timedCues(transcript.segments)
        if (cues.isEmpty()) return null
        val builder = StringBuilder("WEBVTT\n")
        cues.forEach { cue ->
            builder.append('\n')
            builder.append(formatClockTime(cue.startMs, '.')).append(" --> ")
                .append(formatClockTime(cue.endMs, '.')).append('\n')
            builder.append(sanitizeCueText(cue.text)).append('\n')
        }
        return builder.toString()
    }

    /** 一条时间轴 cue 的内部表示（毫秒）。 */
    private data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /**
     * 只从可靠段（`SENTENCE_LEVEL` + 非空 `startTime` + 非空正文）构造 cue。
     *
     * 结束时间处理（都是为了「不编造精度」）：
     * - 有 `endTime` 且 ≥ start → 用真实 `endTime`；
     * - 否则用**下一段的真实 start**（相邻句的起点是客观存在的）；
     * - 再没有就用 start 自身（零时长，绝不凭空加一个「1 秒」之类的假时长）。
     */
    private fun timedCues(segments: List<TranscriptSegment>): List<Cue> {
        val reliable = segments
            .filter { segment ->
                segment.timestampType == TimestampType.SENTENCE_LEVEL &&
                    segment.startTime != null &&
                    segment.text.isNotBlank()
            }
            .sortedBy { it.orderIndex }
        if (reliable.isEmpty()) return emptyList()
        return reliable.mapIndexed { index, segment ->
            val startMs = (segment.startTime ?: 0L).coerceAtLeast(0L)
            val declaredEnd = segment.endTime?.takeIf { it >= startMs }
            val nextStart = reliable.getOrNull(index + 1)?.startTime
                ?.takeIf { it >= startMs }
            val endMs = declaredEnd ?: nextStart ?: startMs
            Cue(startMs = startMs, endMs = endMs, text = segment.text)
        }
    }

    /**
     * 把毫秒格式化为 `HH:MM:SS,mmm`（SRT）或 `HH:MM:SS.mmm`（VTT）。
     * 小时位始终补到两位；负数按 0 处理。
     */
    private fun formatClockTime(ms: Long, fractionSeparator: Char): String {
        val safe = if (ms < 0L) 0L else ms
        val totalSeconds = safe / 1000L
        val millis = safe % 1000L
        val seconds = totalSeconds % 60L
        val totalMinutes = totalSeconds / 60L
        val minutes = totalMinutes % 60L
        val hours = totalMinutes / 60L
        return pad2(hours) + ":" + pad2(minutes) + ":" + pad2(seconds) +
            fractionSeparator + pad3(millis)
    }

    private fun pad2(value: Long): String = if (value < 10L) "0" + value else value.toString()

    private fun pad3(value: Long): String = when {
        value < 10L -> "00" + value
        value < 100L -> "0" + value
        else -> value.toString()
    }
}
