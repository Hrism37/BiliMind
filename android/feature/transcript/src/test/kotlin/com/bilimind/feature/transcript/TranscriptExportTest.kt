package com.bilimind.feature.transcript

import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.TimestampType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TranscriptExport] 的单测。
 *
 * 覆盖重点：
 * 1. 时间格式（mm:ss / h:mm:ss / SRT 逗号毫秒 / VTT 点号毫秒 / 小时补零）；
 * 2. 防幻觉红线：CHUNK_LEVEL 与 UNKNOWN 段不得带时间戳、不得进入 SRT/VTT；
 * 3. 空列表 / 无可导出段时返回 null 或空串；
 * 4. endTime 缺失时的兜底（取下一段真实 start，不编造时长）。
 */
class TranscriptExportTest {

    private fun segment(
        index: Int,
        text: String,
        start: Long? = null,
        end: Long? = null,
        type: TimestampType = TimestampType.SENTENCE_LEVEL,
        id: String = "seg-" + index,
    ): TranscriptSegment = TranscriptSegment(
        segmentId = id,
        videoId = VIDEO_ID,
        partId = PART_ID,
        orderIndex = index,
        startTime = start,
        endTime = end,
        text = text,
        provider = "test",
        model = "test",
        timestampType = type,
    )

    private fun transcript(
        segments: List<TranscriptSegment>,
        source: TranscriptSource = TranscriptSource.BILIBILI_SUBTITLE,
    ): Transcript = Transcript(
        videoId = VIDEO_ID,
        partId = PART_ID,
        source = source,
        segments = segments,
        language = "zh",
        createdAt = 1_700_000_000_000L,
    )

    // ---- toPlainText -------------------------------------------------------

    @Test
    fun plainText_prefixesRealSentenceTimestamps() {
        val text = TranscriptExport.toPlainText(
            listOf(
                segment(0, "第一句", start = 1_000L, end = 3_000L),
                segment(1, "第二句", start = 62_000L, end = 64_000L),
            )
        )
        assertEquals("[00:01] 第一句\n[01:02] 第二句", text)
    }

    @Test
    fun plainText_usesHourFormatWhenOverOneHour() {
        val text = TranscriptExport.toPlainText(
            listOf(segment(0, "跨小时", start = 3_661_000L, end = 3_662_000L))
        )
        assertEquals("[1:01:01] 跨小时", text)
    }

    @Test
    fun plainText_chunkLevelNeverGetsTimestampPrefix() {
        // CHUNK_LEVEL 的 startTime 是音频分块边界，不是句级时间：即使非空也不能写出来。
        val text = TranscriptExport.toPlainText(
            listOf(segment(0, "分块文本", start = 5_000L, end = 9_000L, type = TimestampType.CHUNK_LEVEL))
        )
        assertEquals("分块文本", text)
    }

    @Test
    fun plainText_unknownTypeNeverGetsTimestampPrefix() {
        val text = TranscriptExport.toPlainText(
            listOf(segment(0, "无时间文本", start = null, end = null, type = TimestampType.UNKNOWN))
        )
        assertEquals("无时间文本", text)
    }

    @Test
    fun plainText_sentenceLevelWithoutStartTimeHasNoPrefix() {
        val text = TranscriptExport.toPlainText(
            listOf(segment(0, "有类型但无起点", start = null, end = null, type = TimestampType.SENTENCE_LEVEL))
        )
        assertEquals("有类型但无起点", text)
    }

    @Test
    fun plainText_emptySegmentsReturnsEmptyString() {
        assertEquals("", TranscriptExport.toPlainText(emptyList()))
    }

    @Test
    fun plainText_sortsByOrderIndex() {
        val text = TranscriptExport.toPlainText(
            listOf(
                segment(1, "后一段", start = 4_000L, end = 5_000L),
                segment(0, "前一段", start = 1_000L, end = 2_000L),
            )
        )
        assertEquals("[00:01] 前一段\n[00:04] 后一段", text)
    }

    // ---- toTxt -------------------------------------------------------------

    @Test
    fun txt_hasTitleLineAndBody() {
        val result = TranscriptExport.toTxt(
            transcript(
                listOf(
                    segment(0, "你好", start = 1_000L, end = 2_000L),
                    segment(1, "世界", start = 3_000L, end = 4_000L),
                )
            )
        )
        assertEquals(
            "视频转写：BV1TEST\n\n[00:01] 你好\n[00:03] 世界\n",
            result,
        )
    }

    @Test
    fun txt_withEmptySegmentsStillKeepsTitleLine() {
        val result = TranscriptExport.toTxt(transcript(emptyList()))
        assertEquals("视频转写：BV1TEST\n", result)
    }

    // ---- toSrt -------------------------------------------------------------

