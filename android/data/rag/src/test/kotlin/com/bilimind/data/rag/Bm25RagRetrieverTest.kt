package com.bilimind.data.rag

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Bm25RagRetriever] 的单测。
 *
 * 这里**没有** `kotlinx-coroutines-test`（`libs.versions.toml` 里没有这个坐标，
 * 而 toml 由 lead 维护、本任务不允许改），所以用 `runBlocking` + `Dispatchers.Unconfined`
 * 直接跑。对本类来说这已经够用：它的 suspend 语义只体现在「切到 IO 调度器」和
 * 「用 Mutex 串行化缓存」，没有任何 delay/超时/虚拟时间的需求。
 *
 * `AppDispatchers` 全部换成 `Dispatchers.Unconfined`，避免 `DefaultAppDispatchers.main`
 * 在 JVM 单测里访问 Android 主线程 Looper 而崩（`kotlinx-coroutines-android` 的
 * `Dispatchers.Main` 在纯 JVM 环境下会抛异常）。
 *
 * 同样诚实声明局限：**没有 Room、没有 SQLite、没有 Robolectric**。
 * 这里测的是「拿到给定候选后，BM25 与缓存的行为」，
 * `searchSegments` 的 SQL 正确性由 :core:database 的 KSP 编译期校验兜底，不是本测试的范围。
 */
class Bm25RagRetrieverTest {

    // ---------- 测试替身 ----------

    private val unconfinedDispatchers = object : AppDispatchers {
        override val io = Dispatchers.Unconfined
        override val default = Dispatchers.Unconfined
        override val main = Dispatchers.Unconfined
    }

    /**
     * 假的转写仓储。
     *
     * 只实现 `searchSegments` 的**子串包含**语义（与 `TranscriptDao` 的 `LIKE '%kw%'` 对齐），
     * 其余方法抛异常 —— 让「检索器误调了不该调的方法」在测试里立刻暴露，
     * 而不是悄悄返回 null 让问题藏到线上。
     */
    private class FakeTranscriptRepository(
        private val segments: List<TranscriptSegment>,
    ) : TranscriptRepository {

        /** 记录每次查询用的关键词，用来断言「检索器到底查了哪些词」。 */
        val queriedKeywords = ArrayList<String>()

        override suspend fun searchSegments(
            bvid: String,
            keyword: String,
            limit: Int,
        ): List<TranscriptSegment> {
            queriedKeywords.add(keyword)
            // 大小写不敏感，模拟 SQLite 的 LIKE。
            val needle = keyword.lowercase()
            return segments
                .filter { it.videoId == bvid && it.text.lowercase().contains(needle) }
                .take(limit)
        }

        override suspend fun getTranscript(bvid: String, cid: Long): Transcript? =
            error("Bm25RagRetriever 不应调用 getTranscript（它拿不到 cid）")

        override fun observeTranscript(bvid: String, cid: Long): Flow<Transcript?> =
            flowOf(null)

        override suspend fun saveTranscript(transcript: Transcript): AppResult<Unit> =
            error("检索器是只读的，不应调用 saveTranscript")

        override suspend fun deleteTranscript(bvid: String, cid: Long): AppResult<Unit> =
            error("检索器是只读的，不应调用 deleteTranscript")
    }

    private fun segment(
        id: String,
        text: String,
        start: Long? = null,
        end: Long? = null,
        order: Int = 0,
        videoId: String = "BV1",
    ): TranscriptSegment = TranscriptSegment(
        segmentId = id,
        videoId = videoId,
        partId = 1L,
        orderIndex = order,
        startTime = start,
        endTime = end,
        text = text,
        provider = "test",
        model = "test",
        timestampType = if (start == null) TimestampType.UNKNOWN else TimestampType.SENTENCE_LEVEL,
    )

    // ---------- 基本检索 ----------

