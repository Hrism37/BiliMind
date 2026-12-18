package com.bilimind.feature.transcript

import com.bilimind.core.common.model.TimestampType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TimestampFormatter] 的纯函数单测。
 *
 * 为什么值得单独测：
 * 1. 时间显示是最容易被"顺手改坏"的地方（59:59 进位、小时补零、负数兜底），
 *    而这些错误一旦出现在转写页，用户会直接对照进度条发现「时间对不上」；
 * 2. 防幻觉红线 `hasReliableTimestamps` 必须锁死：只有 `SENTENCE_LEVEL` 才算可靠，
 *    `CHUNK_LEVEL` / `UNKNOWN` 必须返回 false，否则界面会编造句级时间精度。
 */
class TimestampFormatterTest {

    // --- formatTimestamp：题目给定的基准用例 ---------------------------------

    @Test
    fun formatTimestamp_zero_isZeroTwoDigits() {
        assertEquals("00:00", TimestampFormatter.formatTimestamp(0L))
    }

    @Test
    fun formatTimestamp_59Seconds_staysUnderOneMinute() {
        assertEquals("00:59", TimestampFormatter.formatTimestamp(59_000L))
    }

    @Test
    fun formatTimestamp_59Minutes59Seconds_noHourCarryBug() {
        assertEquals("59:59", TimestampFormatter.formatTimestamp(3_599_000L))
    }

    @Test
    fun formatTimestamp_exactlyOneHour_usesOneDigitHour() {
        assertEquals("1:00:00", TimestampFormatter.formatTimestamp(3_600_000L))
    }

    @Test
    fun formatTimestamp_oneHourOneMinuteOneSecond() {
        assertEquals("1:01:01", TimestampFormatter.formatTimestamp(3_661_000L))
    }

    // --- formatTimestamp：进位与截断边界 -------------------------------------

    @Test
    fun formatTimestamp_millisecondsAreTruncatedNotRounded() {
        // 999ms 仍然是 00:00：界面显示的是"已经过去了多少整秒"，
        // 四舍五入会在 59.6s 处显示成 01:00（时间戳跳过了真实区间）。
        assertEquals("00:00", TimestampFormatter.formatTimestamp(999L))
        assertEquals("00:59", TimestampFormatter.formatTimestamp(59_999L))
        // 59 分 59.999 秒仍属于 59 分这一档，不能提前进位成 1:00:00；
        // 真正的整小时是 3_600_000ms，见下一个断言。
        assertEquals("59:59", TimestampFormatter.formatTimestamp(3_599_999L))
        assertEquals("1:00:00", TimestampFormatter.formatTimestamp(3_600_000L))
    }

    @Test
    fun formatTimestamp_multiHour_boundary() {
        // 10 小时整：小时位不补零，12 小时 34 分 56 秒。
        assertEquals("10:00:00", TimestampFormatter.formatTimestamp(36_000_000L))
        assertEquals("12:34:56", TimestampFormatter.formatTimestamp(((12L * 60L + 34L) * 60L + 56L) * 1000L))
    }

    @Test
    fun formatTimestamp_negative_isClampedToZero() {
        // 负时间在时间轴上无意义；显示 "-00:01" 只会让用户困惑。
        assertEquals("00:00", TimestampFormatter.formatTimestamp(-1L))
        assertEquals("00:00", TimestampFormatter.formatTimestamp(-86_400_000L))
    }

    @Test
    fun formatTimestamp_beyond99Hours_stillStable() {
        // 超大值：>99 小时时小时位自然变成三位数，不能截断或溢出成负数。
        assertEquals("100:00:00", TimestampFormatter.formatTimestamp(360_000_000L))
        assertEquals("1000:00:00", TimestampFormatter.formatTimestamp(3_600_000_000L))
    }

    // --- formatDurationHuman --------------------------------------------------

    @Test
    fun formatDurationHuman_subSecondAndZero() {
        assertEquals("不到 1 秒", TimestampFormatter.formatDurationHuman(0L))
        assertEquals("不到 1 秒", TimestampFormatter.formatDurationHuman(999L))
        // 负数按 0 处理，与 formatTimestamp 一致。
        assertEquals("不到 1 秒", TimestampFormatter.formatDurationHuman(-5_000L))
    }

    @Test
    fun formatDurationHuman_secondsOnly() {
        assertEquals("1 秒", TimestampFormatter.formatDurationHuman(1_000L))
        assertEquals("20 秒", TimestampFormatter.formatDurationHuman(20_000L))
    }

    @Test
    fun formatDurationHuman_minutes_takesTwoMagnitudes() {
        assertEquals("3 分 20 秒", TimestampFormatter.formatDurationHuman(200_000L))
        // 整分钟不显示"0 秒"。
        assertEquals("3 分", TimestampFormatter.formatDurationHuman(180_000L))
    }

    @Test
    fun formatDurationHuman_oneHourOneMinute() {
        assertEquals("1 小时 1 分", TimestampFormatter.formatDurationHuman(3_660_000L))
    }

    @Test
    fun formatDurationHuman_wholeHour_omitsZeroMinutes() {
        assertEquals("2 小时", TimestampFormatter.formatDurationHuman(7_200_000L))
        // 小时 + 秒（不足 1 分）：只取两个量级，秒被舍去（不做计时器式的三段）。
        assertEquals("1 小时", TimestampFormatter.formatDurationHuman(3_659_000L))
    }

    @Test
    fun formatDurationHuman_beyond99Hours_stillStable() {
        assertEquals("100 小时", TimestampFormatter.formatDurationHuman(360_000_000L))
        assertEquals("100 小时 30 分", TimestampFormatter.formatDurationHuman(361_800_000L))
    }

    // --- hasReliableTimestamps：防幻觉红线的回归锁 ----------------------------

    @Test
    fun hasReliableTimestamps_onlySentenceLevelIsReliable() {
        // 只有真实句级时间才允许显示/跳转；CHUNK_LEVEL 是音频分块边界，
        // UNKNOWN 完全没有时间信息。两者都必须为 false。
        assertTrue(TimestampFormatter.hasReliableTimestamps(TimestampType.SENTENCE_LEVEL))
        assertFalse(TimestampFormatter.hasReliableTimestamps(TimestampType.CHUNK_LEVEL))
        assertFalse(TimestampFormatter.hasReliableTimestamps(TimestampType.UNKNOWN))
    }
}
