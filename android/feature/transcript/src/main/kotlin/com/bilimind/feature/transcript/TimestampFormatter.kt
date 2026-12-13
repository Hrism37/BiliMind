package com.bilimind.feature.transcript

import com.bilimind.core.common.model.TimestampType

/**
 * 时间戳与时长格式化。
 *
 * 单独抽出来、且全部写成**纯函数**，原因有两个：
 * 1. 这些换算（毫秒拆分、小时进位、负数兜底）是最容易写错也最容易回归的地方，
 *    纯函数可以在 JVM 上直接单测，不需要 Robolectric 或 instrumentation；
 * 2. 时间显示的规则必须只有一处。转写页、章节列表、未来的分享文案都要显示时长，
 *    如果每处各写一份，必然出现"59:59 在某些地方写成 60:59"。
 *
 * 与 [TimestampType] 的关系（重要）：本文件的函数只负责"给一个毫秒数怎么显示"，
 * **不决定该不该显示时间**。该不该显示由调用方按 [TimestampType] 判断 ——
 * 见 [hasReliableTimestamps] 和 `TranscriptScreen` 里的注释。
 */
object TimestampFormatter {

    /** 负数按 0 处理：时间轴倒退在数学上无意义，显示 "-00:01" 只会让用户困惑。 */
    private const val ZERO = 0L

    /**
     * 视频播放时间点，形如 `00:59` / `59:59` / `1:00:00` / `12:34:56`。
     *
     * 小时位不补零（`1:00:00` 而不是 `01:00:00`）：B 站播放器就是这么显示的，
     * 用户对照进度条时不需要在脑子里做一次格式转换。分、秒位始终补零。
     *
     * [ms] 为负时按 0 处理。
     */
    fun formatTimestamp(ms: Long): String {
        val safe = if (ms < ZERO) ZERO else ms
        val totalSeconds = safe / 1000L
        val seconds = totalSeconds % 60L
        val totalMinutes = totalSeconds / 60L
        if (totalMinutes >= 60L) {
            val hours = totalMinutes / 60L
            val minutes = totalMinutes % 60L
            return hours.toString() + ":" + pad2(minutes) + ":" + pad2(seconds)
        }
        return pad2(totalMinutes) + ":" + pad2(seconds)
    }

    /**
     * 给人类读的时长，形如 `1 小时 1 分` / `3 分 20 秒` / `20 秒` / `不到 1 秒`。
     *
     * 只取两个量级，不做 `1 小时 2 分 3 秒`：那是计时器该干的事，
     * 而这里说明的是"这段有多长"，两个量级已经足够，再多反而更难一眼读。
     *
     * [ms] 为负时按 0 处理。
     */
    fun formatDurationHuman(ms: Long): String {
        val safe = if (ms < ZERO) ZERO else ms
        val totalSeconds = safe / 1000L
        if (totalSeconds <= 0L) return "不到 1 秒"
        if (totalSeconds >= 3600L) {
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            return if (minutes > 0L) {
                hours.toString() + " 小时 " + minutes + " 分"
            } else {
                hours.toString() + " 小时"
            }
        }
        if (totalSeconds >= 60L) {
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return if (seconds > 0L) {
                minutes.toString() + " 分 " + seconds + " 秒"
            } else {
                minutes.toString() + " 分"
            }
        }
        return totalSeconds.toString() + " 秒"
    }

    /**
     * 该转写是否**真的有可靠时间戳**。
     *
     * 这是防幻觉红线的唯一判定点（docs 要求：没有可靠时间戳时禁止输出 startMs/endMs）。
     * 判定规则刻意写成"只认 SENTENCE_LEVEL"而不是"排除 UNKNOWN"：
     * 将来若 [TimestampType] 增加新成员，在这里会变成编译错误（when 未穷尽），
     * 逼人明确表态"新类型算不算可靠"，而不是被 `else -> true` 悄悄放行。
     *
     * - [TimestampType.SENTENCE_LEVEL]：字幕/ASR 真实返回的句级时间 → 可显示、可跳转。
     * - [TimestampType.CHUNK_LEVEL]：来自音频分块边界，**不是**句子的起止时间。
     *   把它当句级时间显示就是编造精度，所以要显示"第 N 段"。
     * - [TimestampType.UNKNOWN]：完全没有任何时间信息，`startTime` 必为 null。
     */
    fun hasReliableTimestamps(type: TimestampType): Boolean = when (type) {
        TimestampType.SENTENCE_LEVEL -> true
        TimestampType.CHUNK_LEVEL -> false
        TimestampType.UNKNOWN -> false
    }

    private fun pad2(value: Long): String = if (value < 10L) "0" + value else value.toString()
}
