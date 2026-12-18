package com.bilimind.data.llm.summarize

import com.bilimind.core.common.model.TimestampType
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 总结与时间戳相关的纯函数测试：不碰协程、不碰 provider。
 *
 * 这些规则（按 segment 边界切块、不伪造时间戳、sectionsJson 永远是合法 JSON）是引擎正确性的地基，
 * 任何一条回归都会直接让 UI 解析失败或让模型输出编造的时间，所以单独覆盖。
 */
class SummaryPureLogicTest {

    // ---------- 时间格式化 / 时间戳口径 ----------

    @Test
    fun `formatTimestamp 固定输出 HH MM SS 且负数按 0 处理`() {
        assertEquals("00:00:00", formatTimestamp(0L))
        assertEquals("00:01:05", formatTimestamp(65_000L))
        assertEquals("01:01:01", formatTimestamp(3_661_000L))
        // 59.999 秒向下取整到 59 秒，不能四舍五入成 01:00
        assertEquals("00:00:59", formatTimestamp(59_999L))
        assertEquals("00:00:00", formatTimestamp(-5_000L))
    }

    @Test
    fun `timestampModeOf 句级优先 其次分块 否则无时间`() {
        assertEquals(SummaryTimestampMode.NONE, timestampModeOf(emptyList()))

        val unknown = testSegment(0, "没有任何时间信息")
        // UNKNOWN 即使 startTime 意外非空，也不能被当成有时间
        val unknownWithTime = testSegment(1, "UNKNOWN 但被误填了时间", startTime = 5_000L)
        assertEquals(
            SummaryTimestampMode.NONE,
            timestampModeOf(listOf(unknown, unknownWithTime)),
        )

        val chunk = testSegment(2, "分块边界片段", startTime = 30_000L, timestampType = TimestampType.CHUNK_LEVEL)
        assertEquals(SummaryTimestampMode.CHUNK, timestampModeOf(listOf(unknown, chunk)))

        val sentence = testSegment(3, "句级片段", startTime = 65_000L, timestampType = TimestampType.SENTENCE_LEVEL)
        // 只要有一个真实句级时间，整份转写按句级口径渲染（其余缺时间的片段单独兜底）
        assertEquals(SummaryTimestampMode.SENTENCE, timestampModeOf(listOf(chunk, sentence)))

        // 声明了 SENTENCE_LEVEL 但 startTime 为 null：不可信，不算句级时间
        val sentenceWithoutTime = testSegment(4, "缺时间的句级片段", startTime = null, timestampType = TimestampType.SENTENCE_LEVEL)
        assertEquals(SummaryTimestampMode.NONE, timestampModeOf(listOf(sentenceWithoutTime)))
        // 有 CHUNK_LEVEL 真实时间时退回 CHUNK 模式
        assertEquals(SummaryTimestampMode.CHUNK, timestampModeOf(listOf(sentenceWithoutTime, chunk)))
    }

    // ---------- 转写渲染 ----------

    @Test
    fun `renderSegmentsForSummary 句级模式只给真实句级时间加时间戳`() {
        val segments = listOf(
            testSegment(0, "第一句", startTime = 65_000L, timestampType = TimestampType.SENTENCE_LEVEL),
            testSegment(1, "没有句级时间的句子", startTime = null, timestampType = TimestampType.SENTENCE_LEVEL),
            testSegment(2, "只有分块时间的句子", startTime = 90_000L, timestampType = TimestampType.CHUNK_LEVEL),
        )
        val lines = SummaryPrompts.renderSegmentsForSummary(segments, SummaryTimestampMode.SENTENCE).split("\n")
        assertEquals(3, lines.size)
        assertEquals("[00:01:05] 第一句", lines[0])
        // 缺失句级时间的行不能借分块时间，也不能编时间，只能退回「第 N 段」
        assertEquals("第2段：没有句级时间的句子", lines[1])
        assertEquals("第3段：只有分块时间的句子", lines[2])
    }

    @Test
    fun `renderSegmentsForSummary 分块与无时间模式不暴露任何时间`() {
        val segments = listOf(
            testSegment(0, "分块片段", startTime = 30_000L, timestampType = TimestampType.CHUNK_LEVEL),
            testSegment(1, "第二段"),
        )

        val chunkRendered = SummaryPrompts.renderSegmentsForSummary(segments, SummaryTimestampMode.CHUNK)
        assertEquals("第1段：分块片段\n第2段：第二段", chunkRendered)
        assertFalse("CHUNK 模式绝不能把分块边界时间写进提示词", chunkRendered.contains("00:00:30"))

        val noneRendered = SummaryPrompts.renderSegmentsForSummary(segments, SummaryTimestampMode.NONE)
        assertEquals("分块片段\n第二段", noneRendered)
        assertFalse(noneRendered.contains("00:00:30"))
        assertFalse("无时间模式不应凭空加段号", noneRendered.contains("第1段"))
    }

