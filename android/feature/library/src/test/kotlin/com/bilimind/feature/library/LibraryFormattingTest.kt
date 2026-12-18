package com.bilimind.feature.library

import com.bilimind.core.common.model.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [formatDuration] 与 [buildMetaLine] 的纯逻辑单测。
 *
 * 重点覆盖边界：0、不足 1 秒的毫秒截断、跨分钟/小时、负数（上游异常数据），
 * 以及元信息行在 UP 主缺失、时长未知时的省略规则（不能出现以「 · 」开头的串）。
 */
class LibraryFormattingTest {

    @Test
    fun formatDuration_zero_isZeroMinutesSeconds() {
        assertEquals("00:00", formatDuration(0L))
    }

    @Test
    fun formatDuration_truncatesMilliseconds() {
        // 42.999 秒按 42 秒显示（截断而不是四舍五入），与播放器时长习惯一致。
        assertEquals("00:42", formatDuration(42_999L))
    }

    @Test
    fun formatDuration_minutesAndSeconds() {
        assertEquals("03:25", formatDuration(205_000L))
    }

    @Test
    fun formatDuration_exactHour_includesHoursField() {
        assertEquals("1:00:00", formatDuration(3_600_000L))
        assertEquals("2:05:09", formatDuration(7_509_000L))
    }

    @Test
    fun formatDuration_negative_isTreatedAsZero() {
        assertEquals("00:00", formatDuration(-1_000L))
    }

    @Test
    fun buildMetaLine_joinsOwnerAndDuration() {
        val v = video(ownerName = "某位UP主", durationMs = 205_000L)
        assertEquals("某位UP主 · 03:25", buildMetaLine(v))
    }

    @Test
    fun buildMetaLine_blankOwner_isSkipped() {
        val v = video(ownerName = "   ", durationMs = 205_000L)
        // 不应出现「 · 03:25」这种以分隔符开头的串。
        assertEquals("03:25", buildMetaLine(v))
    }

    @Test
    fun buildMetaLine_unknownDuration_isSkipped() {
        val v = video(ownerName = "某位UP主", durationMs = 0L)
        // 时长为 0 表示上游未取到，不显示 00:00（否则用户会以为视频是空文件）。
        assertEquals("某位UP主", buildMetaLine(v))
    }

    @Test
    fun buildMetaLine_noOwnerAndUnknownDuration_isEmpty() {
        val v = video(ownerName = "", durationMs = 0L)
        assertEquals("", buildMetaLine(v))
    }

    private fun video(ownerName: String, durationMs: Long): VideoInfo = VideoInfo(
        bvid = "BV1",
        aid = 0L,
        title = "测试视频",
        ownerName = ownerName,
        coverUrl = null,
        desc = "",
        durationMs = durationMs,
        parts = emptyList(),
        subtitleTracks = emptyList(),
        fetchedAt = 0L,
    )
}
