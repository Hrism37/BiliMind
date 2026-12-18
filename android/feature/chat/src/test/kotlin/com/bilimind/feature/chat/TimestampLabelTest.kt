package com.bilimind.feature.chat

import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TimestampType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [labelFor] / [formatClock] 的纯函数单测。
 *
 * 为什么值得测：
 * 1. **防伪造时间戳红线**：引用片段只有在 `timestampType != UNKNOWN` 且 `startTime != null`
 *    时才允许显示 `mm:ss`；`UNKNOWN` 即使带了 `startTime` 也必须返回 null（回归锁死）。
 * 2. `mm:ss` 的截断/补零/不回绕边界很容易被「顺手改成 hh:mm:ss」时改坏。
 */
class TimestampLabelTest {

    private fun segment(
        startTime: Long?,
        timestampType: TimestampType = TimestampType.SENTENCE_LEVEL,
    ) = RetrievedSegment(
        segmentId = "seg-1",
        startTime = startTime,
        endTime = startTime?.plus(3_000L),
        text = "示例转写片段",
        score = 0.9,
        timestampType = timestampType,
    )

    // --- labelFor：时间可信性闸口 ---------------------------------------------

    @Test
    fun labelFor_sentenceLevel_withStartTime_formatsMmSs() {
        assertEquals("01:05", labelFor(segment(65_000L)))
    }

    @Test
    fun labelFor_unknownTimestampType_returnsNull_evenWhenStartTimePresent() {
        // 回归用例：UNKNOWN 表示「时间来源不可信」（例如历史会话 JSON 没写 timestampType）。
        // 即使 startTime 有数字也绝不能显示时间，否则等于替模型编造时间戳。
        assertNull(labelFor(segment(65_000L, TimestampType.UNKNOWN)))
        assertNull(labelFor(segment(0L, TimestampType.UNKNOWN)))
    }

    @Test
    fun labelFor_unknownTimestampType_andNullStartTime_returnsNull() {
        assertNull(labelFor(segment(null, TimestampType.UNKNOWN)))
    }

    @Test
    fun labelFor_chunkLevel_withStartTime_showsChunkBoundaryClock() {
        // CHUNK_LEVEL 是音频分块边界而非句级时间：契约允许展示（!= UNKNOWN），
        // 但分块粒度由调用方用 TimestampType 自行区分；这里锁住「不按 UNKNOWN 处理」。
        assertEquals("60:00", labelFor(segment(3_600_000L, TimestampType.CHUNK_LEVEL)))
    }

    @Test
    fun labelFor_sentenceLevel_withNullStartTime_returnsNull() {
        assertNull(labelFor(segment(null, TimestampType.SENTENCE_LEVEL)))
    }

    @Test
    fun labelFor_negativeStartTime_returnsNull() {
        // 负时间在时间轴上无意义，不能显示成 "-00:01" 或回绕成 "00:00" 误导定位。
        assertNull(labelFor(segment(-1L, TimestampType.SENTENCE_LEVEL)))
        assertNull(labelFor(segment(-86_400_000L, TimestampType.SENTENCE_LEVEL)))
    }

    @Test
    fun labelFor_zeroStartTime_returnsZeroClock() {
        assertEquals("00:00", labelFor(segment(0L, TimestampType.SENTENCE_LEVEL)))
    }

    // --- formatClock：mm:ss 边界 ----------------------------------------------

    @Test
    fun formatClock_zeroAndSubSecond() {
        assertEquals("00:00", formatClock(0L))
        assertEquals("00:00", formatClock(999L))
    }

    @Test
    fun formatClock_truncatesMillisNotRounds() {
        // 与转写页的显示口径一致：只显示「已经过去的整秒」，不四舍五入。
        assertEquals("00:59", formatClock(59_999L))
        assertEquals("01:00", formatClock(60_000L))
    }

    @Test
    fun formatClock_padsMinutesToTwoDigits() {
        assertEquals("02:05", formatClock(125_000L))
        assertEquals("09:09", formatClock(549_000L))
    }

    @Test
    fun formatClock_doesNotWrapIntoHours() {
        // 固定 mm:ss：分钟位不回绕（超过 1 小时显示 60:00 等），与转写页 hh 格式刻意区分。
        assertEquals("59:59", formatClock(3_599_000L))
        assertEquals("60:00", formatClock(3_600_000L))
        assertEquals("61:01", formatClock(3_661_000L))
    }

    @Test
    fun formatClock_negativeIsClampedToZero() {
        assertEquals("00:00", formatClock(-1L))
        assertEquals("00:00", formatClock(-86_400_000L))
    }
}