    @Test
    fun srt_exportsSentenceLevelWithCommaMillisAndIndexes() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(
                    segment(0, "第一句", start = 1_000L, end = 3_500L),
                    segment(1, "第二句", start = 3_661_001L, end = 3_662_000L),
                )
            )
        )
        assertEquals(
            "1\n00:00:01,000 --> 00:00:03,500\n第一句\n\n" +
                "2\n01:01:01,001 --> 01:01:02,000\n第二句\n",
            result,
        )
    }

    @Test
    fun srt_chunkLevelOnlyReturnsNull() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(
                    segment(0, "块一", start = 0L, end = 5_000L, type = TimestampType.CHUNK_LEVEL),
                    segment(1, "块二", start = 5_000L, end = 10_000L, type = TimestampType.CHUNK_LEVEL),
                )
            )
        )
        assertNull(result)
    }

    @Test
    fun srt_unknownOnlyReturnsNull() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(
                    segment(0, "无时间一", start = null, end = null, type = TimestampType.UNKNOWN),
                    segment(1, "无时间二", start = null, end = null, type = TimestampType.UNKNOWN),
                )
            )
        )
        assertNull(result)
    }

    @Test
    fun srt_emptyTranscriptReturnsNull() {
        assertNull(TranscriptExport.toSrt(transcript(emptyList())))
    }

    @Test
    fun srt_mixedSegmentsExcludeNonSentenceLevel() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(
                    segment(0, "句一", start = 1_000L, end = 2_000L),
                    segment(1, "块级文本", start = 5_000L, end = 6_000L, type = TimestampType.CHUNK_LEVEL),
                    segment(2, "句二", start = 7_000L, end = 8_000L),
                    segment(3, "未知文本", start = null, end = null, type = TimestampType.UNKNOWN),
                )
            )
        )
        assertNotNull(result)
        assertTrue(result!!.contains("句一"))
        assertTrue(result.contains("句二"))
        // 硬约束：非 SENTENCE_LEVEL 段不得出现在 SRT 里。
        assertFalse(result.contains("块级文本"))
        assertFalse(result.contains("未知文本"))
        // 序号只对导出的 cue 连续编号（1、2），中间不跳号。
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,000\n句一\n\n" +
                "2\n00:00:07,000 --> 00:00:08,000\n句二\n",
            result,
        )
    }

    @Test
    fun srt_sentenceLevelWithoutStartTimeIsNotExportable() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(segment(0, "缺起点", start = null, end = 5_000L, type = TimestampType.SENTENCE_LEVEL))
            )
        )
        assertNull(result)
    }

    @Test
    fun srt_missingEndTimeFallsBackToNextStartNeverFabricates() {
        val result = TranscriptExport.toSrt(
            transcript(
                listOf(
                    segment(0, "一", start = 1_000L, end = null),
                    segment(1, "二", start = 4_000L, end = null),
                )
            )
        )
        assertEquals(
            "1\n00:00:01,000 --> 00:00:04,000\n一\n\n" +
                "2\n00:00:04,000 --> 00:00:04,000\n二\n",
            result,
        )
    }

    @Test
    fun srt_multilineSegmentTextIsSanitizedToOneLine() {
        val result = TranscriptExport.toSrt(
            transcript(listOf(segment(0, "第一行\n第二行", start = 0L, end = 1_000L)))
        )
        assertEquals("1\n00:00:00,000 --> 00:00:01,000\n第一行 第二行\n", result)
    }

    // ---- toVtt -------------------------------------------------------------

    @Test
    fun vtt_startsWithWebvttAndUsesDotMillis() {
        val result = TranscriptExport.toVtt(
            transcript(
                listOf(
                    segment(0, "第一句", start = 1_000L, end = 3_500L),
                    segment(1, "第二句", start = 3_661_001L, end = 3_662_000L),
                )
            )
        )
        assertEquals(
            "WEBVTT\n\n00:00:01.000 --> 00:00:03.500\n第一句\n\n" +
                "01:01:01.001 --> 01:01:02.000\n第二句\n",
            result,
        )
        assertTrue(result!!.startsWith("WEBVTT"))
    }

    @Test
    fun vtt_chunkLevelReturnsNull() {
        val result = TranscriptExport.toVtt(
            transcript(listOf(segment(0, "块", start = 0L, end = 5_000L, type = TimestampType.CHUNK_LEVEL)))
        )
        assertNull(result)
    }

    @Test
    fun vtt_unknownReturnsNull() {
        val result = TranscriptExport.toVtt(
            transcript(listOf(segment(0, "未知", start = null, end = null, type = TimestampType.UNKNOWN)))
        )
        assertNull(result)
    }

    @Test
    fun vtt_mixedExcludesChunkSegments() {
        val result = TranscriptExport.toVtt(
            transcript(
                listOf(
                    segment(0, "句级", start = 2_000L, end = 3_000L),
                    segment(1, "分块", start = 4_000L, end = 5_000L, type = TimestampType.CHUNK_LEVEL),
                )
            )
        )
        assertNotNull(result)
        assertTrue(result!!.contains("句级"))
        assertFalse(result.contains("分块"))
    }

    // ---- hasExportableSentences（菜单可用性判定） --------------------------

    @Test
    fun hasExportableSentences_matchesToSrtNullability() {
        val sentence = transcript(listOf(segment(0, "句", start = 0L, end = 1_000L)))
        val chunk = transcript(listOf(segment(0, "块", start = 0L, end = 1_000L, type = TimestampType.CHUNK_LEVEL)))
        val unknown = transcript(listOf(segment(0, "无", start = null, end = null, type = TimestampType.UNKNOWN)))
        val empty = transcript(emptyList())

        assertTrue(TranscriptExport.hasExportableSentences(sentence))
        assertTrue(TranscriptExport.toSrt(sentence) != null)
        assertFalse(TranscriptExport.hasExportableSentences(chunk))
        assertTrue(TranscriptExport.toSrt(chunk) == null)
        assertFalse(TranscriptExport.hasExportableSentences(unknown))
        assertTrue(TranscriptExport.toSrt(unknown) == null)
        assertFalse(TranscriptExport.hasExportableSentences(empty))
        assertTrue(TranscriptExport.toSrt(empty) == null)
    }

    private companion object {
        const val VIDEO_ID = "BV1TEST"
        const val PART_ID = 1L
    }
}
