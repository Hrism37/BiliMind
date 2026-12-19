package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.SummaryEntity
import kotlinx.coroutines.flow.Flow

/**
 * 总结的读写。一个视频一份，见 [SummaryEntity] 的注释。
 *
 * 观察接口返回 `Flow<List<SummaryEntity>>` 而不是 `Flow<SummaryEntity?>`：
 * 单实体可空 Flow 在 Room 各版本上的支持不一致，用「列表 + firstOrNull」是
 * 所有版本都稳定的写法，代价只是仓库层多一个 `firstOrNull()`。
 */
@Dao
interface SummaryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(summary: SummaryEntity)

    @Query("SELECT * FROM summaries WHERE videoId = :videoId LIMIT 1")
    suspend fun find(videoId: String): SummaryEntity?

    @Query("SELECT * FROM summaries WHERE videoId = :videoId LIMIT 1")
    fun observeRows(videoId: String): Flow<List<SummaryEntity>>

    @Query("DELETE FROM summaries WHERE videoId = :videoId")
    suspend fun delete(videoId: String)

    /** 清空全部 AI 总结，供「清空历史」使用。 */
    @Query("DELETE FROM summaries")
    suspend fun deleteAll()
}
