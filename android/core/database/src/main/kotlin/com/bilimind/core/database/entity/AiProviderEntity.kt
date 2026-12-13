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
