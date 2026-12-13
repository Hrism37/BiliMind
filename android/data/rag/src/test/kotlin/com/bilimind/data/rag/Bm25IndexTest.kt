package com.bilimind.data.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Bm25Index] 的纯 JVM 单测。
 *
 * **期望值不是手算的，是用同一公式的 Python 实现（`math.log` 双精度）算出来后写死的**，
 * 精度取 1e-9。这样做的目的不是炫技，而是让「改公式」这件事必须显式改测试 ——
 * 如果只断言「A 的分数比 B 高」，那么把 k1 从 1.2 改成 2.0 测试依然全绿，
 * 而 BM25 的具体形态恰恰是 docs/01 第 8.1 节指定的契约。
 *
 * 一个必须诚实说明的局限：**这些数值验证的是「公式实现与我的推导一致」，
 * 不是「公式符合信息检索理论」**。若 docs 的 k1/b 取值本身不合适，单测发现不了。
 */
class Bm25IndexTest {

    private fun index(docs: List<IndexedDoc>): Bm25Index {
        val idx = Bm25Index()
        idx.build(docs)
        return idx
    }

    /** 三个文档的公共样本，多个用例复用，保证彼此的期望值互相印证。 */
    private val threeDocs = listOf(
        IndexedDoc("d1", listOf("apple", "apple", "banana")),
        IndexedDoc("d2", listOf("apple", "banana", "cherry")),
        IndexedDoc("d3", listOf("banana", "banana", "banana", "durian")),
    )

    // ---------- 建索引 ----------

    @Test
    fun `建索引后文档数与平均长度正确`() {
        val idx = index(threeDocs)
        assertEquals(3, idx.docCount)
        // (3 + 3 + 4) / 3
        assertEquals(10.0 / 3.0, idx.avgDocLength, 1e-12)
    }

    @Test
    fun `文档频率正确`() {
        val idx = index(threeDocs)
        assertEquals("apple 出现在 d1 d2", 2, idx.docFreq("apple"))
        assertEquals("banana 三个文档都有", 3, idx.docFreq("banana"))
        assertEquals("cherry 只出现在 d2", 1, idx.docFreq("cherry"))
        assertEquals("不存在的词元", 0, idx.docFreq("zzz"))
    }

    @Test
    fun `重复 segmentId 时后者覆盖前者且只计一次文档数`() {
        // 调用方合并多路检索结果时可能重复，静默去重比抛异常更适合检索场景。
        val idx = index(
            listOf(
                IndexedDoc("same", listOf("a")),
                IndexedDoc("same", listOf("b", "b")),
                IndexedDoc("other", listOf("c")),
            ),
        )
        assertEquals(2, idx.docCount)
        // 后者覆盖 → "same" 的长度是 2 而不是 1。
        assertEquals((2 + 1).toDouble() / 2, idx.avgDocLength, 1e-12)
    }

    // ---------- IDF ----------

    @Test
    fun `IDF 恒为正即使词元出现在全部文档中`() {
        // 这是选择 ln(1 + x) 变体的**唯一理由**：教科书原式在这里会给出负数，
        // 导致「命中越多的文档扣分越多」。转写片段主题集中，这种词元非常常见。
        val idx = index(threeDocs)
        for (term in listOf("apple", "banana", "cherry", "durian")) {
            assertTrue("IDF($term) 必须为正，实际 ${idx.idf(term)}", idx.idf(term) > 0.0)
        }
    }

    @Test
    fun `稀有词 IDF 高于常见词`() {
        val idx = index(threeDocs)
        // cherry/durian 只出现 1 次，banana 出现 3 次。
        assertTrue(idx.idf("cherry") > idx.idf("apple"))
        assertTrue(idx.idf("apple") > idx.idf("banana"))
    }

    @Test
    fun `IDF 具体数值与公式一致`() {
        val idx = index(threeDocs)
        // ln((3-2+0.5)/(2+0.5) + 1) = ln(1.6) = 0.47000362924573563
        assertEquals(0.47000362924573563, idx.idf("apple"), 1e-12)
        // ln((3-3+0.5)/(3+0.5) + 1) = ln(1.142857...) = 0.13353139262452257
        assertEquals(0.13353139262452257, idx.idf("banana"), 1e-12)
        // ln((3-1+0.5)/(1+0.5) + 1) = ln(2.666...) = 0.9808292530117263
        assertEquals(0.9808292530117263, idx.idf("cherry"), 1e-12)
    }

    // ---------- 打分 ----------

    @Test
    fun `单词元打分与公式一致`() {
        val idx = index(threeDocs)
        val hits = idx.search(listOf("cherry"), 10)
        assertEquals(1, hits.size)
        assertEquals("d2", hits[0].segmentId)
        assertEquals(1.0226655718605677, hits[0].score, 1e-12)
    }

