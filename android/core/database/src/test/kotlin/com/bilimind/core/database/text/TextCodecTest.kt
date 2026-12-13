package com.bilimind.core.database.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TextCodec] 的纯 JVM 单测。
 *
 * 这些测试**不需要 Robolectric**：`TextCodec` 只依赖 kotlin stdlib，不碰 Android framework。
 * 选它作为本模块唯一可测的部分，是因为它承载了「集合怎么落库」的全部风险——
 * 一旦转义写错，下载任务的请求头会静默损坏，用户看到的是「续传失败」而不是「编解码 bug」，
 * 排查成本极高，所以这里把边界逐条钉死。
 */
class TextCodecTest {

    // ---------- Map 编解码 ----------

    @Test
    fun `encodeMap 空 Map 编码成空串`() {
        assertEquals("", TextCodec.encodeMap(emptyMap()))
    }

    @Test
    fun `decodeMap 空串与 null 都解码成空 Map`() {
        assertTrue(TextCodec.decodeMap("").isEmpty())
        assertTrue(TextCodec.decodeMap(null).isEmpty())
    }

    @Test
    fun `Map 往返无损`() {
        val original = linkedMapOf(
            "User-Agent" to "BiliMind/1.0 (Android)",
            "Referer" to "https://www.bilibili.com/",
            "Range" to "bytes=0-1048575",
        )
        assertEquals(original, TextCodec.decodeMap(TextCodec.encodeMap(original)))
    }

    @Test
    fun `值里含分隔符也能无损往返`() {
        // 这是百分号转义存在的唯一理由：值本身含有 ';' 和 '=' 时不能把结构撑坏。
        val original = linkedMapOf(
            "X-Weird" to "a=b;c=d",
            "X-Semi" to ";;;",
            "X-Eq" to "===",
        )
        assertEquals(original, TextCodec.decodeMap(TextCodec.encodeMap(original)))
    }

    @Test
    fun `值里含百分号也能无损往返`() {
        // '%' 必须被转义，否则 "%3B" 这种字面量会被误解成转义序列。
        val original = linkedMapOf("X-Percent" to "100%25%3B", "X-Only" to "%")
        assertEquals(original, TextCodec.decodeMap(TextCodec.encodeMap(original)))
    }

    @Test
    fun `值里含换行与中文也能无损往返`() {
        val original = linkedMapOf("X-Note" to "第一行\n第二行", "X-Cn" to "中文值")
        assertEquals(original, TextCodec.decodeMap(TextCodec.encodeMap(original)))
    }

    @Test
    fun `decodeMap 跳过坏片段而不是抛异常`() {
        // 历史数据损坏不该让整个下载任务读不出来。
        val decoded = TextCodec.decodeMap("good=1;bad_pair_no_eq;=novalue;also=ok")
        assertEquals(mapOf("good" to "1", "also" to "ok"), decoded)
    }

    @Test
    fun `decodeMap 遇到不完整转义时原样保留`() {
        // "%3" 只有两位，不足以构成转义序列，应原样输出而不是崩。
        assertEquals(mapOf("k" to "%3"), TextCodec.decodeMap("k=%3"))
    }

    // ---------- Long 列表编解码 ----------

    @Test
    fun `encodeLongList 空列表编码成空串`() {
        assertEquals("", TextCodec.encodeLongList(emptyList()))
    }

    @Test
    fun `Long 列表往返无损`() {
        val original = listOf(0L, 1L, -1L, Long.MAX_VALUE, Long.MIN_VALUE)
        assertEquals(original, TextCodec.decodeLongList(TextCodec.encodeLongList(original)))
    }

    @Test
    fun `decodeLongList 跳过无法解析的片段`() {
        assertEquals(listOf(1L, 3L), TextCodec.decodeLongList("1,abc,3, ,"))
    }

    @Test
    fun `decodeLongList 容忍空格`() {
        assertEquals(listOf(7L, 8L), TextCodec.decodeLongList(" 7 , 8 "))
    }

    @Test
    fun `decodeLongList 对 null 返回空列表`() {
        assertTrue(TextCodec.decodeLongList(null).isEmpty())
    }
}
