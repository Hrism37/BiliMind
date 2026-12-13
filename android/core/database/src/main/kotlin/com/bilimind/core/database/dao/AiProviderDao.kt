package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.AiProviderEntity
import kotlinx.coroutines.flow.Flow

/**
 * AI 服务配置的读写。密钥不在本表，见 [AiProviderEntity] 的注释。
 *
 * 「设默认」需要两条 UPDATE 原子完成，组合逻辑在 `RoomAiModelRepository` 里用
 * `withTransaction` 包住，本 DAO 只留单语句方法。
 */
@Dao
interface AiProviderDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(provider: AiProviderEntity)

    @Query("SELECT * FROM ai_providers ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<AiProviderEntity>>

    @Query("SELECT * FROM ai_providers WHERE id = :id LIMIT 1")
    suspend fun find(id: String): AiProviderEntity?

    @Query("DELETE FROM ai_providers WHERE id = :id")
    suspend fun delete(id: String)

    /** 清掉所有「总结默认」标记。 */
    @Query("UPDATE ai_providers SET isDefaultForSummary = 0, updatedAt = :now WHERE isDefaultForSummary = 1")
    suspend fun clearDefaultForSummary(now: Long)

    /** 清掉所有「对话默认」标记。 */
    @Query("UPDATE ai_providers SET isDefaultForChat = 0, updatedAt = :now WHERE isDefaultForChat = 1")
    suspend fun clearDefaultForChat(now: Long)

    @Query("UPDATE ai_providers SET isDefaultForSummary = 1, updatedAt = :now WHERE id = :id")
    suspend fun markDefaultForSummary(id: String, now: Long)

    @Query("UPDATE ai_providers SET isDefaultForChat = 1, updatedAt = :now WHERE id = :id")
    suspend fun markDefaultForChat(id: String, now: Long)
}
