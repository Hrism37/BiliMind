package com.bilimind.core.database.mapper

import com.bilimind.core.common.model.AsrModelState
import com.bilimind.core.database.entity.ModelConfigEntity

/**
 * 本地模型安装状态 Entity ↔ 领域模型 [AsrModelState] 映射。
 *
 * 为什么单独一个文件而不塞进 [DownloadAiMapper]：那个文件已经同时管着「下载任务」和
 * 「AI 配置」两件不相干的事，再塞第三件会让它的名字彻底名不副实。本文件的职责单一，
 * 将来加 TTS / 本地 LLM 时也只会在这里加方法。
 */
object ModelConfigMapper {

    /** 领域模型 → Entity。`localPath` 与 `kind` 由调用方提供（领域模型里没有这两项）。 */
    fun toEntity(
        state: AsrModelState,
        kind: String,
        localPath: String?,
        now: Long,
    ): ModelConfigEntity = ModelConfigEntity(
        modelId = state.modelId,
        kind = kind,
        displayName = state.displayName,
        installed = state.installed,
        downloadedBytes = state.downloadedBytes,
        totalBytes = state.totalBytes,
        version = state.version,
        localPath = localPath,
        errorText = state.errorText,
        updatedAt = now,
    )

    /**
     * Entity → 领域模型。
     *
     * `progress` 是 [AsrModelState] 上的派生属性（`downloadedBytes / totalBytes`），
     * 不落库也不在这里算——重复实现一份进度公式，将来两边改法不一致就会出现
     * 「设置页显示 80% 而实际下载已完成」这种没法排查的错位。
     */
    fun toDomain(entity: ModelConfigEntity): AsrModelState = AsrModelState(
        modelId = entity.modelId,
        displayName = entity.displayName,
        installed = entity.installed,
        downloadedBytes = entity.downloadedBytes,
        totalBytes = entity.totalBytes,
        version = entity.version,
        errorText = entity.errorText,
    )
}
