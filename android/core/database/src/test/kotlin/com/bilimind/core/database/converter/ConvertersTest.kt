package com.bilimind.core.database.converter

import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.TranscriptSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Converters] 的纯 JVM 单测。
 *
 * 为什么这些测试值得写：枚举转换是「悄悄错」的重灾区。若某天有人把 `DownloadState`
 * 的常量改名，`parseEnum` 会在读到历史行时抛异常——测试会在 CI 里先一步发现，
 * 而不是等用户升级后打开 App 崩在 `DatabaseModule.create()`。
 *
 * 注意：这里**不测 Room 本身**（那需要 instrumentation 或 Robolectric，两者都不可用）。
 * 只测「转换函数是双射」这个纯逻辑性质。
 */
class ConvertersTest {

    private val converters = Converters()

    // ---------- 枚举往返 ----------

    @Test
    fun `TimestampType 全部常量往返一致`() {
        for (value in TimestampType.entries) {
            assertEquals(value, converters.stringToTimestampType(converters.timestampTypeToString(value)))
        }
    }

    @Test
    fun `TranscriptSource 全部常量往返一致`() {
        for (value in TranscriptSource.entries) {
            assertEquals(value, converters.stringToTranscriptSource(converters.transcriptSourceToString(value)))
        }
    }

    @Test
    fun `DownloadState 全部常量往返一致`() {
        for (value in DownloadState.entries) {
            assertEquals(value, converters.stringToDownloadState(converters.downloadStateToString(value)))
        }
    }

    @Test
    fun `ChunkState 全部常量往返一致`() {
        for (value in ChunkState.entries) {
            assertEquals(value, converters.stringToChunkState(converters.chunkStateToString(value)))
        }
    }

    @Test
    fun `ChatRole 全部常量往返一致`() {
        for (value in ChatRole.entries) {
            assertEquals(value, converters.stringToChatRole(converters.chatRoleToString(value)))
        }
    }

    @Test
    fun `ProviderKind 全部常量往返一致`() {
        for (value in ProviderKind.entries) {
            assertEquals(value, converters.stringToProviderKind(converters.providerKindToString(value)))
        }
    }

    // ---------- 存的是 name 不是 ordinal ----------

    @Test
    fun `枚举存 name 而非 ordinal`() {
        // 这条断言是防止有人"优化"成 ordinal 的唯一护栏：ordinal 与声明顺序绑死，
        // 中间插一个常量就会让历史数据整体错位且不报错。
        assertEquals("DOWNLOADING", converters.downloadStateToString(DownloadState.DOWNLOADING))
        assertEquals("USER", converters.chatRoleToString(ChatRole.USER))
        assertEquals("BILIBILI_SUBTITLE", converters.transcriptSourceToString(TranscriptSource.BILIBILI_SUBTITLE))
    }

    // ---------- 未知值的处理 ----------

    @Test
    fun `未知枚举值抛 IllegalArgumentException 而不是静默回退`() {
        // 静默回退会把"读不懂的状态"伪装成某个合法状态，用户看到假进度却永远等不到结果。
        assertThrows(IllegalArgumentException::class.java) {
            converters.stringToDownloadState("NOT_A_REAL_STATE")
        }
    }

    @Test
    fun `枚举解析区分大小写`() {
        // 存的是 name，大小写敏感；若这里放宽，'downloading' 和 'DOWNLOADING' 会撞车。
        assertThrows(IllegalArgumentException::class.java) {
            converters.stringToDownloadState("downloading")
        }
    }

    // ---------- 集合委托 ----------

    @Test
    fun `Long 列表转换委托给 TextCodec`() {
        val values = listOf(1L, 2L, 3L)
        assertEquals(values, converters.stringToLongList(converters.longListToString(values)))
    }

    @Test
    fun `Map 转换委托给 TextCodec`() {
        val values = mapOf("a" to "1", "b" to "2")
        assertEquals(values, converters.stringToStringMap(converters.stringMapToString(values)))
    }

    @Test
    fun `空集合往返不报错`() {
        assertTrue(converters.stringToLongList(converters.longListToString(emptyList())).isEmpty())
        assertTrue(converters.stringToStringMap(converters.stringMapToString(emptyMap())).isEmpty())
    }
}
