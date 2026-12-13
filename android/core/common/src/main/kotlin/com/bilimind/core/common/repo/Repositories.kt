package com.bilimind.core.common.repo

import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.flow.Flow

/**
 * 视频解析与存储。实现在 :data:parser + :core:database。
 */
interface VideoRepository {
    suspend fun resolve(rawInput: String): AppResult<VideoInfo>
    suspend fun saveVideo(info: VideoInfo): AppResult<Unit>
    fun observeRecent(limit: Int = 20): Flow<List<VideoInfo>>
    suspend fun getVideo(bvid: String): VideoInfo?
    suspend fun deleteVideo(bvid: String, deleteLocalFiles: Boolean): AppResult<Unit>
    /** 记录本次使用的模型标签，仅用于首页「最近使用的模型」。 */
    suspend fun recordModelUsage(bvid: String, modelLabel: String)
    fun observeRecentModels(limit: Int = 5): Flow<List<String>>
    /** 读取某个分 P 的可用字幕轨（可能为空）。 */
    suspend fun fetchSubtitleTracks(bvid: String, cid: Long): AppResult<List<com.bilimind.core.common.model.SubtitleTrack>>
    /** 下载并解析字幕内容为片段。 */
    suspend fun fetchSubtitleContent(bvid: String, cid: Long, track: com.bilimind.core.common.model.SubtitleTrack): AppResult<Transcript>
}

interface TranscriptRepository {
    suspend fun getTranscript(bvid: String, cid: Long): Transcript?
    fun observeTranscript(bvid: String, cid: Long): Flow<Transcript?>
    suspend fun saveTranscript(transcript: Transcript): AppResult<Unit>
    suspend fun deleteTranscript(bvid: String, cid: Long): AppResult<Unit>
    /** 关键词检索，供 RAG 使用。首版为本地朴素检索，不引入向量库。 */
    suspend fun searchSegments(bvid: String, keyword: String, limit: Int = 8): List<TranscriptSegment>
}

interface DownloadRepository {
    fun observeTasks(): Flow<List<DownloadTaskView>>
    fun observeTask(taskId: String): Flow<DownloadTaskView?>
    suspend fun enqueue(spec: DownloadSpec): AppResult<String>
    suspend fun pause(taskId: String): AppResult<Unit>
    suspend fun resume(taskId: String): AppResult<Unit>
    suspend fun cancel(taskId: String): AppResult<Unit>
    /** 应用重启后恢复未完成任务。 */
    suspend fun restorePending(): AppResult<Int>
}

interface SummaryRepository {
    fun observeSummary(bvid: String): Flow<SummaryDoc?>
    suspend fun getSummary(bvid: String): SummaryDoc?
    suspend fun saveSummary(doc: SummaryDoc): AppResult<Unit>
    suspend fun deleteSummary(bvid: String): AppResult<Unit>
}

interface ChatRepository {
    fun observeMessages(sessionId: Long): Flow<List<ChatMessage>>
    suspend fun ensureSession(bvid: String): Long
    suspend fun sessionFor(bvid: String): Long?
    suspend fun appendMessage(message: ChatMessage): AppResult<Long>
    suspend fun clearSession(sessionId: Long): AppResult<Unit>
    suspend fun deleteSessionFor(bvid: String): AppResult<Unit>
}

interface AiModelRepository {
    fun observeProviders(): Flow<List<AiProviderConfig>>
    suspend fun getProvider(id: String): AiProviderConfig?
    suspend fun saveProvider(config: AiProviderConfig): AppResult<Unit>
    suspend fun deleteProvider(id: String): AppResult<Unit>
    suspend fun setDefaultForSummary(id: String): AppResult<Unit>
    suspend fun setDefaultForChat(id: String): AppResult<Unit>
    suspend fun testConnection(id: String): AppResult<ConnectionTestReport>
    /** 保存 API Key（写入 Keystore 加密存储，绝不落明文到数据库）。 */
    suspend fun saveApiKey(providerId: String, apiKey: String): AppResult<Unit>
    suspend fun deleteApiKey(providerId: String): AppResult<Unit>
}

/** RAG 检索。首版：关键词检索 + 可选向量检索，禁止为了用向量库而过度设计。 */
interface RagRetriever {
    suspend fun retrieve(bvid: String, question: String, topK: Int = 8): List<RetrievedSegment>
}
