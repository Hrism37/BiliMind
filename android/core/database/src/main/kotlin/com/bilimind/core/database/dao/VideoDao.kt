package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.SubtitleEntity
import com.bilimind.core.database.entity.VideoEntity
import com.bilimind.core.database.entity.VideoPartEntity
import kotlinx.coroutines.flow.Flow

/**
 * 视频与分 P、字幕轨的读写。
 *
 * 为什么读接口分成 `Flow` 与 `suspend` 两套：首页要跟着数据库变化自动刷新（Flow），
 * 而仓库层的 `getVideo` 是一次性取用（suspend）。两者不能互相替代，所以各给一个。
 *
 * 本 DAO 只提供单语句原子操作；「保存视频」这种跨表事务由
 * `RoomVideoRepository.saveVideo` 用 `db.withTransaction { }` 包住。
 */
@Dao
interface VideoDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVideo(video: VideoEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertParts(parts: List<VideoPartEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSubtitles(subtitles: List<SubtitleEntity>)

    @Query("SELECT * FROM videos WHERE videoId = :videoId LIMIT 1")
    suspend fun findVideo(videoId: String): VideoEntity?

    /**
     * 首页最近列表。按「最近使用」而不是「入库时间」排，符合用户找片子的直觉。
     *
     * 为什么不在这里 JOIN 分 P 与字幕轨：`observeRecent` 返回的是 Flow，Room 每次数据变化
     * 都会重新执行查询；带 `@Transaction` 的 `@Relation` 查询会额外开一次事务，
     * 在首页这种高频刷新场景里得不偿失。分 P / 字幕轨在仓库层按需补齐。
     */
    @Query("SELECT * FROM videos ORDER BY lastAccessedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<VideoEntity>>

    @Query("SELECT * FROM video_parts WHERE videoId = :videoId ORDER BY page ASC")
    suspend fun partsOf(videoId: String): List<VideoPartEntity>

    /**
     * 取某分 P 的字幕轨。
     *
     * `cid = 0` 的行是「视频级、分 P 未知」的快照（见 [SubtitleEntity.UNKNOWN_CID]），
     * 一并返回以免列表为空；精确匹配的排前面，人工字幕优先于 AI 字幕。
     */
    @Query(
        "SELECT * FROM subtitles WHERE videoId = :videoId AND (cid = :cid OR cid = 0) " +
            "ORDER BY CASE WHEN cid = :cid THEN 0 ELSE 1 END, isAiGenerated ASC, lan ASC",
    )
    suspend fun subtitlesOf(videoId: String, cid: Long): List<SubtitleEntity>

    /**
     * 删掉本次解析结果里已经不存在的分 P。
     *
     * 为什么需要它：B 站允许 UP 主删改分 P，若只做 upsert，库里会残留已经不存在的老 P，
     * 用户点进去得到一个 404。
     *
     * **调用方必须保证 [keepCids] 非空**：`NOT IN ()` 在 SQLite 里是语法错误，
     * 而 Room 对空集合的处理是生成 `IN ()`，会直接抛 SQLException。
     * 集合为空时应当改调 [deleteAllPartsOf]。
     */
    @Query("DELETE FROM video_parts WHERE videoId = :videoId AND cid NOT IN (:keepCids)")
    suspend fun prunePartsExcept(videoId: String, keepCids: Set<Long>)

    /** 清空某视频的全部分 P。对应「本次解析结果里一个分 P 都没有」的边界。 */
    @Query("DELETE FROM video_parts WHERE videoId = :videoId")
    suspend fun deleteAllPartsOf(videoId: String)

    /** 同上，针对字幕轨按语言代码清理；[keepLans] 非空约束与 [prunePartsExcept] 相同。 */
    @Query("DELETE FROM subtitles WHERE videoId = :videoId AND cid = 0 AND lan NOT IN (:keepLans)")
    suspend fun pruneSubtitlesExcept(videoId: String, keepLans: Set<String>)

    /** 清空某视频的字幕轨快照。 */
    @Query("DELETE FROM subtitles WHERE videoId = :videoId")
    suspend fun deleteAllSubtitlesOf(videoId: String)

    /** 记录「最近使用」。只更新一个时间列，避免整行 REPLACE 带来的写放大。 */
    @Query("UPDATE videos SET lastAccessedAt = :at WHERE videoId = :videoId")
    suspend fun touch(videoId: String, at: Long)

    @Query("UPDATE videos SET lastModelLabel = :modelLabel, lastAccessedAt = :at WHERE videoId = :videoId")
    suspend fun recordModelUsage(videoId: String, modelLabel: String, at: Long)

    /**
     * 最近使用过的模型标签。
     *
     * 为什么用 GROUP BY 而不是 `SELECT DISTINCT ... ORDER BY lastAccessedAt`：
     * 去重后按未被选中的列排序在 SQL 语义上是含混的（SQLite 容忍，换库就错），
     * 显式 `MAX(lastAccessedAt)` 才能稳定表达「按最近一次使用时间排」。
     */
    @Query(
        "SELECT lastModelLabel FROM videos " +
            "WHERE lastModelLabel IS NOT NULL AND lastModelLabel != '' " +
            "GROUP BY lastModelLabel ORDER BY MAX(lastAccessedAt) DESC LIMIT :limit",
    )
    fun observeRecentModels(limit: Int): Flow<List<String>>

    @Query("DELETE FROM videos WHERE videoId = :videoId")
    suspend fun deleteVideo(videoId: String)

    @Query("SELECT coverLocalPath FROM videos WHERE videoId = :videoId LIMIT 1")
    suspend fun coverPathOf(videoId: String): String?
}
