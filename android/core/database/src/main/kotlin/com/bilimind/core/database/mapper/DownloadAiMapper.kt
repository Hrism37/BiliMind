package com.bilimind.core.database.mapper

import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.database.entity.AiProviderEntity
import com.bilimind.core.database.entity.DownloadChunkEntity
import com.bilimind.core.database.entity.DownloadTaskEntity

/** 下载任务与 AI 配置的 Entity ↔ 领域模型映射。 */
object DownloadAiMapper {

    /**
     * 任务 → [DownloadTaskView]。
     *
     * [speedBytesPerSec] 固定给 0：它是下载引擎用 2 秒滑动窗口算出的瞬时值，
     * 不落库（写库只会得到过时数字）。仓库层会把引擎的实时值覆盖上去；
     * 这里给 0 而不是编一个数，是为了让「没有实时数据」这件事在 UI 上是可见的。
     */
    fun toView(entity: DownloadTaskEntity, chunks: List<DownloadChunkEntity>): DownloadTaskView =
        DownloadTaskView(
            taskId = entity.taskId,
            bvid = entity.bvid,
            title = entity.title,
            state = entity.status,
            downloadedBytes = entity.downloadedBytes,
            totalBytes = entity.totalBytes,
            speedBytesPerSec = 0L,
            concurrency = entity.concurrency,
            rangeSupported = entity.rangeSupported,
            errorText = entity.errorText,
            targetPath = entity.targetPath,
            chunkCompleted = chunks.count { it.status == ChunkState.COMPLETED },
            chunkTotal = chunks.size,
        )

    /** 便捷重载：已知块总数但不需要块明细时（例如只查了 COUNT）用。 */
    fun toView(entity: DownloadTaskEntity, chunkCompleted: Int, chunkTotal: Int): DownloadTaskView =
        DownloadTaskView(
            taskId = entity.taskId,
            bvid = entity.bvid,
            title = entity.title,
            state = entity.status,
            downloadedBytes = entity.downloadedBytes,
            totalBytes = entity.totalBytes,
            speedBytesPerSec = 0L,
            concurrency = entity.concurrency,
            rangeSupported = entity.rangeSupported,
            errorText = entity.errorText,
            targetPath = entity.targetPath,
            chunkCompleted = chunkCompleted,
            chunkTotal = chunkTotal,
        )

    /**
     * AI 配置 Entity → 领域模型。
     *
     * [hasKey] 由调用方传入（来自 `SecretStore.has(...)`），**不是**从库里读的——
     * 数据库里根本没有这一列，这是刻意的设计，见 [AiProviderEntity] 的注释。
     */
    fun toDomain(entity: AiProviderEntity, hasKey: Boolean): AiProviderConfig = AiProviderConfig(
        id = entity.id,
        kind = entity.kind,
        displayName = entity.displayName,
        baseUrl = entity.baseUrl,
        modelId = entity.modelId,
        hasKey = hasKey,
        supportsStream = entity.supportsStream,
        supportsMultiTurn = entity.supportsMultiTurn,
        maxContextTokens = entity.maxContextTokens,
        temperature = entity.temperature,
        maxOutputTokens = entity.maxOutputTokens,
        timeoutMs = entity.timeoutMs,
        isDefaultForSummary = entity.isDefaultForSummary,
        isDefaultForChat = entity.isDefaultForChat,
        disabledReason = entity.disabledReason,
    )

    /**
     * AI 配置 → Entity。
     *
     * [AiProviderConfig.hasKey] 被丢弃（表里没有对应列）。
     * 调用方若需要保留「是否配置过密钥」，必须自己调 `SecretStore.put`，
     * 不能指望通过保存配置顺带写入——那样密钥就进了数据库。
     *
     * [existing] 用于保留 `createdAt`：领域模型没有创建时间，但列表按它排序，
     * 每次保存都刷新会让设置页的顺序跳来跳去。
     */
    fun toEntity(config: AiProviderConfig, existing: AiProviderEntity?, now: Long): AiProviderEntity =
        AiProviderEntity(
            id = config.id,
            kind = config.kind,
            displayName = config.displayName,
            baseUrl = config.baseUrl,
            modelId = config.modelId,
            supportsStream = config.supportsStream,
            supportsMultiTurn = config.supportsMultiTurn,
            maxContextTokens = config.maxContextTokens,
            temperature = config.temperature,
            maxOutputTokens = config.maxOutputTokens,
            timeoutMs = config.timeoutMs,
            isDefaultForSummary = config.isDefaultForSummary,
            isDefaultForChat = config.isDefaultForChat,
            disabledReason = config.disabledReason,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )

    /**
     * 过滤掉不允许落库的请求头。
     *
     * 为什么必须在写库前做：下载任务的请求头里可能带 Referer（必要）也可能带 Cookie（绝对不能存）。
     * 数据库是明文文件，用户备份/导出时会把内容一起带走。这里按**白名单之外一律丢弃**处理：
     * 只有 Referer、User-Agent、Origin、Accept、Accept-Language 会保留，
     * 其余（Cookie / Authorization / X-Token …）全部滤掉。白名单比黑名单安全——
     * 黑名单永远会漏掉下一个新出现的凭据头。
     */
    fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { key ->
            ALLOWED_HEADERS.any { it.equals(key, ignoreCase = true) }
        }

    private val ALLOWED_HEADERS: Set<String> = setOf(
        "Referer",
        "User-Agent",
        "Origin",
        "Accept",
        "Accept-Language",
    )

    /** 下载状态是否属于「已结束」——取消/清理时用来决定要不要保留记录。 */
    fun isTerminal(state: DownloadState): Boolean =
        state == DownloadState.COMPLETED || state == DownloadState.FAILED
}
