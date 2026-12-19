package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.TranscriptEntity
import com.bilimind.core.database.entity.TranscriptSegmentEntity
import kotlinx.coroutines.flow.Flow

/** 转写头信息与片段的读写。 */
@Dao
interface TranscriptDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTranscript(transcript: TranscriptEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegments(segments: List<TranscriptSegmentEntity>)

    @Query("SELECT * FROM transcripts WHERE videoId = :videoId AND partId = :partId LIMIT 1")
    suspend fun findTranscript(videoId: String, partId: Long): TranscriptEntity?

    /**
     * 观察转写头信息。
     *
     * 返回 `Flow<List<...>>` 而不是 `Flow<TranscriptEntity?>`：单实体可空 Flow 在部分
     * Room 版本上会报 "Not sure how to convert a Cursor to this method's return type"，
     * 用「列表 + firstOrNull」是所有版本都稳定的写法。
     */
    @Query("SELECT * FROM transcripts WHERE videoId = :videoId AND partId = :partId LIMIT 1")
    fun observeRows(videoId: String, partId: Long): Flow<List<TranscriptEntity>>

    @Query("SELECT * FROM transcript_segments WHERE transcriptId = :transcriptId ORDER BY orderIndex ASC")
    suspend fun segmentsOf(transcriptId: String): List<TranscriptSegmentEntity>

    @Query("DELETE FROM transcript_segments WHERE transcriptId = :transcriptId")
    suspend fun deleteSegmentsOf(transcriptId: String)

    @Query("DELETE FROM transcripts WHERE videoId = :videoId AND partId = :partId")
    suspend fun deleteTranscript(videoId: String, partId: Long)

    @Query("DELETE FROM transcript_segments WHERE videoId = :videoId")
    suspend fun deleteSegmentsOfVideo(videoId: String)

    @Query("DELETE FROM transcripts WHERE videoId = :videoId")
    suspend fun deleteTranscriptsOfVideo(videoId: String)

    /** 清空全部转写片段（子表先删，避免外键约束）。 */
    @Query("DELETE FROM transcript_segments")
    suspend fun deleteAllSegments()

    /** 清空全部转写头信息，供「清空历史」使用。 */
    @Query("DELETE FROM transcripts")
    suspend fun deleteAllTranscripts()

    /**
     * 关键词检索。
     *
     * 为什么用 `LIKE '%kw%'` 而不是 FTS4/FTS5 虚拟表：
     * 首版只在单个视频的分片范围内检索（通常几千行），`LIKE` 走全表扫描也只有毫秒级；
     * 而 FTS 需要额外的 `@Fts4` 实体 + 中文分词器（SQLite 内置分词器对中文按字切，
     * 效果并不比 `LIKE` 好），收益不足以承担 schema 复杂度。等真要做跨库检索再上 FTS。
     *
     * 排序用 `partId, orderIndex` 而不是相关度：相关度由上层（`RoomRagRetriever`）在
     * Kotlin 侧用可测试的纯函数计算，SQL 只负责把候选集捞出来。
     */
    @Query(
        """
        SELECT * FROM transcript_segments
        WHERE videoId = :videoId AND text LIKE '%' || :keyword || '%'
        ORDER BY partId ASC, orderIndex ASC
        LIMIT :limit
        """,
    )
    suspend fun searchSegments(videoId: String, keyword: String, limit: Int): List<TranscriptSegmentEntity>

    /** 取该视频全部分片，供上层做本地分词检索（不经过 SQL 过滤）。 */
    @Query("SELECT * FROM transcript_segments WHERE videoId = :videoId ORDER BY partId ASC, orderIndex ASC")
    suspend fun allSegmentsOfVideo(videoId: String): List<TranscriptSegmentEntity>
}
