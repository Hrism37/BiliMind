package com.bilimind.data.rag

import kotlin.math.ln

/**
 * 单篇文档的索引输入。
 *
 * 只有 `segmentId` 和 `tokens` 两个字段，**不带任何业务字段**：
 * 打分只需要这两样，而把 `RetrievedSegment` 之类的领域对象塞进来会让本类依赖
 * `core:common` 的模型、进而难以用纯 JVM 单测覆盖。调用方（[Bm25RagRetriever]）
 * 自己维护 `segmentId -> 业务对象` 的旁表，命中后回查即可。
 *
 * 这也是为什么本类可以完全没有 Android 依赖：它只认字符串和数字。
 */
data class IndexedDoc(
    /** 稳定标识。同一索引内必须唯一，重复会覆盖。 */
    val segmentId: String,
    /** 已切好、已过滤停用词、**未去重**的词元序列（保留词频）。 */
    val tokens: List<String>,
)

/** 打分结果。 */
data class ScoredDoc(
    val segmentId: String,
    val score: Double,
)

/**
 * 纯内存 BM25 倒排索引。
 *
 * 参数取 docs/01 第 8.1 节指定的 `k1 = 1.2, b = 0.75`：
 * - `k1` 控制词频饱和速度。1.2 意味着一个词元出现 3~4 次后边际收益就基本消失，
 *   这符合「转写片段里某个词重复出现不代表相关度线性上升」的直觉；
 * - `b` 控制长度归一化强度。0.75 表示部分归一化 —— 长片段天然更容易命中词元，
 *   但完全归一化（b=1）会让「一句话的关键片段」压过「一段话的完整解释」，对 LLM 上下文不利。
 *
 * 本类**不是线程安全**的：[build] 之后再 [search] 是只读的，调用方需保证 build 与 search
 * 不并发。`Bm25RagRetriever` 在协程里串行使用它。
 */
