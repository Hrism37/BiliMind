package com.bilimind.core.common.repo

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiChatResponse
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.flow.Flow

/**
 * 统一 AI Provider。用户可自由选择 DeepSeek / 兼容 API / WorkBuddy。
 * 不允许把应用写死为任何单一厂商客户端。
 */
interface AiProvider {
    val id: String
    val kind: ProviderKind
    fun streamChat(config: AiProviderConfig, request: AiChatRequest): Flow<AiStreamEvent>
    suspend fun chat(config: AiProviderConfig, request: AiChatRequest): AppResult<AiChatResponse>
}

/**
 * 统一 ASR Provider。与 LLM 完全分离，切换总结模型不影响 ASR 选择。
 */
interface AsrProvider {
    val id: String
    val displayName: String
    fun isReady(): Flow<Boolean>
    /**
     * 逐块识别。[AudioChunk.startMs]/[AudioChunk.endMs] 是**音频分块边界**，
     * 若服务未返回句级时间戳，必须原样使用 CHUNK_LEVEL，禁止伪造句级时间戳。
     */
    fun transcribe(chunk: AudioChunk): Flow<AsrEvent>
    suspend fun prepare(): AppResult<Unit>
}

enum class SummaryStage { ESTIMATING_TOKENS, CHUNK_SUMMARIZING, REDUCING, FINALIZING }

sealed interface SummaryEvent {
    data class Stage(val stage: SummaryStage, val fraction: Float) : SummaryEvent
    data class Delta(val text: String) : SummaryEvent
    /** 模型思考过程，仅用于进度/思考展示，不进入总结文档。 */
    data class Reasoning(val text: String) : SummaryEvent
    data class Done(val doc: SummaryDoc) : SummaryEvent
    data class Failed(val error: AppError) : SummaryEvent
}

/** 视频总结器：负责长文本切分、Map-Reduce、结果组装。 */
interface VideoSummarizer {
    suspend fun summarize(
        video: VideoInfo,
        partIds: List<Long>,
        transcript: Transcript,
        providerConfig: AiProviderConfig,
    ): Flow<SummaryEvent>
}

sealed interface ChatEvent {
    data class Citations(val segments: List<RetrievedSegment>) : ChatEvent
    data class Delta(val text: String) : ChatEvent
    /** 模型思考过程，仅用于思考展示，不进入最终回答/持久化消息。 */
    data class Reasoning(val text: String) : ChatEvent
    data class Done(val fullText: String, val promptTokens: Int?, val completionTokens: Int?) : ChatEvent
    data class Failed(val error: AppError) : ChatEvent
}

/** 视频对话引擎：检索 + 组装上下文 + 流式回答。 */
interface VideoChatEngine {
    suspend fun ask(
        bvid: String,
        sessionId: Long,
        question: String,
        history: List<AiMessage>,
        providerConfig: AiProviderConfig,
    ): Flow<ChatEvent>
}

/** 音频提取与切分。 */
interface AudioExtractor {
    suspend fun extract(videoPath: String, outDir: String): AppResult<String>
    suspend fun split(audioPath: String, outDir: String, chunkTargetMs: Long, overlapMs: Long): AppResult<List<AudioChunk>>
    suspend fun durationMs(path: String): AppResult<Long>
}