    @Test
    fun `检索返回真实分数而非固定值`() = runBlocking {
        // 这是本任务的核心目的：替换掉 core:database 里 score 恒为 1.0 的实现。
        val repo = FakeTranscriptRepository(
            listOf(
                segment("s1", "机器学习的入门介绍", start = 0, order = 0),
                segment("s2", "深度学习与机器学习的关系", start = 10, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "机器学习", 10)

        assertTrue("应至少命中一个片段", hits.isNotEmpty())
        val scores = hits.map { it.score }
        assertTrue("分数不能全是 1.0", scores.any { it != 1.0 })
        assertTrue("分数必须为正", scores.all { it > 0.0 })
    }

    @Test
    fun `BM25 排序把更相关的片段排在前面`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(
                // s1 只提一次「神经网络」，且夹在很多无关字里（长文档）。
                segment("s1", "今天天气很好我们来讲神经网络但主要还是讲别的乱七八糟的内容", start = 0, order = 0),
                // s2 短且密集地提到「神经网络」。
                segment("s2", "神经网络神经网络训练", start = 10, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "神经网络", 10)

        assertTrue("应命中", hits.isNotEmpty())
        // 注意：返回结果按**时间**排序（见下一个用例），所以这里断言「分数最高的那个是 s2」
        // 而不是「hits[0] 是 s2」。
        val best = hits.maxByOrNull { it.score }
        assertEquals("s2", best?.segmentId)
    }

    // ---------- 时间排序（docs 第 8.1 节第 3 步） ----------

    @Test
    fun `结果按时间升序返回而不是按分数`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(
                // 时间最晚但文本最相关。
                segment("late", "神经网络神经网络神经网络", start = 300, order = 2),
                // 时间最早但相关度低。
                segment("early", "随便提一句神经网络", start = 10, order = 0),
                segment("mid", "神经网络的应用", start = 100, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "神经网络", 10)

        assertEquals(listOf("early", "mid", "late"), hits.map { it.segmentId })
        // 但分数仍然是有区分度的：late 分数最高。
        val byId = hits.associateBy { it.segmentId }
        assertTrue(byId.getValue("late").score > byId.getValue("early").score)
    }

    @Test
    fun `startTime 为 null 的片段排在最后且不被丢弃`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(
                segment("noTime", "神经网络没有时间戳", start = null, order = 0),
                segment("timed", "神经网络有时间戳", start = 50, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "神经网络", 10)

        assertEquals(2, hits.size)
        assertEquals(listOf("timed", "noTime"), hits.map { it.segmentId })
        assertNull(hits[1].startTime)
    }

    // ---------- 契约透传 ----------

    @Test
    fun `timestampType 原样透传不做推断`() = runBlocking {
        // 契约明确禁止把 CHUNK_LEVEL 伪装成 SENTENCE_LEVEL。本层绝不能自作聪明。
        val repo = FakeTranscriptRepository(
            listOf(
                TranscriptSegment(
                    segmentId = "chunk",
                    videoId = "BV1",
                    partId = 1L,
                    orderIndex = 0,
                    startTime = 0,
                    endTime = 30,
                    text = "这是分块级别的神经网络内容",
                    provider = "test",
                    model = "test",
                    timestampType = TimestampType.CHUNK_LEVEL,
                ),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "神经网络", 10)

        assertEquals(1, hits.size)
        assertEquals(TimestampType.CHUNK_LEVEL, hits[0].timestampType)
        assertEquals(0L, hits[0].startTime)
        assertEquals(30L, hits[0].endTime)
        assertEquals("这是分块级别的神经网络内容", hits[0].text)
    }

    // ---------- 缓存 ----------

    @Test
    fun `同一视频的候选池跨查询累积`() = runBlocking {
        // 这是缓存策略的核心收益：契约缺口让检索器只能按词元「捞」，捞到的池会随提问
        // 逐渐逼近全库。第二个问题捞到的片段必须并入池，而不是把第一个问题的结果丢掉。
        val repo = FakeTranscriptRepository(
            listOf(
                segment("s1", "机器学习的入门介绍", start = 0, order = 0),
                segment("s2", "神经网络的结构", start = 10, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        assertEquals(listOf("s1"), retriever.retrieve("BV1", "机器学习", 10).map { it.segmentId })
        assertEquals(listOf("s2"), retriever.retrieve("BV1", "神经网络", 10).map { it.segmentId })

        // 池已含两个片段：回到第一个问题时，仍然只命中 s1（s2 不含「机器」相关词元），
        // 说明池没有因为换问题而被清空。
        assertEquals(listOf("s1"), retriever.retrieve("BV1", "机器学习", 10).map { it.segmentId })
        assertEquals(1, retriever.cachedVideoCount())
    }

    @Test
    fun `重复相同查询结果与分数完全一致`() = runBlocking {
        // 索引重建与否都不能影响结果。这条守的是「重建是幂等的」这个前提。
        val repo = FakeTranscriptRepository(
            listOf(
                segment("s1", "机器学习入门", start = 0, order = 0),
                segment("s2", "机器学习进阶与神经网络", start = 10, order = 1),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val first = retriever.retrieve("BV1", "机器学习", 10)
        val second = retriever.retrieve("BV1", "机器学习", 10)

        assertEquals(first.map { it.segmentId }, second.map { it.segmentId })
        for (i in first.indices) {
            assertEquals(first[i].score, second[i].score, 1e-12)
        }
    }

    @Test
    fun `invalidate 后该视频缓存被移除`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(segment("s1", "机器学习的介绍", start = 0)),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        retriever.retrieve("BV1", "机器学习", 10)
        assertEquals(1, retriever.cachedVideoCount())

        retriever.invalidate("BV1")
        assertEquals(0, retriever.cachedVideoCount())

        // 失效后仍能正常工作（会重新建池）。
        assertEquals(listOf("s1"), retriever.retrieve("BV1", "机器学习", 10).map { it.segmentId })
    }

    @Test
    fun `缓存按视频隔离`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(
                segment("a1", "神经网络在 A 视频", start = 0, videoId = "BVA"),
                segment("b1", "神经网络在 B 视频", start = 0, videoId = "BVB"),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hitsA = retriever.retrieve("BVA", "神经网络", 10)
        val hitsB = retriever.retrieve("BVB", "神经网络", 10)

        assertEquals(listOf("a1"), hitsA.map { it.segmentId })
        assertEquals(listOf("b1"), hitsB.map { it.segmentId })
        assertEquals(2, retriever.cachedVideoCount())
    }

    // ---------- 边界 ----------

    @Test
    fun `空 bvid 或非正 topK 直接返回空且不访问数据源`() = runBlocking {
        val repo = FakeTranscriptRepository(listOf(segment("s1", "机器学习", start = 0)))
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        assertEquals(emptyList<Any>(), retriever.retrieve("", "机器学习", 10))
        assertEquals(emptyList<Any>(), retriever.retrieve("BV1", "机器学习", 0))
        assertEquals(emptyList<Any>(), retriever.retrieve("BV1", "机器学习", -1))
        assertEquals("不该访问数据源", 0, repo.queriedKeywords.size)
    }

    @Test
    fun `无匹配时返回空列表`() = runBlocking {
        val repo = FakeTranscriptRepository(listOf(segment("s1", "完全无关的内容", start = 0)))
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val hits = retriever.retrieve("BV1", "神经网络", 10)

        assertEquals(emptyList<Any>(), hits)
    }

    @Test
    fun `纯停用词问句退回未过滤词元而不是直接返回空`() = runBlocking {
        // 「这个视频讲了什么」切完是 2-gram：这个/个视/视频/频讲/讲了/了什/什么，
        // 其中「这个」「什么」是停用词，但还有「视频」等内容词 —— 不会被全部过滤。
        // 真正会全空的是更极端的问句，这里用「这个什么」验证兜底路径确实被走到。
        val repo = FakeTranscriptRepository(listOf(segment("s1", "讲了什么内容呢", start = 0)))
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val tokens = retriever.resolveScoringTokens("这个什么")
        assertTrue("不应返回空词元", tokens.isNotEmpty())
        // 过滤后为空 → 退回 tokenizeRaw 的结果，两者应完全一致。
        assertEquals(Tokenizer.tokenizeRaw("这个什么"), tokens)

        val hits = retriever.retrieve("BV1", "这个什么", 10)
        // 兜底后能捞出候选（虽然排序质量有限），而不是断言「没有相关内容」。
        assertTrue("兜底路径应能捞出候选", hits.isNotEmpty())
    }

    @Test
    fun `普通问句用过滤后的词元`() = runBlocking {
        val repo = FakeTranscriptRepository(emptyList())
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        val tokens = retriever.resolveScoringTokens("机器学习的原理")

        assertEquals(Tokenizer.tokenize("机器学习的原理"), tokens)
        assertTrue("应含内容词", tokens.contains("机器"))
    }

    @Test
    fun `空白问句返回空词元`() = runBlocking {
        val repo = FakeTranscriptRepository(emptyList())
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        assertEquals(emptyList<String>(), retriever.resolveScoringTokens(""))
        assertEquals(emptyList<String>(), retriever.resolveScoringTokens("   "))
    }

    @Test
    fun `invalidateAll 清空全部缓存`() = runBlocking {
        val repo = FakeTranscriptRepository(
            listOf(
                segment("a1", "神经网络 A", start = 0, videoId = "BVA"),
                segment("b1", "神经网络 B", start = 0, videoId = "BVB"),
            ),
        )
        val retriever = Bm25RagRetriever(repo, unconfinedDispatchers)

        retriever.retrieve("BVA", "神经网络", 10)
        retriever.retrieve("BVB", "神经网络", 10)
        assertEquals(2, retriever.cachedVideoCount())

        retriever.invalidateAll()
        assertEquals(0, retriever.cachedVideoCount())
    }
}
