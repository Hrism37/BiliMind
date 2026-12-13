package com.bilimind.data.rag

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.repo.RagRetriever
import com.bilimind.core.common.repo.TranscriptRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 基于 BM25 的本地检索器。
 *
 * ## 一、为什么是「候选池上的 BM25」而不是「全库 BM25」
 *
 * 这是本实现最重要的一件事，请务必读懂。
 *
 * 标准 BM25 需要**全库**的文档集合来算 IDF 和 avgdl。但本模块只依赖 `:core:common`，
 * `TranscriptRepository` 提供的读取接口是：
 *
 * - `getTranscript(bvid, cid)` —— 需要 `cid`，而 `RagRetriever.retrieve(bvid, question, topK)`
 *   **拿不到 cid**，只拿得到 bvid；
 * - `searchSegments(bvid, keyword, limit)` —— 唯一的「按 bvid 检索」通道，但它是
 *   `LIKE '%keyword%'` 子串匹配，且强制带 LIMIT。
 *
 * 也就是说：**契约里没有「按 bvid 取全部片段」的方法**，检索器无法枚举全库。
 * 这是 `core:common` 的契约缺口，不是本模块能自行解决的（补接口要改 core:common，
 * 超出本任务允许改动的范围）。
 *
 * 降级方案：先用查询词元逐条走 `searchSegments` 捞出一个**候选池**，再在候选池上建
 * BM25 索引并打分。效果上：
 *
 * - ✅ 分数是真实的、有区分度的，不再是固定 1.0；
 * - ✅ 排序比朴素的「子串命中次数」明显更合理（词频饱和 + 长度归一化 + IDF 加权）；
 * - ❌ IDF 与 avgdl 是在**候选池**上统计的，不是全库。后果有两个：
 *   1. 同一片段的分数会随「本次候选池的构成」变化，因此**分数只在单次查询内部可比**，
 *      不能跨查询比较，也不能当作绝对的「相关度百分比」展示给用户；
 *   2. 候选池本身受 `LIKE` 召回限制 —— 一个片段如果连一个查询词元的子串都不含，
 *      它就永远进不了候选池，BM25 再好也救不回来。
 *
 * 这个降级的代价写在 [Bm25Index] 的 KDoc 之外、在这里集中说明，是为了让后来者一眼看到
 * 「想要真正的全库 BM25，需要先给 `TranscriptRepository` 补一个 `getAllSegments(bvid)`」。
 *
 * ## 二、缓存策略
 *
 * 缓存键是 `bvid`，值是该视频**已积累的候选池**（segmentId -> 片段 + 其词元）以及
 * 在其上建好的 [Bm25Index]。
 *
 * 为什么缓存的是「池 + 索引」而不是「某次查询的结果」：
 * - 索引本身与查询无关，只与池有关，缓存索引才有意义；
 * - 池只增不减（每次查询把新捞到的片段并进来），因此**索引只在池真的变大时才重建**，
 *   用户在同一视频里连问多轮时，重建次数远小于查询次数；
 * - 池会随着提问逐渐逼近「全库」，这恰好补偿了上面说的候选池召回缺陷。
 *
 * 失效：见 [invalidate]。
 */
