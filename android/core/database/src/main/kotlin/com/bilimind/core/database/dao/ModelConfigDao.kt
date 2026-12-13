package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.ModelConfigEntity
import kotlinx.coroutines.flow.Flow

/**
 * 本地模型（ASR 等）安装状态的读写。
 *
 * 注意本表**不存模型文件本身**，只存安装状态与路径；文件由 `:data:asr` 下载与管理。
 */
@Dao
interface ModelConfigDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: ModelConfigEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(configs: List<ModelConfigEntity>)

    @Query("SELECT * FROM model_configs ORDER BY displayName ASC")
    fun observeAll(): Flow<List<ModelConfigEntity>>

    @Query("SELECT * FROM model_configs WHERE kind = :kind ORDER BY displayName ASC")
    fun observeByKind(kind: String): Flow<List<ModelConfigEntity>>

    @Query("SELECT * FROM model_configs WHERE modelId = :modelId LIMIT 1")
    suspend fun find(modelId: String): ModelConfigEntity?

    /**
     * 更新下载进度。
     *
     * 为什么单独一个方法而不是整行 upsert：下载过程中每几百毫秒就会更新一次进度，
     * 整行 REPLACE 会连带重写 displayName / version / localPath 等不变化的列，
     * 还会在 REPLACE 时先删后插、触发 Flow 的两次发射（UI 会闪一下）。
     */
    @Query(
        "UPDATE model_configs SET downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, " +
            "updatedAt = :at WHERE modelId = :modelId",
    )
    suspend fun updateProgress(modelId: String, downloadedBytes: Long, totalBytes: Long, at: Long)

    @Query(
        "UPDATE model_configs SET installed = :installed, localPath = :localPath, " +
            "version = :version, errorText = :errorText, updatedAt = :at WHERE modelId = :modelId",
    )
    suspend fun updateInstallState(
        modelId: String,
        installed: Boolean,
        localPath: String?,
        version: String?,
        errorText: String?,
        at: Long,
    )

    @Query("DELETE FROM model_configs WHERE modelId = :modelId")
    suspend fun delete(modelId: String)
}
