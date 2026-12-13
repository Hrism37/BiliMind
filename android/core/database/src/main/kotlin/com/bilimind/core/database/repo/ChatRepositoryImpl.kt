package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.repo.ChatRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.entity.ConversationEntity
import com.bilimind.core.database.mapper.SummaryChatMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [ChatRepository] 的 Room 实现。
 *
 * 会话 id 是自增 Long（契约 `ChatMessage.sessionId: Long`），bvid 上有唯一索引，
 * 保证同一视频只会有 0 或 1 个会话。
 */
class ChatRepositoryImpl(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val clock: () -> Long = System::currentTimeMillis,
) : ChatRepository {

    private val dao = db.chatDao()

    override fun observeMessages(sessionId: Long): Flow<List<ChatMessage>> {
        // 0 / 负数不可能对应真实会话（自增主键从 1 起）。直接返回空流而不是让 SQL 白跑一次，
        // 也让「ensureSession 失败返回 0」这个边界在 UI 侧表现为「暂无消息」而不是异常。
        if (sessionId <= 0L) return flowOf(emptyList())
        return dao.observeMessages(sessionId).map { rows -> rows.map(SummaryChatMapper::toDomain) }
    }

    /**
     * 取会话 id，不存在就建。
     *
     * 为什么整个「查 → 插 → 再查」要在一个事务里：
     * 并发调用（例如 ViewModel 初始化 + 用户立刻发消息）时，两个协程可能同时查不到、
     * 同时插入。`IGNORE` 冲突策略保证了只有一个真正插入成功，但如果不加事务，
     * 先查的那一方可能读到「插入前」的快照，最后返回 0 或错误 id。
     * `withTransaction` 让整段在同一个连接上串行执行。
     *
     * 为什么返回 0 而不是抛异常：接口签名是 `suspend fun ensureSession(bvid: String): Long`，
     * 没有 AppResult 通道。返回 0 是「没有有效会话」的哨兵值，调用方必须处理；
     * 文档里已说明自增主键从 1 起，所以 0 不会与真实会话冲突。
     */
    override suspend fun ensureSession(bvid: String): Long = withContext(dispatchers.io) {
        runCatching {
            db.withTransaction {
                dao.findSession(bvid)?.let { return@withTransaction it.sessionId }
                val now = clock()
                dao.insertSessionIfAbsent(
                    // title 先用 bvid 占位：本层拿不到视频标题（那在 videos 表），
                    // 由上层在展示时用 VideoInfo.title 覆盖，避免为了标题而多一次跨表读。
                    ConversationEntity(bvid = bvid, title = bvid, createdAt = now, updatedAt = now),
                )
                // 无论是不是本次插入的，都以库里那行为准：并发时插入可能被 IGNORE 掉。
                dao.findSession(bvid)?.sessionId ?: 0L
            }
        }.getOrElse { e ->
            com.bilimind.core.common.log.AppLogger.e(TAG, "创建会话失败 bvid=$bvid", e)
            0L
        }
    }

    override suspend fun sessionFor(bvid: String): Long? = withContext(dispatchers.io) {
        dao.findSession(bvid)?.sessionId
    }

    /**
     * 追加消息。
     *
     * 返回新消息的自增 id（对应 `ChatMessage.id`）。`id = 0` 表示新消息，
     * 非 0 表示覆盖（「重新生成」替换上一条回答），由 `@PrimaryKey(autoGenerate = true)` 处理。
     *
     * 同时 touch 会话的 `updatedAt`：会话列表按它排序，不更新的话「刚聊过的会话」
     * 会一直沉在底部。
     */
    override suspend fun appendMessage(message: ChatMessage): AppResult<Long> =
        withContext(dispatchers.io) {
            appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "保存消息失败，请重试", retryable = true) {
                val now = clock()
                db.withTransaction {
                    val id = dao.upsertMessage(SummaryChatMapper.toEntity(message))
                    // 覆盖已有消息时 upsertMessage 返回的 rowId 可能不是 message.id，
                    // 以调用方给的 id 为准，否则「重新生成」会把 id 改掉导致 UI 失焦。
                    val effectiveId = if (message.id != 0L) message.id else id
                    dao.touchSession(message.sessionId, now)
                    effectiveId
                }
            }
        }

    override suspend fun clearSession(sessionId: Long): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "清空对话失败，请重试", retryable = true) {
            db.withTransaction {
                dao.deleteMessages(sessionId)
                dao.touchSession(sessionId, clock())
            }
            Unit
        }
    }

    /**
     * 删除某视频的会话（含消息）。
     *
     * 消息的清理依赖外键 CASCADE，但这里显式先删：理由与 `deleteTranscript` 相同——
     * 不依赖运行时的 `PRAGMA foreign_keys` 状态。
     */
    override suspend fun deleteSessionFor(bvid: String): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "删除对话失败，请重试", retryable = true) {
            db.withTransaction {
                val sessionId = dao.findSession(bvid)?.sessionId
                if (sessionId != null) dao.deleteMessages(sessionId)
                dao.deleteSessionOf(bvid)
            }
            Unit
        }
    }

    private companion object {
        const val TAG = "ChatRepositoryImpl"
    }
}