    @Test
    fun `多词元分数为各词元贡献之和且排序正确`() {
        val idx = index(threeDocs)
        // 查询 apple + banana：d1 两个都命中且 apple 出现两次 → 分最高；
        // d2 两个都命中各一次；d3 只命中 banana。
        val hits = idx.search(listOf("apple", "banana"), 10)
        assertEquals(listOf("d1", "d2", "d3"), hits.map { it.segmentId })
        assertEquals(0.8041839475555681, hits[0].score, 1e-12)
        assertEquals(0.6292782218552455, hits[1].score, 1e-12)
        assertEquals(0.20121168751640392, hits[2].score, 1e-12)
    }

    @Test
    fun `词频饱和即 tf 翻倍分数不翻倍`() {
        val idx = index(
            listOf(
                IndexedDoc("once", listOf("x", "y")),
                IndexedDoc("twice", listOf("x", "x")),
            ),
        )
        val hits = idx.search(listOf("x"), 10).associateBy { it.segmentId }
        val once = hits.getValue("once").score
        val twice = hits.getValue("twice").score
        // 朴素 TF（分数与词频成正比）下 twice 会是 once 的两倍，BM25 的 k1 压住了它。
        assertTrue("twice 应高于 once", twice > once)
        assertTrue("但不应达到两倍，实际 ${twice / once}", twice / once < 2.0)
    }

    @Test
    fun `短文档在词频相同时得分更高即长度归一化生效`() {
        val idx = index(
            listOf(
                IndexedDoc("short", listOf("t")),
                IndexedDoc("long", listOf("t", "f", "g")),
            ),
        )
        val hits = idx.search(listOf("t"), 10).associateBy { it.segmentId }
        assertTrue(
            "短文档应得分更高",
            hits.getValue("short").score > hits.getValue("long").score,
        )
    }

    // ---------- 排序与截断 ----------

    @Test
    fun `同分时按 segmentId 升序保证结果确定`() {
        // 两个文档内容完全相同 → 同分。若不写二级排序键，结果会随 HashMap 迭代顺序变化，
        // 单测就会随机失败。
        val idx = index(listOf(IndexedDoc("b", listOf("x")), IndexedDoc("a", listOf("x"))))
        val hits = idx.search(listOf("x"), 10)
        assertEquals(listOf("a", "b"), hits.map { it.segmentId })
    }

    @Test
    fun `topK 截断返回分数最高的前 K 个`() {
        val idx = index(threeDocs)
        val hits = idx.search(listOf("apple", "banana"), 2)
        assertEquals(2, hits.size)
        assertEquals(listOf("d1", "d2"), hits.map { it.segmentId })
    }

    // ---------- 边界 ----------

    @Test
    fun `未命中或空查询返回空列表而不是零分文档`() {
        val idx = index(threeDocs)
        assertEquals(emptyList<ScoredDoc>(), idx.search(listOf("zzz"), 10))
        assertEquals(emptyList<ScoredDoc>(), idx.search(emptyList(), 10))
        assertEquals(emptyList<ScoredDoc>(), idx.search(listOf("apple"), 0))
        assertEquals(emptyList<ScoredDoc>(), idx.search(listOf("apple"), -1))
    }

    @Test
    fun `未建索引时查询返回空且不抛异常`() {
        val idx = Bm25Index()
        assertEquals(0, idx.docCount)
        assertEquals(0.0, idx.avgDocLength, 1e-12)
        assertEquals(emptyList<ScoredDoc>(), idx.search(listOf("apple"), 10))
    }

    @Test
    fun `全部文档词元为空时 avgdl 为 0 且打分不产生 NaN`() {
        // 退化场景：整段转写全是标点。若不防除零，lengthRatio 会产生 NaN，
        // 而 NaN 会通过 merge(Double::plus) 污染所有分数，最终排序结果不可预测。
        val idx = index(listOf(IndexedDoc("e1", emptyList()), IndexedDoc("e2", emptyList())))
        assertEquals(2, idx.docCount)
        assertEquals(0.0, idx.avgDocLength, 1e-12)
        assertEquals(emptyList<ScoredDoc>(), idx.search(listOf("apple"), 10))
    }

    @Test
    fun `重复查询词元不重复计分`() {
        // 「关键词 关键词 关键词」这类手抖输入不该拿到三倍分。
        val idx = index(threeDocs)
        val single = idx.search(listOf("cherry"), 10)
        val triple = idx.search(listOf("cherry", "cherry", "cherry"), 10)
        assertEquals(single.size, triple.size)
        assertEquals(single[0].score, triple[0].score, 1e-12)
    }

    @Test
    fun `重复 build 是幂等的`() {
        val idx = Bm25Index()
        idx.build(threeDocs)
        val first = idx.search(listOf("apple", "banana"), 10)
        idx.build(threeDocs)
        val second = idx.search(listOf("apple", "banana"), 10)
        assertEquals(first.map { it.segmentId }, second.map { it.segmentId })
        assertEquals(first[0].score, second[0].score, 1e-12)
    }
}
