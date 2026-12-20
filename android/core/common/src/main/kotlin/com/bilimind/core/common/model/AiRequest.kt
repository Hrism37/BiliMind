package com.bilimind.core.common.model

import com.bilimind.core.common.error.AppError

data class AiMessage(val role: ChatRole, val content: String)

data class AiChatRequest(
    val messages: List<AiMessage>,
    val modelId: String,
    val temperature: Double = 0.3,
    val maxOutputTokens: Int = 2048,
    val stream: Boolean = true,
)

data class AiChatResponse(
    val text: String,
    val promptTokens: Int?,
    val completionTokens: Int?,
)

sealed interface AiStreamEvent {
    data class Delta(val text: String) : AiStreamEvent
    /**
     * 模型思考过程（如 DeepSeek 的 `reasoning_content`）。与正文 [Delta] 严格分开，
     * 绝不拼进最终回答；调用方可以展示/折叠，也可以安全忽略。
     */
    data class Reasoning(val text: String) : AiStreamEvent
    data class Done(val usagePrompt: Int?, val usageCompletion: Int?) : AiStreamEvent
    data class Error(val error: AppError) : AiStreamEvent
}
