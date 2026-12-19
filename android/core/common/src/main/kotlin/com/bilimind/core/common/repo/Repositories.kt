package com.bilimind.core.common.repo

import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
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

    /**
     * 读回任务的完整下载描述（[DownloadSpec]）。
     *
     * [observeTask] 返回的 [DownloadTaskView] 是给 UI 看的，不含 `url` / `headers` /
     * `chunkCount` 等搬字节必需的信息；而进程重启后下载引擎内存里的 `specCache` 已清空，
     * 没有这个方法就无法从库里还原 [DownloadSpec]，跨进程续传只能报「缺少下载地址」。
     *
     * 入库的 `url` 与 `headers` 在入队时已按白名单脱敏（Cookie / Authorization 不落库），
     * 读回后只用于续传请求，不得写进日志或 UI。
     *
     * @return 任务不存在时返回 `null`（调用方按「任务记录已不存在」处理，不要伪造空描述）。
     */
    suspend fun loadSpec(taskId: String): DownloadSpec?

    // --- 下载引擎回报进度的入口 -----------------------------------------------
    // 契约最初的 7 个方法是「用户操作」，缺了「引擎 → 持久层」的反向通道：
    // 引擎无法把进度、状态、Range 能力写回库，UI 就永远看不到真实进度。
    // 这里补齐 4 个方法，语义都是「幂等写入，不推进状态机以外的副作用」。

    /**
     * 回报整体已下载字节数。
     *
     * **调用方必须自己节流**（每 200ms 或每 1% 一次）。这个方法每调一次就是一次
     * SQLite 写入，按 8KB 回调粒度调用会把数据库打爆，进而让 UI 的 Flow 疯狂重组。
     *
     * 返回 Failure 表示任务已不存在（被删除/取消），引擎应停止下载。
     */
    suspend fun updateProgress(taskId: String, downloadedBytes: Long): AppResult<Unit>

    /**
     * 推进任务状态。
     *
     * 与 [pause]/[resume] 的区别：那两个是**用户意图**，带状态机校验；
     * 这个是**引擎回报**，允许 WAITING→DOWNLOADING、DOWNLOADING→MERGING、
     * MERGING→COMPLETED 等由引擎驱动的跃迁，但仍拒绝「把已完成的任务改回下载中」。
     *
     * @param errorText 非空时一并写入错误文案（FAILED 状态用），为空则清空。
     */
    suspend fun updateState(
        taskId: String,
        state: DownloadState,
        errorText: String? = null,
    ): AppResult<Unit>

    /**
     * 回报单块下载进度。续传要靠它恢复「这一块已经写了多少字节」。
     */
    suspend fun updateChunkProgress(
        chunkId: String,
        downloadedBytes: Long,
        state: ChunkState,
    ): AppResult<Unit>

    /**
     * 回报 Range 探测结果。
     *
     * 单独一个方法而不是塞进 [updateState]：探测发生在真正开始下载之前，
     * 此时状态还是 WAITING，而 UI 需要在第一帧就显示「该资源支持/不支持断点续传」。
     */
    suspend fun updateRangeSupported(taskId: String, supported: Boolean): AppResult<Unit>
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
