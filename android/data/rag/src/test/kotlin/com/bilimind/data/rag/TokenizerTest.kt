package com.bilimind.data.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Tokenizer] 的纯 JVM 单测。
 *
 * 全部断言都用**字面量列表**而不是「长度 > 0」这种弱断言：切词是本模块所有打分的基础，
 * 一旦切法变了（比如把 2-gram 改成 3-gram），分数会全变但测试仍然「绿」，那种测试没有价值。
 */
class TokenizerTest {

    // ---------- 中文 2-gram ----------

    @Test
    fun `中文连续汉字串按 2-gram 滑窗切分`() {
        assertEquals(
            listOf("今天", "天天", "天气", "气不", "不错"),
            Tokenizer.tokenizeChinese("今天天气不错"),
        )
    }

    @Test
    fun `标点与空白是切分边界不产生跨边界 gram`() {
        // 若把标点当普通字符，会切出「天，」「，天」这种永远匹配不到数据的词元。
        assertEquals(listOf("今天", "天气"), Tokenizer.tokenizeChinese("今天，天气"))
        assertEquals(listOf("你好", "世界"), Tokenizer.tokenizeChinese("你好 世界"))
    }

    @Test
    fun `单个汉字不丢弃`() {
        // 单字仍可能是有效检索词（「猫」「狗」），丢了短句就完全不可检索。
        assertEquals(listOf("好"), Tokenizer.tokenizeChinese("好"))
        // 两个汉字已经构成完整的 2-gram，不会再拆成两个单字。
        assertEquals(listOf("猫狗"), Tokenizer.tokenizeChinese("猫狗"))
        assertEquals(listOf("猫", "狗"), Tokenizer.tokenizeChinese("猫 狗"))
    }

    // ---------- 英文 ----------

    @Test
    fun `英文按非字母数字切分并统一小写`() {
        assertEquals(
            listOf("hello", "world", "2024"),
            Tokenizer.tokenizeEnglish("Hello, World 2024"),
        )
    }

    // ---------- 混合 ----------

    @Test
    fun `中英混排不产生跨类型词元且保持原文顺序`() {
        // 「用」是单字汉字串 → 单字词元；「Android」整段作为一个词元；
        // 「开发」是两字汉字串 → 2-gram。三者顺序与原文一致。
        assertEquals(
            listOf("用", "android", "开发"),
            Tokenizer.tokenizeRaw("用Android开发"),
        )
    }

    // ---------- 停用词 ----------

    @Test
    fun `tokenize 过滤停用词而 tokenizeRaw 保留`() {
        val text = "这个视频讲了什么"
        val raw = Tokenizer.tokenizeRaw(text)
        val filtered = Tokenizer.tokenize(text)

        // 2-gram 结果：这个 / 个视 / 视频 / 频讲 / 讲了 / 了什 / 什么
        assertEquals(listOf("这个", "个视", "视频", "频讲", "讲了", "了什", "什么"), raw)

        // 过滤掉「这个」「什么」，但内容词「视频」必须留下。
        assertFalse("停用词「这个」应被过滤", "这个" in filtered)
        assertFalse("停用词「什么」应被过滤", "什么" in filtered)
        assertTrue("内容词「视频」必须保留", "视频" in filtered)
        assertEquals(listOf("个视", "视频", "频讲", "讲了", "了什"), filtered)
    }

    @Test
    fun `双字虚词表确实生效`() {
        // 只放单字停用词表的话，「这个」「什么」这类 2-gram 会全部漏网，
        // 停用词过滤形同虚设 —— 这个测试就是守着这条的。
        assertTrue("这个" in Tokenizer.STOPWORDS)
        assertTrue("什么" in Tokenizer.STOPWORDS)
        assertTrue("the" in Tokenizer.STOPWORDS)
        // 内容词不能被误收，否则直接伤召回。
        assertFalse("视频" in Tokenizer.STOPWORDS)
        assertFalse("android" in Tokenizer.STOPWORDS)
    }

    @Test
    fun `filterStopwords 保持原有顺序`() {
        assertEquals(
            listOf("视频", "不错"),
            Tokenizer.filterStopwords(listOf("视频", "这个", "不错", "什么")),
        )
    }

    // ---------- 边界 ----------

    @Test
    fun `空串与纯标点返回空列表`() {
        assertEquals(emptyList<String>(), Tokenizer.tokenize(""))
        assertEquals(emptyList<String>(), Tokenizer.tokenize("，。！？ "))
        assertEquals(emptyList<String>(), Tokenizer.tokenizeRaw(""))
        assertEquals(emptyList<String>(), Tokenizer.tokenizeRaw("！？。，"))
    }
}
