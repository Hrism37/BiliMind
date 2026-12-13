package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.database.entity.DownloadChunkEntity
import com.bilimind.core.database.entity.DownloadTaskEntity
import kotlinx.coroutines.flow.Flow

/**
 * 下载任务与分块的读写。
 *
 * 本 DAO 里**没有** `@Transaction` 组合方法：跨表原子性统一由仓库层的
 * `BiliMindDatabase.withTransaction { }` 负责。这样 DAO 保持「一个方法一条语句」，
 * 事务边界在一个地方可见，也不会踩到 Room 对接口默认方法加 `@Transaction` 的版本差异。
 */
@Dao
interface DownloadDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: DownloadTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChunks(chunks: List<DownloadChunkEntity>)

    @Query("SELECT * FROM download_tasks WHERE taskId = :taskId LIMIT 1")
    suspend fun findTask(taskId: String): DownloadTaskEntity?

    @Query("SELECT * FROM download_tasks ORDER BY createdAt ASC")
    fun observeTasks(): Flow<List<DownloadTaskEntity>>

    /** 返回列表而非可空单实体，理由同 `TranscriptDao.observeRows`。 */
    @Query("SELECT * FROM download_tasks WHERE taskId = :taskId LIMIT 1")
    fun observeTaskRows(taskId: String): Flow<List<DownloadTaskEntity>>

    @Query("SELECT * FROM download_chunks WHERE taskId = :taskId ORDER BY chunkIndex ASC")
    suspend fun chunksOf(taskId: String): List<DownloadChunkEntity>

    @Query("SELECT * FROM download_chunks WHERE taskId = :taskId AND status = :status ORDER BY chunkIndex ASC")
    suspend fun chunksWithStatus(taskId: String, status: ChunkState): List<DownloadChunkEntity>

    /**
     * 启动时的恢复目标：未完成且未失败的任务。
     *
     * 不把 FAILED 一起捞出来——失败任务需要用户手动重试，自动拉起会变成无限重试的耗电循环。
     */
    @Query(
        "SELECT * FROM download_tasks WHERE status IN ('WAITING', 'DOWNLOADING', 'PAUSED', 'MERGING') " +
            "ORDER BY createdAt ASC",
    )
    suspend fun pendingTasks(): List<DownloadTaskEntity>

    @Query("UPDATE download_tasks SET status = :status, updatedAt = :at WHERE taskId = :taskId")
    suspend fun updateStatus(taskId: String, status: DownloadState, at: Long)

    @Query("UPDATE download_tasks SET downloadedBytes = :downloadedBytes, updatedAt = :at WHERE taskId = :taskId")
    suspend fun updateProgress(taskId: String, downloadedBytes: Long, at: Long)

    @Query("UPDATE download_tasks SET rangeSupported = :supported, updatedAt = :at WHERE taskId = :taskId")
    suspend fun updateRangeSupported(taskId: String, supported: Boolean, at: Long)

    @Query(
        "UPDATE download_tasks SET status = :status, errorText = :errorText, updatedAt = :at " +
            "WHERE taskId = :taskId",
    )
    suspend fun updateStatusWithError(taskId: String, status: DownloadState, errorText: String?, at: Long)

    @Query(
        "UPDATE download_tasks SET status = 'COMPLETED', downloadedBytes = totalBytes, errorText = NULL, " +
            "completedAt = :at, updatedAt = :at WHERE taskId = :taskId",
    )
    suspend fun markCompleted(taskId: String, at: Long)

    @Query("UPDATE download_chunks SET status = :status, retryCount = :retryCount WHERE chunkId = :chunkId")
    suspend fun updateChunkStatus(chunkId: String, status: ChunkState, retryCount: Int)

    @Query(
        "UPDATE download_chunks SET downloadedBytes = :downloadedBytes, status = :status " +
            "WHERE chunkId = :chunkId",
    )
    suspend fun updateChunkProgress(chunkId: String, downloadedBytes: Long, status: ChunkState)

    /** 已完成的块数，用于 UI 的「已下载块 / 总块数」。 */
    @Query("SELECT COUNT(*) FROM download_chunks WHERE taskId = :taskId AND status = 'COMPLETED'")
    suspend fun completedChunkCount(taskId: String): Int

    @Query("DELETE FROM download_tasks WHERE taskId = :taskId")
    suspend fun deleteTask(taskId: String)

    /** 取消/删除任务时块记录一并清掉。CASCADE 只在父行被删时生效，显式删更直观可控。 */
    @Query("DELETE FROM download_chunks WHERE taskId = :taskId")
    suspend fun deleteChunksOf(taskId: String)

    /** 按视频删除任务（删视频时级联清理用）。 */
    @Query("DELETE FROM download_tasks WHERE bvid = :bvid")
    suspend fun deleteTasksOfBvid(bvid: String)

    /** 按视频删除全部块记录。块表没有 bvid 列，用子查询定位。 */
    @Query("DELETE FROM download_chunks WHERE taskId IN (SELECT taskId FROM download_tasks WHERE bvid = :bvid)")
    suspend fun deleteChunksOfBvid(bvid: String)

    /** 该视频是否还有未结束的下载任务，用于「删除视频」前的提示。 */
    @Query(
        "SELECT COUNT(*) FROM download_tasks WHERE bvid = :bvid " +
            "AND status IN ('WAITING', 'DOWNLOADING', 'PAUSED', 'MERGING')",
    )
    suspend fun activeTaskCountOf(bvid: String): Int
}
