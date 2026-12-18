package com.bilimind.app.pipeline

import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.data.asr.AsrTimedSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 转写组装纯函数的边界测试：时间换算、可信度降级、重叠去重、source/model 标签。
 *
 * 这些函数是「不伪造时间戳」红线的实际落点，单测直接钉住每条降级规则；
 * 管线级行为在 [TranscribePipelineTest] 里覆盖。
 */
class TranscribeMappingTest {

    // ---------- toGlobalTimeRange ----------

    @Test
    fun `绝对时间直接保留且不重复加块偏移`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val range = requireNotNull(toGlobalTimeRange(62_000L, 63_500L, chunk)) { "绝对时间应能直接换算" }
        assertEquals(62_000L to 63_500L, range)
    }

    @Test
    fun `块内相对时间加块起点`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val range = requireNotNull(toGlobalTimeRange(500L, 2_000L, chunk)) { "相对时间应加上块起点" }
        assertEquals(60_500L to 62_000L, range)
    }

    @Test
    fun `首块的绝对与相对口径数值相同`() {
        val chunk = chunk("seg_000", 0L, 60_000L, 0)
        val range = requireNotNull(toGlobalTimeRange(500L, 2_000L, chunk)) { "首块应能换算" }
        assertEquals(500L to 2_000L, range)
    }

    @Test
    fun `绝对口径的句尾溢出容差内钳到块尾`() {
        val chunk = chunk("seg_000", 0L, 30_000L, 0)
        // 29_950..30_060：句尾比块尾多 60ms（SenseVoice token 时长），容差内应保留而不是降级。
        val range = requireNotNull(toGlobalTimeRange(29_950L, 30_060L, chunk)) { "容差内句尾不应被丢弃" }
        assertEquals(29_950L to 30_000L, range)
    }

    @Test
    fun `相对口径的句尾溢出加起点后钳到块尾`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        // start 59_990 不在绝对窗口，整段判为相对：60_000+59_990=119_990，end 溢出钳到 120_000。
        val range = requireNotNull(toGlobalTimeRange(59_990L, 60_050L, chunk)) { "相对口径句尾应能换算" }
        assertEquals(119_990L to 120_000L, range)
    }

    @Test
    fun `负值与倒置区间返回null`() {
        val chunk = chunk("seg_000", 0L, 30_000L, 0)
        assertNull(toGlobalTimeRange(-1L, 1_000L, chunk))
        assertNull(toGlobalTimeRange(1_000L, 500L, chunk))
        assertNull(toGlobalTimeRange(1_000L, 1_000L - 1L, chunk))
    }

    @Test
    fun `越界时间与非法块边界返回null`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        assertNull(toGlobalTimeRange(500_000L, 501_000L, chunk))
        val invertedChunk = chunk("seg_bad", 10_000L, 5_000L, 0)
        assertNull(toGlobalTimeRange(6_000L, 7_000L, invertedChunk))
        val negativeChunk = chunk("seg_neg", -1L, 5_000L, 0)
        assertNull(toGlobalTimeRange(1_000L, 2_000L, negativeChunk))
    }

    // ---------- resolveSegmentTiming ----------

    @Test
    fun `UNKNOWN段即使上游给了时间也强制null`() {
        val chunk = chunk("seg_000", 0L, 30_000L, 0)
        val timing = resolveSegmentTiming(
            AsrTimedSegment(text = "未知", startMs = 1_000L, endMs = 5_000L, timestampType = TimestampType.UNKNOWN),
            chunk,
        )
        assertNull(timing.startTime)
        assertNull(timing.endTime)
        assertEquals(TimestampType.UNKNOWN, timing.timestampType)
    }

    @Test
    fun `CHUNK_LEVEL缺时间时使用块边界`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val timing = resolveSegmentTiming(
            AsrTimedSegment(text = "整块", startMs = null, endMs = null, timestampType = TimestampType.CHUNK_LEVEL),
            chunk,
        )
        assertEquals(60_000L, timing.startTime)
        assertEquals(120_000L, timing.endTime)
        assertEquals(TimestampType.CHUNK_LEVEL, timing.timestampType)
    }

    @Test
    fun `CHUNK_LEVEL边界非法时降为UNKNOWN`() {
        val chunk = chunk("seg_bad", -5L, 1_000L, 0)
        val timing = resolveSegmentTiming(
            AsrTimedSegment(text = "整块", startMs = null, endMs = null, timestampType = TimestampType.CHUNK_LEVEL),
            chunk,
        )
        assertNull(timing.startTime)
        assertNull(timing.endTime)
        assertEquals(TimestampType.UNKNOWN, timing.timestampType)
    }

    @Test
    fun `SENTENCE_LEVEL缺时间时降为CHUNK_LEVEL而不是伪造句级`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val timing = resolveSegmentTiming(
            AsrTimedSegment(text = "没给时间", startMs = null, endMs = null, timestampType = TimestampType.SENTENCE_LEVEL),
            chunk,
        )
        assertEquals(60_000L, timing.startTime)
        assertEquals(120_000L, timing.endTime)
        assertEquals(TimestampType.CHUNK_LEVEL, timing.timestampType)
    }

    @Test
    fun `SENTENCE_LEVEL时间越界时降为UNKNOWN而不是用块边界顶替`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val timing = resolveSegmentTiming(
            AsrTimedSegment(text = "越界", startMs = 500_000L, endMs = 501_000L, timestampType = TimestampType.SENTENCE_LEVEL),
            chunk,
        )
        assertNull(timing.startTime)
        assertNull(timing.endTime)
        assertEquals(TimestampType.UNKNOWN, timing.timestampType)
    }

    @Test
    fun `SENTENCE_LEVEL相对时间加起点_绝对时间不重复加`() {
        val chunk = chunk("seg_001", 60_000L, 120_000L, 1)
        val relative = resolveSegmentTiming(
            AsrTimedSegment(text = "相对", startMs = 500L, endMs = 2_000L, timestampType = TimestampType.SENTENCE_LEVEL),
            chunk,
        )
        assertEquals(60_500L, relative.startTime)
        assertEquals(62_000L, relative.endTime)
        assertEquals(TimestampType.SENTENCE_LEVEL, relative.timestampType)

        val absolute = resolveSegmentTiming(
            AsrTimedSegment(text = "绝对", startMs = 62_000L, endMs = 63_500L, timestampType = TimestampType.SENTENCE_LEVEL),
            chunk,
        )
        assertEquals(62_000L, absolute.startTime)
        assertEquals(63_500L, absolute.endTime)
        assertEquals(TimestampType.SENTENCE_LEVEL, absolute.timestampType)
    }

    // ---------- shouldDropAsOverlap ----------

    @Test
    fun `重叠区内的短段被丢弃`() {
        // 上一块结束于 60_000，重叠 2_000：58_500..59_500 整段落在重叠区且时长 1000 <= 2000。
        assertTrue(shouldDropAsOverlap(startTimeMs = 58_500L, endTimeMs = 59_500L, previousChunkEndMs = 60_000L, overlapMs = 2_000L))
        // 恰好贴着上一块末尾：59_000..60_000，时长 1000 <= 2000，start < 60_000。
        assertTrue(shouldDropAsOverlap(startTimeMs = 59_000L, endTimeMs = 60_000L, previousChunkEndMs = 60_000L, overlapMs = 2_000L))
    }

    @Test
    fun `跨出重叠区的长段保留`() {
        // start 59_500 < 60_000，但时长 2500 > 2000：有内容在重叠区之外，不能丢。
        assertFalse(shouldDropAsOverlap(startTimeMs = 59_500L, endTimeMs = 62_000L, previousChunkEndMs = 60_000L, overlapMs = 2_000L))
    }

    @Test
    fun `重叠边界之后或overlap为0或UNKNOWN段一律保留`() {
        assertFalse(shouldDropAsOverlap(startTimeMs = 60_000L, endTimeMs = 61_000L, previousChunkEndMs = 60_000L, overlapMs = 2_000L))
        assertFalse(shouldDropAsOverlap(startTimeMs = 58_500L, endTimeMs = 59_000L, previousChunkEndMs = 60_000L, overlapMs = 0L))
        assertFalse(shouldDropAsOverlap(startTimeMs = null, endTimeMs = null, previousChunkEndMs = 60_000L, overlapMs = 2_000L))
        assertFalse(shouldDropAsOverlap(startTimeMs = 58_500L, endTimeMs = 59_000L, previousChunkEndMs = null, overlapMs = 2_000L))
    }

    // ---------- 标签与 id ----------

    @Test
    fun `source按provider映射为LOCAL或CLOUD`() {
        assertEquals(TranscriptSource.LOCAL_ASR, transcriptSourceFor("sensevoice_local"))
        assertEquals(TranscriptSource.CLOUD_ASR, transcriptSourceFor("deepseek"))
        assertEquals(TranscriptSource.LOCAL_ASR, transcriptSourceFor("my_local_asr"))
        assertEquals(TranscriptSource.CLOUD_ASR, transcriptSourceFor("my_cloud_asr"))
    }

    @Test
    fun `model标签已知provider用固定标签_未知provider退回providerId`() {
        assertEquals("sensevoice-small", defaultModelLabelFor("sensevoice_local"))
        assertEquals("deepseek-asr", defaultModelLabelFor("deepseek"))
        assertEquals("plain_cloud", defaultModelLabelFor("plain_cloud"))
    }

    @Test
    fun `segmentId按bvid-partId-orderIndex拼接`() {
        assertEquals("BV1abc-12-3", buildSegmentId("BV1abc", 12L, 3))
    }

    private fun chunk(
        chunkId: String,
        startMs: Long,
        endMs: Long,
        orderIndex: Int,
    ): AudioChunk = AudioChunk(
        chunkId = chunkId,
        filePath = "/tmp/out/$chunkId.wav",
        startMs = startMs,
        endMs = endMs,
        orderIndex = orderIndex,
        sampleRate = 16_000,
    )
}
