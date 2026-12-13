package com.bilimind.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.bilimind.core.common.model.ProviderKind

/**
 * AI 服务配置表，对应领域模型 `AiProviderConfig`。
 *
 * **这里没有 apiKey 列，而且永远不会有。** 契约要求密钥只能经 `SecretStore` 落盘，
 * 本表只存配置。领域模型里的 `hasKey` 是派生值——由 `SecretStore.has(SecretKeys.apiKey(id))`
 * 现算，不落库，否则「用户在设置里删了 Key，列表里却还显示已配置」这种脏状态无法避免。
 */
@Entity(tableName = "ai_providers", indices = [Index(value = ["kind"])])
data class AiProviderEntity(
    @PrimaryKey val id: String,
    val kind: ProviderKind,
    val displayName: String,
    val baseUrl: String,
    /** 具体模型 id，例如 "deepseek-chat"。 */
    val modelId: String,
    val supportsStream: Boolean,
    val supportsMultiTurn: Boolean,
    val maxContextTokens: Int?,
    val temperature: Double,
    val maxOutputTokens: Int,
    val timeoutMs: Long,
    val isDefaultForSummary: Boolean,
    val isDefaultForChat: Boolean,
    /** 非空表示该配置当前不可用，内容为给用户看的原因。 */
    val disabledReason: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 本地模型（ASR / 后续可能的本地 LLM）的安装状态表，对应领域模型 `AsrModelState`。
 *
 * 为什么和 [AiProviderEntity] 分表：两者的生命周期与写入频率完全不同。
 * provider 是用户手动编辑的配置（低频写）；本表是下载/安装过程的进度快照（高频写，
 * 每次下载进度变化都可能更新）。混在一张表里会让 provider 的 `updatedAt` 被下载进度
 * 反复刷新，设置页排序会乱跳。
 *
 * 为什么主键是 modelId 而不是自增：`AsrModelState.modelId` 是领域层唯一标识，
 * 且模型清单是静态的（内置若干可选模型），用业务 id 作主键天然幂等。
 */
@Entity(tableName = "model_configs", indices = [Index(value = ["kind"])])
data class ModelConfigEntity(
    @PrimaryKey val modelId: String,
    /** 模型类别，例如 "asr"。用 String 而不是枚举：将来加 TTS / 本地 LLM 不必改表。 */
    val kind: String,
    val displayName: String,
    /** 是否已安装完成（可离线使用）。 */
    val installed: Boolean,
    /** 已下载字节数。 */
    val downloadedBytes: Long,
    /** 总字节数；未知时为 0（对应 `AsrModelState.progress` 返回 0）。 */
    val totalBytes: Long,
    /** 模型版本号，用于判断是否需要更新；未知为 null。 */
    val version: String?,
    /** 本地模型文件所在目录；未安装时为 null。 */
    val localPath: String?,
    /** 安装/加载失败的用户可见原因；正常为 null。 */
    val errorText: String?,
    val updatedAt: Long,
)
