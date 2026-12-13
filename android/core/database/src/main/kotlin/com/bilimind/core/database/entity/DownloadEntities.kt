package com.bilimind.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadState

/**
 * 下载任务表，对应领域模型 `DownloadTaskView` 的持久部分。
 *
 * 为什么不给本表加「→ video_parts」的外键：下载任务可能先于视频入库创建（用户先点下载再解析），
 * 硬外键会让入队直接失败。级联清理由 `RoomVideoRepository.deleteVideo` 在同一个事务里显式完成。
 *
 * `speedBytesPerSec` 不落库：它是下载引擎用 2 秒滑动窗口算出来的瞬时值，写库只会得到一堆过时数字。
 */
@Entity(
    tableName = "download_tasks",
    indices = [Index(value = ["bvid"]), Index(value = ["status"])],
)
data class DownloadTaskEntity(
    @PrimaryKey val taskId: String,
    val bvid: String,
    val cid: Long,
    val title: String,
    val url: String,
    val targetPath: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    /** 实际切分出的块数（可能小于请求的块数，例如总字节数小于块数时）。 */
    val chunkCount: Int,
    val concurrency: Int,
    /**
     * Range 探测结果。入队时一律先写 false，真实值由下载引擎探测后回写——
     * 这里绝不预先填 true，否则 UI 会显示一个没验证过的能力。
     */
    val rangeSupported: Boolean,
    val status: DownloadState,
    val errorText: String?,
    /**
     * 续传所需的请求头（Referer / User-Agent 等）。
     * **禁止写入 Cookie / Authorization**：密钥与登录凭据一律不进数据库，
     * 写入前由 `sanitizeHeaders` 过滤。
     */
    val headers: Map<String, String>,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long?,
)

/**
 * 下载分块表。
 *
 * 任务明确要求：外键指向 [DownloadTaskEntity] 且 `onDelete = CASCADE`——
 * 任务被取消/删除时块记录必须一起消失，否则下次启动 `restorePending` 会捡到孤儿块。
 */
@Entity(
    tableName = "download_chunks",
    foreignKeys = [
        ForeignKey(
            entity = DownloadTaskEntity::class,
            parentColumns = ["taskId"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["taskId", "chunkIndex"], unique = true),
        Index(value = ["status"]),
    ],
)
data class DownloadChunkEntity(
    @PrimaryKey val chunkId: String,
    val taskId: String,
    val chunkIndex: Int,
    val startByte: Long,
    /** 闭区间终点；[UNKNOWN_END_BYTE] 表示总大小未知（服务器未给 Content-Length）。 */
    val endByte: Long,
    val downloadedBytes: Long,
    val status: ChunkState,
    val retryCount: Int,
    /** 分块临时文件路径，合并阶段按 chunkIndex 顺序拼接。 */
    val tempFilePath: String,
) {
    companion object {
        /** 总字节数未知时的占位终点。用 -1 而不是 Long.MAX_VALUE，避免参与区间运算时溢出。 */
        const val UNKNOWN_END_BYTE: Long = -1L
    }
}