    // ---------- 切块 ----------

    @Test
    fun `TranscriptChunker 空列表返回空且不崩溃`() {
        assertTrue(TranscriptChunker.buildChunks(emptyList()).isEmpty())
        assertTrue(TranscriptChunker.buildChunks(emptyList(), maxChars = 0, overlapChars = 0).isEmpty())
    }

    @Test
    fun `TranscriptChunker 严格按片段边界切分且正文按顺序覆盖每个片段恰好一次`() {
        // 每段 30 字，maxChars=100 → 每块最多 3 段（90 字）
        val segments = (0 until 6).map { index -> testSegment(index, "片段第${index}段".padEnd(30, '字')) }

        val chunks = TranscriptChunker.buildChunks(segments, maxChars = 100, overlapChars = 0)

        assertEquals(2, chunks.size)
        assertEquals(listOf(0, 1), chunks.map { it.index })
        assertEquals(segments.subList(0, 3), chunks[0].body)
        assertEquals(segments.subList(3, 6), chunks[1].body)
        assertTrue("overlapChars=0 时不应有重叠", chunks.all { it.overlap.isEmpty() })
        // 没有片段被从中间切开：所有块正文拼起来与原始列表逐元素相等
        assertEquals(segments, chunks.flatMap { it.body })
        // 每个块都落在原始顺序的连续区间上
        chunks.forEach { chunk ->
            assertTrue("块内正文必须按原始顺序连续", chunk.body.map { it.orderIndex } == chunk.body.map { it.orderIndex }.sorted())
            assertTrue("块内正文不能超过 maxChars", chunk.body.sumOf { it.text.length } <= 100)
        }
    }

    @Test
    fun `TranscriptChunker 重叠取自上一块末尾且总长不超过 overlapChars`() {
        // 每段 20 字，maxChars=100 → 第一块 5 段（100 字）；重叠 40 字 → 取上一块末尾 2 段
        val segments = (0 until 8).map { index -> testSegment(index, "重叠测试片段${index}".padEnd(20, '字')) }

        val chunks = TranscriptChunker.buildChunks(segments, maxChars = 100, overlapChars = 40)

        assertEquals(2, chunks.size)
        assertEquals(segments.subList(0, 5), chunks[0].body)
        assertTrue(chunks[0].overlap.isEmpty())
        assertEquals(0, chunks[0].overlapSegmentCount)

        // 第二块：重叠前缀 = 上一块最后 2 段；正文从上一块结束后的下一个片段开始
        assertEquals(segments.subList(3, 5), chunks[1].overlap)
        assertEquals(2, chunks[1].overlapSegmentCount)
        assertEquals(segments.subList(5, 8), chunks[1].body)
        assertEquals(segments.subList(3, 8), chunks[1].segments)
        assertTrue(chunks[1].overlap.sumOf { it.text.length } <= 40)
        assertTrue("重叠只能来自上一块的片段", chunks[1].overlap.all { it in chunks[0].segments })

        // 去掉重叠后，正文仍严格覆盖每个片段恰好一次
        assertEquals(segments, chunks.flatMap { it.body })
    }

    @Test
    fun `TranscriptChunker 重叠上限被压到 maxChars 的一半`() {
        // 每段 40 字，maxChars=100，overlapChars=500：safeOverlap = maxChars/2 = 50
        val segments = (0 until 4).map { index -> testSegment(index, "重叠上限${index}".padEnd(40, '字')) }

        val chunks = TranscriptChunker.buildChunks(segments, maxChars = 100, overlapChars = 500)

        assertEquals(3, chunks.size)
        assertEquals(segments, chunks.flatMap { it.body })
        assertTrue(
            "重叠总长必须被限制在 maxChars/2 内，否则块会越切越短",
            chunks.all { it.overlap.sumOf { s -> s.text.length } <= 50 },
        )
        assertEquals(segments.subList(0, 2), chunks[0].body)
        assertEquals(segments.subList(1, 2), chunks[1].overlap)
        assertEquals(segments.subList(2, 3), chunks[1].body)
        assertEquals(segments.subList(2, 3), chunks[2].overlap)
        assertEquals(segments.subList(3, 4), chunks[2].body)
    }

