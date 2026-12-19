package com.bilimind.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.bilimind.core.database.entity.ConversationEntity
import com.bilimind.core.database.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

/**
 * 对话会话与消息的读写。
 *
 * 「取会话 id，不存在就建一个」的组合逻辑放在 `RoomChatRepository.ensureSession`，
 * 用 `withTransaction` 保证原子性；本 DAO 只提供单语句原子操作。
 */
@Dao
interface ChatDao {

    /**
     * 插入会话；bvid 唯一索引冲突时忽略。
     *
     * 返回值为 rowId，冲突被忽略时返回 -1——调用方据此判断「是不是我建的」，
     * 不必再额外查一次。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSessionIfAbsent(session: ConversationEntity): Long

    @Query("SELECT * FROM conversations WHERE bvid = :bvid LIMIT 1")
    suspend fun findSession(bvid: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE sessionId = :sessionId LIMIT 1")
    suspend fun findSessionById(sessionId: Long): ConversationEntity?

    /** 插入消息，返回自增主键。领域模型 `ChatMessage.id` 就是这个值。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: MessageEntity): Long

    /**
     * 按时间顺序观察消息。
     *
     * 为什么末尾再按 `id ASC` 排：同一毫秒内写入的「用户问 + 助手答」两行时间戳可能相同，
     * 只按 createdAt 排顺序不稳定，会导致 UI 上回答跑到提问前面。
     */
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    fun observeMessages(sessionId: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    suspend fun messagesOf(sessionId: Long): List<MessageEntity>

    @Query("UPDATE conversations SET updatedAt = :at WHERE sessionId = :sessionId")
    suspend fun touchSession(sessionId: Long, at: Long)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteMessages(sessionId: Long)

    @Query("DELETE FROM conversations WHERE bvid = :bvid")
    suspend fun deleteSessionOf(bvid: String)

    @Query("DELETE FROM conversations WHERE sessionId = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    /** 清空全部聊天消息（子表先删，避免外键约束）。 */
    @Query("DELETE FROM messages")
    suspend fun deleteAllMessages()

    /** 清空全部聊天会话，供「清空历史」使用。 */
    @Query("DELETE FROM conversations")
    suspend fun deleteAllConversations()
}
