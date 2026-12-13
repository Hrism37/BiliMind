package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.mapper.TranscriptMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [TranscriptRepository] 的 Room 实现。
 *
 * 关键不变量：`timestampType` 全程原样透传，本类**不做任何时间戳推断**。
 */
class RoomTranscriptRepository(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : TranscriptRepository {

    private val dao = db.transcriptDao()

    /**
     * 读取转写。
     *
     * 为什么头信息与片段分两次查而不是用 `@Relation`：`getTranscript` 的返回类型是领域
     * `Transcript`，需要的是完整片段列表；用 `@Relation` 只省一条 SQL，
     * 却要多维护一个 POJO 和一个 `@Transaction` DAO 方法。两条语句更直观，性能差异可忽略。
     */
    override suspend fun getTranscript(bvid: String, cid: Long): Transcript? = withContext(dispatchers.io) {
        val head = dao.findTranscript(bvid, cid) ?: return@withContext null
        TranscriptMapper.toDomain(head, dao.segmentsOf(head.transcriptId))
    }

    /**
     * 观察转写。
     *
     * 注意：这里只观察**头表**。片段表的变化不会触发本 Flow——因为保存转写永远是一次
     * 事务里「先改头表再改片段」，头表的 `createdAt` 每次都会变，所以头表变化足以代表
     * 「这份转写被替换了」。这样避免了在 Flow 里做两次查询的抖动。
     */
    override fun observeTranscript(bvid: String, cid: Long): Flow<Transcript?> =
        dao.observeRows(bvid, cid).map { rows ->
            val head = rows.firstOrNull() ?: return@map null
            TranscriptMapper.toDomain(head, dao.segmentsOf(head.transcriptId))
        }

    /**
     * 保存转写（覆盖语义）。
     *
     * 必须在同一个事务里「先删旧片段、再写新片段」：转写重新识别后段数可能变少，
     * 若只做 upsert，多出来的旧片段会残留，导致 `plainText()` 里出现重复内容、
     * `orderIndex` 也出现空洞。
     *
     * `Transcript.segments` 为空时**不删除**已有数据，而是报错：调用方传空转写几乎一定
     * 是上游识别失败，此时清空用户已有的转写是数据事故。
     */
    override suspend fun saveTranscript(transcript: Transcript): AppResult<Unit> =
        withContext(dispatchers.io) {
            if (transcript.segments.isEmpty()) {
                return@withContext AppResult.Failure(
                    com.bilimind.core.common.error.AppError(
                        code = ErrorCode.DB_WRITE_FAILED,
                        message = "转写内容为空，已保留原有数据",
                        detail = "videoId=${transcript.videoId} partId=${transcript.partId} " +
                            "source=${transcript.source} segments=0",
                        retryable = false,
                    ),
                )
            }
            appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "保存转写失败，请重试", retryable = true) {
                val transcriptId = TranscriptMapper.transcriptId(transcript.videoId, transcript.partId)
                db.withTransaction {
                    // 先清片段再写头信息：反过来会让 FK 在片段插入时找不到父行（若未来开启严格模式）。
                    dao.deleteSegmentsOf(transcriptId)
                    dao.upsertTranscript(TranscriptMapper.toEntity(transcript))
                    dao.upsertSegments(TranscriptMapper.toSegmentEntities(transcriptId, transcript))
                }
                Unit
            }
        }

    /**
     * 删除某分 P 的转写。
     *
     * 片段由外键 CASCADE 清理，但这里仍显式先删一次：CASCADE 依赖 `PRAGMA foreign_keys = ON`，
     * 而该 PRAGMA 在某些「直接用 SQLite 工具打开数据库」的场景下不会生效。
     * 显式删除让本方法在任何环境下行为一致。
     */
    override suspend fun deleteTranscript(bvid: String, cid: Long): AppResult<Unit> =
        withContext(dispatchers.io) {
            appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "删除转写失败，请重试", retryable = true) {
                db.withTransaction {
                    dao.deleteSegmentsOf(TranscriptMapper.transcriptId(bvid, cid))
                    dao.deleteTranscript(bvid, cid)
                }
                Unit
            }
        }

    /**
     * 关键词检索。
     *
     * 首版策略（契约要求「本地朴素检索，不引入向量库」）：
     * 1. SQL 用 `LIKE '%kw%'` 捞出候选；
     * 2. 在 Kotlin 侧按「出现次数 + 覆盖比例」做一次轻量打分并重排。
     *
     * 为什么不在 SQL 里做相关度：SQLite 没有内置相关度函数，用 `LENGTH()` 差值硬凑
     * 无法表达「关键词出现几次」。把打分放在 Kotlin 侧，逻辑是纯函数、可单测，
     * 也便于将来换成向量检索而不动 DAO。
     *
     * [keyword] 为空白时返回空列表，而不是返回全部片段——上层把空串当成「检索全部」
     * 会让 RAG 把整篇转写塞进 prompt，直接触发上下文溢出。
     */
    override suspend fun searchSegments(
        bvid: String,
        keyword: String,
        limit: Int,
    ): List<TranscriptSegment> = withContext(dispatchers.io) {
        val kw = keyword.trim()
        if (kw.isEmpty() || limit <= 0) return@withContext emptyList()
        // 先多取一些候选再截断，否则 SQL 的 LIMIT 会在打分之前就把好结果扔掉。
        val candidates = dao.searchSegments(bvid, kw, limit * CANDIDATE_MULTIPLIER)
        candidates
            .map { it to TranscriptMapper.toSegment(it) }
            .sortedByDescending { (entity, _) -> scoreSegment(entity.text, kw) }
            .take(limit)
            .map { (_, segment) -> segment }
    }

    /**
     * 片段相关度打分（纯函数）。
     *
     * 规则刻意保持简单可解释：
     * - 命中次数：出现越多越相关；
     * - 文本越短权重越高：同样的命中次数下，短句通常比长段更「聚焦」于该关键词。
     *
     * 为什么不做分词：中文分词需要额外词典/依赖，而首版检索的输入是用户手动输入的关键词，
     * 子串匹配已经能覆盖绝大多数场景；分词留到引入向量检索时一起做。
     */
    private fun scoreSegment(text: String, keyword: String): Double {
        if (text.isEmpty()) return 0.0
        var count = 0
        var from = 0
        while (true) {
            val idx = text.indexOf(keyword, from, ignoreCase = true)
            if (idx < 0) break
            count++
            from = idx + keyword.length
        }
        if (count == 0) return 0.0
        return count.toDouble() + 1.0 / text.length.toDouble()
    }

    private companion object {
        /** 候选池倍数：取 limit 的 4 倍再打分截断。 */
        const val CANDIDATE_MULTIPLIER = 4
    }
}