    @Test
    fun `TranscriptChunker 单个超长片段独占一块且文本不被截断`() {
        val longSegment = testSegment(0, "超".repeat(200))
        val shortSegment = testSegment(1, "短片段")

        val chunks = TranscriptChunker.buildChunks(listOf(longSegment, shortSegment), maxChars = 50, overlapChars = 10)

        assertEquals(2, chunks.size)
        assertEquals(listOf(longSegment), chunks[0].body)
        assertEquals("超长片段必须原样保留，不能从中间截断", 200, chunks[0].body[0].text.length)
        assertEquals(listOf(shortSegment), chunks[1].body)
        // 超长片段长度已超过 overlap 上限，第二块不能把整段超长片段再塞进重叠里
        assertTrue(chunks[1].overlap.isEmpty())
    }

    // ---------- 章节解析与 sectionsJson ----------

    @Test
    fun `SummarySections parse 按二级标题切分并保留三级标题`() {
        val markdown = """
            前言部分
            ## 一句话概括
            一句话。
            ## 章节拆解
            ### 第一节
            - 要点A
            ### 第二节
            - 要点B
            ## 空章节
        """.trimIndent()

        val sections = SummarySections.parse(markdown)

        assertEquals(listOf("概述", "一句话概括", "章节拆解"), sections.map { it.title })
        assertEquals("前言部分", sections[0].content)
        assertEquals("一句话。", sections[1].content)
        assertTrue("### 属于章节内部子标题，必须留在 content 里", sections[2].content.contains("### 第一节"))
        assertTrue(sections[2].content.contains("- 要点B"))
        assertFalse("空章节应被过滤", sections.any { it.title == "空章节" })
    }

    @Test
    fun `SummarySections parse 无标题或全空标题时兜底为一节且不丢内容`() {
        assertTrue(SummarySections.parse("").isEmpty())

        val plain = "模型没有按标题输出，只给了一段话。"
        val fallback = SummarySections.parse(plain)
        assertEquals(1, fallback.size)
        assertEquals("总结", fallback[0].title)
        assertEquals(plain, fallback[0].content)

        val onlyEmptyHeadings = "## 空章节\n   \n## 另一个空章节"
        val emptyHeadingFallback = SummarySections.parse(onlyEmptyHeadings)
        assertEquals(1, emptyHeadingFallback.size)
        assertEquals("总结", emptyHeadingFallback[0].title)
        assertTrue(emptyHeadingFallback[0].content.contains("## 空章节"))
    }

    @Test
    fun `SummarySections encode 产出合法 JSON 数组且可完整回读`() {
        val sections = listOf(
            // 引号、换行、反斜杠、制表符：手拼 JSON 最容易在这里产出非法字符串
            SummarySection(title = "一句话概括", content = "含引号\"与\n换行\\和制表符\t"),
            SummarySection(title = "章节拆解", content = "### 第一节\n- 要点"),
        )

        val json = SummarySections.encode(sections)

        assertTrue("sectionsJson 必须是 JSON 数组", json.trim().startsWith("["))
        val element = Json.parseToJsonElement(json)
        assertEquals(2, element.jsonArray.size)
        val first = element.jsonArray[0].jsonObject
        assertEquals("一句话概括", first["title"]?.jsonPrimitive?.content)
        assertEquals(sections[0].content, first["content"]?.jsonPrimitive?.content)
        // 能按同一数据结构完整反序列化回来，UI 也能同样解析
        val decoded = Json.decodeFromString(ListSerializer(SummarySection.serializer()), json)
        assertEquals(sections, decoded)
    }

    // ---------- token 估算 ----------

    @Test
    fun `TokenEstimator 对中文与英文给出保守估计且空串为零`() {
        assertEquals(0, TokenEstimator.estimate(""))
        // 300 个汉字：300 / 1.5 × 1.2 = 240
        assertEquals(240, TokenEstimator.estimate("中文".repeat(150)))
        // 100 个英文词：100 × 1.3 × 1.2 = 156
        assertEquals(156, TokenEstimator.estimate("hello world ".repeat(50)))
        // 纯空白也要返回至少 1，避免「非空文本估算为 0」导致预算判断失效
        assertEquals(1, TokenEstimator.estimate("   "))

        assertEquals(0, TokenEstimator.charsForTokens(0))
        assertEquals(0, TokenEstimator.charsForTokens(-10))
        assertEquals(1250, TokenEstimator.charsForTokens(1000))
    }
}
