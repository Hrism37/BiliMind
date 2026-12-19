package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.history.HistoryCleaner
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import kotlinx.coroutines.withContext

/**
 * [HistoryCleaner] 的 Room 实现。
 *
 * 只删转写稿 + 片段、AI 总结、聊天会话 + 消息四类内容；
 * 不碰 videos/video_parts/subtitles、download_*、ai_providers、model_configs 与 Cookie。
 * 事务内先删子表（transcript_segments、messages）再删父表，避免外键失败。
 */
class HistoryCleanerImpl(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : HistoryCleaner {

    override suspend fun clearHistory(): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(
            code = ErrorCode.DB_WRITE_FAILED,
            userMessage = "清空历史失败，请重试",
            retryable = true,
        ) {
            db.withTransaction {
                deleteAllHistoryContent(
                    object : HistoryDeleteOps {
                        override suspend fun deleteAllSegments() = db.transcriptDao().deleteAllSegments()
                        override suspend fun deleteAllTranscripts() = db.transcriptDao().deleteAllTranscripts()
                        override suspend fun deleteAllSummaries() = db.summaryDao().deleteAll()
                        override suspend fun deleteAllMessages() = db.chatDao().deleteAllMessages()
                        override suspend fun deleteAllConversations() = db.chatDao().deleteAllConversations()
                    },
                )
            }
        }
    }
}

/** 清空历史的删除动作集合；抽成接口便于 JVM 单测验证删除范围与顺序。 */
internal interface HistoryDeleteOps {
    suspend fun deleteAllSegments()
    suspend fun deleteAllTranscripts()
    suspend fun deleteAllSummaries()
    suspend fun deleteAllMessages()
    suspend fun deleteAllConversations()
}

/** 固定顺序：先子表（片段、消息）再父表（转写头、会话），最后清 AI 总结。 */
internal suspend fun deleteAllHistoryContent(ops: HistoryDeleteOps) {
    ops.deleteAllSegments()
    ops.deleteAllTranscripts()
    ops.deleteAllSummaries()
    ops.deleteAllMessages()
    ops.deleteAllConversations()
}
