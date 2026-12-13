package com.bilimind.core.common.model

enum class DownloadState {
    WAITING,
    DOWNLOADING,
    PAUSED,
    MERGING,
    COMPLETED,
    FAILED,
}

enum class ChunkState {
    WAITING,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
}

/** 下载任务的一次性描述，交给 DownloadRepository 执行。 */
data class DownloadSpec(
    val taskId: String,
    val url: String,
    val targetPath: String,
    val totalBytes: Long,
    val chunkCount: Int,
    val concurrency: Int,
    /** 任务的业务归属，用于 UI 关联 */
    val bvid: String = "",
    val cid: Long = 0L,
    val title: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/** UI 侧的下载任务视图。 */
data class DownloadTaskView(
    val taskId: String,
    val bvid: String,
    val title: String,
    val state: DownloadState,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val concurrency: Int,
    val rangeSupported: Boolean,
    val errorText: String?,
    val targetPath: String,
    val chunkCompleted: Int,
    val chunkTotal: Int,
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f
        else (downloadedBytes.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

/** Range 探测结果。 */
data class RangeProbeResult(
    val supported: Boolean,
    val totalBytes: Long,
    val acceptRanges: String?,
    val etag: String?,
    val lastModified: String?,
)
