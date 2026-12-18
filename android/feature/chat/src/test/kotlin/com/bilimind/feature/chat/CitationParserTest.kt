package com.bilimind.feature.chat

import com.bilimind.core.common.model.TimestampType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [parseCitations] 的容错单测。
 *
 * 为什么值得测：
 * 1. `citationsJson` 是历史对话里的「可丢展示数据」，脏数据（截断/非数组/缺字段/类型错）
 *    必须降级为空列表或跳过单条，绝不能抛异常或让整页报错；
 * 2. **防伪造时间戳**：入库格式 `[{segmentId,startTime,endTime,quote}]` 不写 `timestampType`，
 *    解析后缺省必须是 `UNKNOWN`，进而 `labelFor` 返回 null —— 历史引用不会显示时间。
 */
class CitationParserTest {

    // --- 退化输入：一律 emptyList()，不抛异常 ----------------------------------

    @Test
    fun parseCitations_null_returnsEmpty() {
        assertTrue(parseCitations(null).isEmpty())
    }

    @Test
    fun parseCitations_blank_returnsEmpty() {
        assertTrue(parseCitations("").isEmpty())
        assertTrue(parseCitations("   \n\t ").isEmpty())
    }

    @Test
    fun parseCitations_malformedJson_returnsEmpty() {
        // 截断的数组 / 未闭合对象 / 乱码：解析失败必须降级为空列表（不抛出）。
        assertTrue(parseCitations("[{\"segmentId\":\"s1\",\"quote\":\"片段\"").isEmpty())
        assertTrue(parseCitations("{").isEmpty())
        assertTrue(parseCitations("}}{").isEmpty())
        assertTrue(parseCitations("[{\"segmentId\": ]}").isEmpty())
        assertTrue(parseCitations("[]").isEmpty())
    }

    @Test
    fun parseCitations_nonArrayRoot_returnsEmpty() {
        // 顶层不是数组（对象、字符串、数字、布尔、null）都按不可用处理。
        assertTrue(parseCitations("{\"segmentId\":\"s1\",\"quote\":\"x\"}").isEmpty())
        assertTrue(parseCitations("\"just a string\"").isEmpty())
        assertTrue(parseCitations("123").isEmpty())
        assertTrue(parseCitations("null").isEmpty())
    }

    // --- 正常格式：引擎 ChatCitations 的入库形状 ------------------------------

    @Test
    fun parseCitations_engineFormat_parsesFields_andKeepsTimestampUnknown() {
        val json = """[
            {"segmentId":"seg-1","startTime":12000,"endTime":15000,"quote":"第一段引用"},
            {"segmentId":"seg-2","startTime":65000,"endTime":68000,"quote":"第二段引用"}
        ]"""
        val parsed = parseCitations(json)
        assertEquals(2, parsed.size)

        val first = parsed[0]
        assertEquals("seg-1", first.segmentId)
        assertEquals(12_000L, first.startTime)
        assertEquals(15_000L, first.endTime)
        assertEquals("第一段引用", first.text)
        assertEquals(0.0, first.score, 0.0)
        // 回归锁：入库 JSON 不写 timestampType → 只能是 UNKNOWN → 界面不得显示时间。
        assertEquals(TimestampType.UNKNOWN, first.timestampType)
        assertNull(labelFor(first))
        // startTime 仍保留用于将来「可信来源」场景，但不能被 labelFor 展示。
        assertEquals(65_000L, parsed[1].startTime)
        assertNull(labelFor(parsed[1]))
    }

    // --- 缺字段 / 类型错：跳过单条或按默认值，不丢整份数据 ----------------------

    @Test
    fun parseCitations_skipsEntriesMissingRequiredFields() {
        val json = """[
            {"segmentId":"ok-1","quote":"保留这条"},
            {"quote":"缺 segmentId 跳过"},
            {"segmentId":"   ","quote":"空白 segmentId 跳过"},
            {"segmentId":"no-text","startTime":1000},
            {"segmentId":"blank-text","quote":"   ","text":"  "},
            {"segmentId":"ok-2","startTime":5000,"quote":"第二条保留"},
            "不是对象",
            123,
            null
        ]"""
        val parsed = parseCitations(json)
        assertEquals(2, parsed.size)
        assertEquals(listOf("ok-1", "ok-2"), parsed.map { it.segmentId })
        assertNull(parsed[0].startTime)
        assertNull(parsed[0].endTime)
    }

    @Test
    fun parseCitations_textFallbackAndNullQuote() {
        // quote 缺失或为 JSON null 时回退到 text 字段；两者都缺才跳过。
        val json = """[
            {"segmentId":"s-text","text":"来自 text 字段","startTime":3000},
            {"segmentId":"s-null-quote","quote":null,"text":"quote 为 null 时回退"},
            {"segmentId":"s-both","quote":"优先用 quote","text":"不要用我"}
        ]"""
        val parsed = parseCitations(json)
        assertEquals(3, parsed.size)
        assertEquals("来自 text 字段", parsed[0].text)
        assertEquals("quote 为 null 时回退", parsed[1].text)
        assertEquals("优先用 quote", parsed[2].text)
    }

    @Test
    fun parseCitations_explicitTimestampType_isKeptOnlyWhenValid() {
        val json = """[
            {"segmentId":"a","startTime":1000,"quote":"句级","timestampType":"SENTENCE_LEVEL"},
            {"segmentId":"b","startTime":2000,"quote":"分块","timestampType":"chunk_level"},
            {"segmentId":"c","startTime":3000,"quote":"非法标记","timestampType":"BOGUS"}
        ]"""
        val parsed = parseCitations(json)
        assertEquals(3, parsed.size)
        assertEquals(TimestampType.SENTENCE_LEVEL, parsed[0].timestampType)
        assertEquals("00:01", labelFor(parsed[0]))
        // 大小写不敏感（忽略首尾空白）也接受。
        assertEquals(TimestampType.CHUNK_LEVEL, parsed[1].timestampType)
        // 非法取值宁可降级为 UNKNOWN，也不把不确定标记当可信时间。
        assertEquals(TimestampType.UNKNOWN, parsed[2].timestampType)
        assertNull(labelFor(parsed[2]))
    }

    @Test
    fun parseCitations_badFieldTypes_doNotCrash() {
        val json = """[
            {"segmentId":"s1","quote":"数值字段类型错","startTime":"abc","endTime":true,"score":"oops"},
            {"segmentId":"s2","quote":"数值字段是对象","startTime":{"ms":1},"endTime":[1],"score":null},
            {"segmentId":"s3","quote":"正常分数","startTime":1000,"score":0.87,"timestampType":42}
        ]"""
        val parsed = parseCitations(json)
        assertEquals(3, parsed.size)
        // 非法数值字段 → null / 0.0，但整条仍保留。
        assertNull(parsed[0].startTime)
        assertNull(parsed[0].endTime)
        assertEquals(0.0, parsed[0].score, 0.0)
        assertNull(parsed[1].startTime)
        assertNull(parsed[1].endTime)
        assertEquals(0.0, parsed[1].score, 0.0)
        // 合法分数保留；非字符串的 timestampType 按 UNKNOWN。
        assertEquals(1_000L, parsed[2].startTime)
        assertEquals(0.87, parsed[2].score, 0.0001)
        assertEquals(TimestampType.UNKNOWN, parsed[2].timestampType)
    }
}
