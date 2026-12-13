package com.bilimind.core.common.model

enum class ProviderKind {
    DEEPSEEK,
    OPENAI_COMPATIBLE,
    WORKBUDDY,
}

/**
 * AI 服务配置。**不含 API Key 明文**，密钥由 :core:security 单独保存，
 * [hasKey] 只表示是否已配置。
 */
data class AiProviderConfig(
    val id: String,
    val kind: ProviderKind,
    val displayName: String,
    val baseUrl: String,
    val modelId: String,
    val hasKey: Boolean,
    val supportsStream: Boolean,
    val supportsMultiTurn: Boolean,
    val maxContextTokens: Int?,
    val temperature: Double,
    val maxOutputTokens: Int,
    val timeoutMs: Long,
    val isDefaultForSummary: Boolean,
    val isDefaultForChat: Boolean,
    /** 非空表示该 provider 当前不可用，内容为给用户看的原因。 */
    val disabledReason: String?,
)

/** 连接测试的逐项结果，必须真实探测，禁止伪造。 */
data class ConnectionTestReport(
    val urlOk: Boolean,
    val networkOk: Boolean,
    val authOk: Boolean,
    val modelOk: Boolean,
    val textOk: Boolean,
    val streamOk: Boolean,
    val message: String,
) {
    val allPassed: Boolean get() = urlOk && networkOk && authOk && modelOk && textOk
}