class Bm25Index(
    private val k1: Double = DEFAULT_K1,
    private val b: Double = DEFAULT_B,
) {

    // ---------- 索引结构 ----------

    /** 词元 -> (文档下标 -> 该文档内的词频)。用下标而不是 segmentId 作 key，省内存且 hash 更快。 */
    private var postings: Map<String, Map<Int, Int>> = emptyMap()

    /** 下标 -> segmentId，用于把打分结果翻回业务 id。 */
    private var docIds: List<String> = emptyList()

    /** 每篇文档长度（词元总数，含重复）。 */
    private var docLengths: IntArray = IntArray(0)

    /** 平均文档长度。空索引时为 0。 */
    var avgDocLength: Double = 0.0
        private set

    /** 已建索引的文档数。 */
    var docCount: Int = 0
        private set

    /**
     * 重建索引。**幂等**：重复调用等价于换一批文档，不会累积旧数据。
     *
     * 为什么不做增量更新：转写片段是一次性写入、很少变更的数据（重新转写会整批替换），
     * 增量维护倒排索引的复杂度（删除时要回收 postings 里的下标）换不来实际收益。
     */
    fun build(docs: List<IndexedDoc>) {
        // 同一 segmentId 重复出现时保留最后一次：调用方合并多路检索结果时可能重复，
        // 这里静默去重比抛异常更适合检索这种「尽力而为」的场景。
        val unique = LinkedHashMap<String, IndexedDoc>(docs.size)
        for (doc in docs) {
            unique[doc.segmentId] = doc
        }

        val ids = ArrayList<String>(unique.size)
        val lengths = IntArray(unique.size)
        val building = HashMap<String, HashMap<Int, Int>>()

        var index = 0
        for (doc in unique.values) {
            ids.add(doc.segmentId)
            lengths[index] = doc.tokens.size
            for (token in doc.tokens) {
                // getOrPut 而不是两次 get：词元数远大于文档数，减少一次哈希查找。
                building.getOrPut(token) { HashMap() }.merge(index, 1, Int::plus)
            }
            index++
        }

        postings = building
        docIds = ids
        docLengths = lengths
        docCount = ids.size
        avgDocLength = if (ids.isEmpty()) 0.0 else lengths.sum().toDouble() / ids.size
    }

    /**
     * 查询词元的文档频率（含该词元的文档数）。没建索引或词元不存在时返回 0。
     * 暴露出来主要是为了单测能直接断言 IDF 相关性质。
     */
    fun docFreq(term: String): Int = postings[term]?.size ?: 0

    /**
     * 某个词元的 IDF。
     *
     * 用的是**加 1 的变体**：`ln((N - n + 0.5) / (n + 0.5) + 1)`。
     *
     * 为什么不用教科书原式 `ln((N - n + 0.5) / (n + 0.5))`：
     * 当某个词元出现在超过半数文档里时，`N - n + 0.5 < n + 0.5`，IDF 变成**负数**，
     * 于是「命中越多的文档反而扣分越多」。在我们的场景里这非常容易触发 ——
     * 单视频内的转写片段主题高度集中，像「这个」「所以」这类词能占到 60% 以上。
     * 外层加 1 后（即 `ln(1 + x)`），IDF 恒为正，等价于给所有词元一个正的基线权重，
     * 同时保留「稀有词权重大」的排序性质。这是 Lucene 的默认做法。
     *
     * 边界：词元不存在（n = 0）时返回 `ln(N + 1.5 / 0.5 + 1)` 的正值，
     * 但 [search] 根本不会遍历不存在的词元，所以这个值只在单测里可见。
     */
    fun idf(term: String): Double {
        val n = docFreq(term)
        val total = docCount
        if (total == 0) return 0.0
        return ln((total - n + 0.5) / (n + 0.5) + 1.0)
    }

    /**
     * 检索并打分。
     *
     * 返回**只含实际命中**（score > 0）的文档，按分数降序；同分时按 segmentId 升序，
     * 保证结果确定 —— 否则单测会因为 HashMap 迭代顺序而随机失败。
     *
     * 边界：
     * - 未建索引 / 空索引 / `topK <= 0` / 查询词元为空 → 返回空列表；
     * - 查询词元全部未命中 → 返回空列表（不是返回零分文档）。
     */
    fun search(queryTokens: List<String>, topK: Int): List<ScoredDoc> {
        if (topK <= 0 || docCount == 0 || queryTokens.isEmpty()) return emptyList()

        // 查询词元去重：同一个词元在问句里出现两次不该拿双倍分。
        // 真正的 BM25 会乘一个 qtf 因子，但那会让「关键词 关键词 关键词」这类
        // 用户手抖输入产生离谱的高分，收益小于风险，故去掉。
        val terms = LinkedHashSet(queryTokens)

        val scores = HashMap<Int, Double>()
        for (term in terms) {
            val posting = postings[term] ?: continue
            val termIdf = idf(term)
            if (termIdf == 0.0) continue
            for ((docIndex, tf) in posting) {
                val dl = docLengths[docIndex]
                val normalized = tf * (k1 + 1.0) / (tf + k1 * (1.0 - b + b * lengthRatio(dl)))
                scores.merge(docIndex, termIdf * normalized, Double::plus)
            }
        }

        if (scores.isEmpty()) return emptyList()

        val result = ArrayList<ScoredDoc>(scores.size)
        for ((docIndex, score) in scores) {
            if (score > 0.0) {
                result.add(ScoredDoc(segmentId = docIds[docIndex], score = score))
            }
        }

        // 排序键显式写全：分数降序 + id 升序。用 sortedWith 而不是 sortedByDescending，
        // 因为需要二级排序键，且 sortedByDescending 对 Double 的 NaN 行为不直观。
        result.sortWith(compareByDescending<ScoredDoc> { it.score }.thenBy { it.segmentId })

        return if (result.size > topK) ArrayList(result.subList(0, topK)) else result
    }

    /**
     * `dl / avgdl`，带零长保护。
     *
     * avgdl 为 0 只可能出现在「所有文档都是空词元」的退化索引上
     * （例如整段转写全是标点）。此时返回 0，让长度归一化项退化成 `1 - b`，
     * 避免除零产生 NaN 污染所有分数。
     */
    private fun lengthRatio(dl: Int): Double =
        if (avgDocLength <= 0.0) 0.0 else dl / avgDocLength

    companion object {
        /** docs/01 第 8.1 节指定值。 */
        const val DEFAULT_K1: Double = 1.2

        /** docs/01 第 8.1 节指定值。 */
        const val DEFAULT_B: Double = 0.75
    }
}
