package com.bilimind.core.database.repo

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryCleanerImplTest {

    @Test
    fun `clear deletes only transcripts summaries and chats in child-first order`() = runBlocking {
        val tables = FakeHistoryTables()
        deleteAllHistoryContent(tables)

        assertTrue(tables.transcriptSegments.isEmpty())
        assertTrue(tables.transcripts.isEmpty())
        assertTrue(tables.summaries.isEmpty())
        assertTrue(tables.messages.isEmpty())
        assertTrue(tables.conversations.isEmpty())

        // 不在清空范围内的数据必须原样保留
        assertEquals(listOf("video-1"), tables.videos)
        assertEquals(listOf("part-1"), tables.videoParts)
        assertEquals(listOf("subtitle-1"), tables.subtitles)
        assertEquals(listOf("download-task"), tables.downloadTasks)
        assertEquals(listOf("download-chunk"), tables.downloadChunks)
        assertEquals(listOf("ai-provider"), tables.aiProviders)
        assertEquals(listOf("model-config"), tables.modelConfigs)
        assertEquals(listOf("cookie"), tables.cookies)

        assertEquals(
            listOf("segments", "transcripts", "summaries", "messages", "conversations"),
            tables.callLog,
        )
    }

    @Test
    fun `clear is safe when history tables are already empty`() = runBlocking {
        val tables = FakeHistoryTables(empty = true)
        deleteAllHistoryContent(tables)
        assertTrue(tables.transcriptSegments.isEmpty())
        assertTrue(tables.transcripts.isEmpty())
        assertTrue(tables.summaries.isEmpty())
        assertTrue(tables.messages.isEmpty())
        assertTrue(tables.conversations.isEmpty())
        assertEquals(5, tables.callLog.size)
    }

    private class FakeHistoryTables(empty: Boolean = false) : HistoryDeleteOps {
        val transcriptSegments = mutableListOf<String>().apply { if (!empty) add("segment") }
        val transcripts = mutableListOf<String>().apply { if (!empty) add("transcript") }
        val summaries = mutableListOf<String>().apply { if (!empty) add("summary") }
        val messages = mutableListOf<String>().apply { if (!empty) add("message") }
        val conversations = mutableListOf<String>().apply { if (!empty) add("conversation") }
        val videos = mutableListOf("video-1")
        val videoParts = mutableListOf("part-1")
        val subtitles = mutableListOf("subtitle-1")
        val downloadTasks = mutableListOf("download-task")
        val downloadChunks = mutableListOf("download-chunk")
        val aiProviders = mutableListOf("ai-provider")
        val modelConfigs = mutableListOf("model-config")
        val cookies = mutableListOf("cookie")
        val callLog = mutableListOf<String>()

        override suspend fun deleteAllSegments() {
            callLog += "segments"
            transcriptSegments.clear()
        }

        override suspend fun deleteAllTranscripts() {
            callLog += "transcripts"
            transcripts.clear()
        }

        override suspend fun deleteAllSummaries() {
            callLog += "summaries"
            summaries.clear()
        }

        override suspend fun deleteAllMessages() {
            callLog += "messages"
            messages.clear()
        }

        override suspend fun deleteAllConversations() {
            callLog += "conversations"
            conversations.clear()
        }
    }
}