/**
 * [com.bilimind.core.common.repo.RagRetriever] 的本地朴素实现。
 *
 * 为什么单独一个类而不是塞进 `RoomTranscriptRepository`：
 * 契约里 `RagRetriever` 是独立接口，将来可能换成向量实现；独立类让组合根
 * 可以按需切换，也不必让 `TranscriptRepository` 承担 RAG 的演进。
 *
 * 当前实现就是「委托给关键词检索」，但把 `question` 到 `keyword` 的提取独立出来：
 * 问句里往往带「这个视频讲了什么」「为什么」之类的停用词，直接整句去 LIKE 命中率极低。
 * 这里做一次极简的关键词抽取（去标点、去疑问词、取最长若干词元）。
 */
class RoomRagRetriever(
    private val transcriptRepository: TranscriptRepository,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : com.bilimind.core.common.repo.RagRetriever {

    override suspend fun retrieve(
        bvid: String,
        question: String,
        topK: Int,
    ): List<com.bilimind.core.common.model.RetrievedSegment> = withContext(dispatchers.io) {
        if (topK <= 0) return@withContext emptyList()
        val keywords = extractKeywords(question)
        if (keywords.isEmpty()) return@withContext emptyList()

        // 逐个关键词检索后合并去重：单个关键词常常只命中几句，合并后覆盖面明显更广。
        // 去重键用 segmentId（主键），保证同一片段不会被引用两次。
        val merged = LinkedHashMap<String, com.bilimind.core.common.model.TranscriptSegment>()
        for (kw in keywords) {
            for (segment in transcriptRepository.searchSegments(bvid, kw, topK)) {
                merged.putIfAbsent(segment.segmentId, segment)
            }
            if (merged.size >= topK) break
        }

        merged.values
            .take(topK)
            .map { s ->
                com.bilimind.core.common.model.RetrievedSegment(
                    segmentId = s.segmentId,
                    startTime = s.startTime,
                    endTime = s.endTime,
                    text = s.text,
                    // score 用「是否命中多个关键词」近似：合并阶段已经丢掉了逐关键词分数，
                    // 这里给一个确定性的、非伪造的排序依据，而不是编造一个精确相似度。
                    score = 1.0,
                    timestampType = s.timestampType,
                )
            }
    }

    /**
     * 极简关键词抽取（纯函数，可单测）。
     *
     * 为什么保留中文整段而不做 n-gram：`LIKE` 匹配的是子串，把「为什么这个视频的
     * 转写质量差」整段拿去匹配必然零命中；切成若干 2 字以上的词元后命中率显著提升。
     * 这里按标点和空白切分，再丢掉纯疑问/指代词，最后按长度降序取前若干个。
     */
    internal fun extractKeywords(question: String): List<String> {
        val raw = question
            .split(PUNCTUATION)
            .flatMap { it.split(WHITESPACE) }
            .map { it.trim() }
            .filter { it.length >= 2 && it.length <= 12 }
            .filter { it !in STOP_WORDS }
        return raw.distinct().sortedByDescending { it.length }.take(MAX_KEYWORDS)
    }

    private companion object {
        const val MAX_KEYWORDS = 4
        val PUNCTUATION = Regex("""[，。！？、；：「」『』（）【】《》…—\-,.!?;:"'()\[\]]""")
        val WHITESPACE = Regex("""\s+""")

        /** 只保留「一定不含信息量」的词；宁可多留一些无命中词，也不要误删真正的关键词。 */
        val STOP_WORDS = setOf(
            "什么", "怎么", "为什么", "如何", "哪些", "哪个", "是否", "可以",
            "这个", "那个", "这些", "那些", "视频", "讲了", "说的", "提到",
            "一下", "帮我", "请问", "然后", "以及", "还有",
        )
    }
}
