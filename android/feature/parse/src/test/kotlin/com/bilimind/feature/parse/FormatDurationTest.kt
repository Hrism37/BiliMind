package com.bilimind.feature.parse

import org.junit.Assert.assertEquals
import org.junit.Test

/** [formatDuration] 的单测：时长显示错了会让用户误判视频长度，值得钉住。 */
class FormatDurationTest {

    @Test
    fun `不足一分钟`() {
        assertEquals("00:05", formatDuration(5_000L))
    }

    @Test
    fun `分秒`() {
        assertEquals("03:25", formatDuration(205_000L))
    }

    @Test
    fun `整分钟补零`() {
        assertEquals("02:00", formatDuration(120_000L))
    }

    @Test
    fun `超过一小时带小时段`() {
        assertEquals("1:02:03", formatDuration(3_723_000L))
    }

    @Test
    fun `零与负数都显示为 00 00`() {
        // 上游「获取失败」用 0 表示，负数说明数据有问题；
        // 两者都显示 00:00，而不是把负数原样打出来。
        assertEquals("00:00", formatDuration(0L))
        assertEquals("00:00", formatDuration(-1L))
        assertEquals("00:00", formatDuration(-999_999L))
    }

    @Test
    fun `毫秒被截断而不是四舍五入`() {
        // 显示 00:01 时视频已经播了 1.9 秒，四舍五入会把剩余时间说得比实际短。
        assertEquals("00:01", formatDuration(1_999L))
    }
}