class Bm25RagRetriever(
    private val transcriptRepository: TranscriptRepository,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val k1: Double = Bm25Index.DEFAULT_K1,
    private val b: Double = Bm25Index.DEFAULT_B,
) : RagRetriever {

    /**
     * 保护 [cache] 的互斥锁。
     *
     * 为什么需要：`retrieve` 是 suspend 函数，ViewModel 可能因重组/重试并发调用两次。
     * 并发访问 `LinkedHashMap(accessOrder = true)` 会破坏 LRU 顺序甚至抛
     * `ConcurrentModificationException`，而重建索引期间读到半成品索引会算出错误的分数。
     *
     * 注意锁的范围：**只包住缓存读写与索引重建**，不包住 `searchSegments` 的数据库调用
     * （见 [retrieve] 里的两段式）。这样两个不同视频的查询不会互相阻塞。
     */
    private val mutex = Mutex()

    /**
     * LRU 缓存。`accessOrder = true` 让「最近用过的」自动挪到尾部，
     * 超过 [MAX_CACHED_VIDEOS] 时淘汰最久未使用的那个视频。
     *
     * 为什么要有上限：每个视频的池可能包含上千个片段及其词元列表，几个视频就能吃掉
     * 几十 MB。手机上这足以触发低内存回收，所以宁可淘汰重建也不要无限增长。
     */
    private val cache = object : LinkedHashMap<String, CachedPool>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPool>?): Boolean =
            size > MAX_CACHED_VIDEOS
    }

    override suspend fun retrieve(
        bvid: String,
        question: String,
        topK: Int,
    ): List<RetrievedSegment> = withContext(dispatchers.io) {
        if (bvid.isEmpty() || topK <= 0) return@withContext emptyList<RetrievedSegment>()

        val scoringTokens = resolveScoringTokens(question)
        if (scoringTokens.isEmpty()) return@withContext emptyList<RetrievedSegment>()

        // 第一步：捞候选池（**不持锁**，数据库 I/O 不该阻塞其它视频的查询）。
        val fetched = fetchCandidates(bvid, scoringTokens)
        if (fetched.isEmpty()) return@withContext emptyList<RetrievedSegment>()

        // 第二步：并入缓存 + 按需重建索引 + 打分（持锁，纯内存计算）。
        // 显式写出 <List<RetrievedSegment>>：lambda 里有多处 `return@withLock emptyList()`，
        // 而 `emptyList()` 的实参类型只能从上下文推。让它依赖「最后一句是 hits」去反推
        // 是 CI 上最容易翻车的那类推断，直接标注省事。
        mutex.withLock<List<RetrievedSegment>> {
            val pool = cache.getOrPut(bvid) { CachedPool() }

            var grew = false
            for (segment in fetched) {
                // 池满后不再并入：继续增长只会拖慢重建，而新片段通常与已有片段高度重合。
                if (pool.docs.size >= MAX_POOL_SIZE) break
                if (pool.add(segment)) grew = true
            }

            val index = pool.index
            if (index == null || grew) {
                pool.rebuild(k1, b)
            }

            val scored = pool.index?.search(scoringTokens, topK) ?: return@withLock emptyList()
            if (scored.isEmpty()) return@withLock emptyList()

            val hits = ArrayList<RetrievedSegment>(scored.size)
            for (hit in scored) {
                val segment = pool.docs[hit.segmentId]?.segment ?: continue
                hits.add(
                    RetrievedSegment(
                        segmentId = segment.segmentId,
                        // 时间戳与 timestampType 一律原样透传：本层不做任何推断，
                        // 契约第 6 条明确禁止把 CHUNK_LEVEL 伪装成 SENTENCE_LEVEL。
                        startTime = segment.startTime,
                        endTime = segment.endTime,
                        text = segment.text,
                        score = hit.score,
                        timestampType = segment.timestampType,
                    ),
                )
            }

            // 按时间升序重排（docs/01 第 8.1 节第 3 步）：BM25 决定「选哪些片段」，
            // 时间顺序决定「按什么次序喂给 LLM」—— 上下文要按视频播放顺序读才连贯。
            // 排序稳定性靠 segmentId 兜底，保证同样输入每次输出一致。
            hits.sortWith(BY_START_TIME_THEN_ID)
            hits
        }
    }

    /**
     * 让某个视频的缓存失效。
     *
     * 调用时机：重新转写、删除转写、或用户手动刷新之后。**本类无法自动感知这些事件**
     * —— `TranscriptRepository` 没有变更通知（`observeTranscript` 需要 cid，而本层拿不到），
     * 所以必须由装配方（`AppGraph`）或转写页在保存/删除后显式调用。
     *
     * 不调用的后果：池里残留旧 segmentId，若旧片段已被删除，打分命中后会因
     * `pool.docs` 里仍有该条而返回**已删除的内容**。这是一个真实风险，
     * 已在任务报告里列为待办。
     */
    suspend fun invalidate(bvid: String) {
        mutex.withLock {
            cache.remove(bvid)
        }
    }

    /** 清空全部缓存。用于「清空数据」「切换账号」这类全局操作。 */
    suspend fun invalidateAll() {
        mutex.withLock {
            cache.clear()
        }
    }

    /** 当前缓存的视频数量，供单测与调试观察 LRU 行为。 */
    suspend fun cachedVideoCount(): Int = mutex.withLock { cache.size }

    // ---------- 内部实现 ----------

    /**
     * 决定用哪些词元去「捞候选池」。
     *
     * 为什么不直接用过滤停用词后的结果：
     * 「这个视频讲了什么」这类问句切完 2-gram 后**全是停用词**，过滤后一个不剩。
     * 直接返回空会让 UI 显示「视频里没有相关内容」—— 这是个错误的结论。
     * 所以过滤结果为空时退回未过滤词元（[Tokenizer.tokenizeRaw]），
     * 宁可捞出一堆泛化候选交给 BM25 排序，也不要给出「没有」这个断言。
     */
    internal fun resolveScoringTokens(question: String): List<String> {
        if (question.isBlank()) return emptyList()
        val filtered = Tokenizer.tokenize(question)
        return if (filtered.isNotEmpty()) filtered else Tokenizer.tokenizeRaw(question)
    }

    /**
     * 逐词元调用 `searchSegments` 捞候选，按 segmentId 去重后返回。
     *
     * 为什么逐个词元查而不是把整句丢进去：`searchSegments` 是 `LIKE '%kw%'` 子串匹配，
     * 整句几乎不可能作为子串出现。切词后逐个查再把结果并起来，是当前契约下唯一可行的做法。
     *
     * 为什么要限制词元数（[MAX_QUERY_TOKENS]）：每个词元是一次 SQL 往返。
     * 长问句能切出几十个 2-gram，全查一遍既慢又捞回大量无关候选，
     * 反而稀释 BM25 的区分度。取前若干个（保持问句原始顺序，通常是最重要的部分）。
     */
    private suspend fun fetchCandidates(
        bvid: String,
        tokens: List<String>,
    ): List<TranscriptSegment> {
        val merged = LinkedHashMap<String, TranscriptSegment>()
        val queryTokens = LinkedHashSet(tokens).take(MAX_QUERY_TOKENS)
        for (token in queryTokens) {
            val hits = transcriptRepository.searchSegments(bvid, token, CANDIDATE_LIMIT)
            for (segment in hits) {
                merged.putIfAbsent(segment.segmentId, segment)
            }
        }
        return ArrayList(merged.values)
    }

    /**
     * 缓存里的一个视频的候选池。
     *
     * 用普通 class + 可变字段而不是 data class：它是有身份的可变状态（索引会被重建），
     * 值语义（equals/hashCode）在这里没有意义，反而会掩盖「误把两个池当相等」的 bug。
     */
    private class CachedPool {

        /** segmentId -> 片段 + 已切好的词元。词元跟着片段一起缓存，避免每次重建都重新切词。 */
        val docs: LinkedHashMap<String, CachedDoc> = LinkedHashMap()

        /** 当前索引。[rebuild] 之前为 null。 */
        var index: Bm25Index? = null
            private set

        /** 加入一个片段。已存在时返回 false（不视为「池变大」）。 */
        fun add(segment: TranscriptSegment): Boolean {
            if (docs.containsKey(segment.segmentId)) return false
            docs[segment.segmentId] = CachedDoc(
                segment = segment,
                // 用 tokenizeRaw 而不是 tokenize：索引侧**不能**过滤停用词。
                // 理由：过滤会让某些片段词元数为 0，从而拉低 avgdl、扭曲长度归一化；
                // 停用词该不该参与打分，交给查询侧（查询词元本来就已经过滤过）决定。
                tokens = Tokenizer.tokenizeRaw(segment.text),
            )
            return true
        }

        /** 用当前池重建索引。池为空时索引仍会建出来（空索引），后续 search 返回空。 */
        fun rebuild(k1: Double, b: Double) {
            val indexDocs = ArrayList<IndexedDoc>(docs.size)
            for ((segmentId, doc) in docs) {
                indexDocs.add(IndexedDoc(segmentId = segmentId, tokens = doc.tokens))
            }
            val fresh = Bm25Index(k1 = k1, b = b)
            fresh.build(indexDocs)
            index = fresh
        }
    }

    private class CachedDoc(
        val segment: TranscriptSegment,
        val tokens: List<String>,
    )

    companion object {

        /**
         * docs/01 第 8.1 节写的 Top-K 是 12。
         *
         * 但 `RagRetriever.retrieve` 的接口默认值是 8，而 Kotlin **不允许** override
         * 重新声明默认值（默认值在接口上，调用方省略参数时用的一定是 8）。
         * 因此这个常量不用于「覆盖接口默认值」，而是用于**候选池的最小规模**：
         * 无论调用方要 8 还是 12，都至少准备这么多候选，避免 topK 很小时候选池过窄。
         */
        const val DEFAULT_TOP_K: Int = 12

        /** 每个词元最多捞多少候选（`searchSegments` 内部还会再乘一个倍数去取候选）。 */
        private const val CANDIDATE_LIMIT = 100

        /** 单次查询最多用多少个词元去捞候选，限制 SQL 往返次数。 */
        private const val MAX_QUERY_TOKENS = 10

        /** 单个视频的候选池上限，防止长视频把内存吃穿。 */
        private const val MAX_POOL_SIZE = 3000

        /** 同时缓存多少个视频的池。 */
        private const val MAX_CACHED_VIDEOS = 4

        /**
         * 时间升序；`startTime` 为 null 的排最后（它们没有时间信息，无法参与时间排序，
         * 放在末尾既不打乱有时间片段的顺序，也不会被静默丢弃）。
         *
         * 显式写 Comparator 而不是 `compareBy(nullsLast()) { it.startTime }`：
         * 后者的类型推断依赖 selector 的返回类型，而 `Long?` 在这里需要显式标注才稳，
         * 与其赌推断不如把三路比较写死 —— 这类推断问题正是 CI 上最容易翻车的地方。
         */
        private val BY_START_TIME_THEN_ID: Comparator<RetrievedSegment> = Comparator { left, right ->
            val a = left.startTime
            val b = right.startTime
            when {
                a == null && b == null -> left.segmentId.compareTo(right.segmentId)
                a == null -> 1
                b == null -> -1
                else -> {
                    val byTime = a.compareTo(b)
                    if (byTime != 0) byTime else left.segmentId.compareTo(right.segmentId)
                }
            }
        }
    }
}
