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
    data class Done(val usagePrompt: Int?, val usageCompletion: Int?) : AiStreamEvent
    data class Error(val error: AppError) : AiStreamEvent
}
