package com.bilimind.core.database.converter

import androidx.room.TypeConverter
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.database.text.TextCodec

/**
 * Room 类型转换器。
 *
 * **为什么枚举一律存 `name` 而不是 ordinal**：
 * ordinal 与声明顺序绑死，将来在枚举中间插入一个常量，历史数据就会整体错位，
 * 而这种错误不会报错、只会把「已暂停」读成「下载中」。存 `name` 的代价只是几十字节，
 * 换来的是可读（直接翻数据库就能看懂）和可增删（新增常量不影响旧行）。
 *
 * 为什么不用 kotlinx.serialization 编解码集合：
 * 本模块的 build.gradle.kts 没有 serialization 插件与依赖，而依赖清单由 lead 维护；
 * 为了「存一个 Map」去动全项目的依赖表不值得，所以集合走 [TextCodec] 的转义文本格式。
 */
class Converters {

    // ---------- 转写相关枚举 ----------

    @TypeConverter
    fun timestampTypeToString(value: TimestampType): String = value.name

    @TypeConverter
    fun stringToTimestampType(value: String): TimestampType =
        parseEnum(value, TimestampType.entries)

    @TypeConverter
    fun transcriptSourceToString(value: TranscriptSource): String = value.name

    @TypeConverter
    fun stringToTranscriptSource(value: String): TranscriptSource =
        parseEnum(value, TranscriptSource.entries)

    // ---------- 下载相关枚举 ----------

    @TypeConverter
    fun downloadStateToString(value: DownloadState): String = value.name

    @TypeConverter
    fun stringToDownloadState(value: String): DownloadState =
        parseEnum(value, DownloadState.entries)

    @TypeConverter
    fun chunkStateToString(value: ChunkState): String = value.name

    @TypeConverter
    fun stringToChunkState(value: String): ChunkState =
        parseEnum(value, ChunkState.entries)

    // ---------- 对话 / AI 相关枚举 ----------

    @TypeConverter
    fun chatRoleToString(value: ChatRole): String = value.name

    @TypeConverter
    fun stringToChatRole(value: String): ChatRole =
        parseEnum(value, ChatRole.entries)

    @TypeConverter
    fun providerKindToString(value: ProviderKind): String = value.name

    @TypeConverter
    fun stringToProviderKind(value: String): ProviderKind =
        parseEnum(value, ProviderKind.entries)

    // ---------- 集合 ----------

    /** `SummaryDoc.partIds`：分 P 的 cid 列表，元素是 Long，用逗号分隔即可无损还原。 */
    @TypeConverter
    fun longListToString(value: List<Long>): String = TextCodec.encodeLongList(value)

    @TypeConverter
    fun stringToLongList(value: String): List<Long> = TextCodec.decodeLongList(value)

    /**
     * 下载任务续传所需的请求头。
     *
     * 注意：写入前必须经过 `sanitizeHeaders` 过滤掉 Cookie / Authorization 等凭据，
     * 这里只负责编解码，不负责判断该不该存。
     */
    @TypeConverter
    fun stringMapToString(value: Map<String, String>): String = TextCodec.encodeMap(value)

    @TypeConverter
    fun stringToStringMap(value: String): Map<String, String> = TextCodec.decodeMap(value)

    /**
     * 反序列化枚举。
     *
     * 为什么不静默回退到某个默认值：把「读不懂的状态」伪装成「等待中」，会让用户看到
     * 一个假的进度而永远等不到结果。抛异常后由仓库层统一转成 `AppResult.Failure`，
     * 至少错误是可见的、可上报的。
     */
    private fun <T : Enum<T>> parseEnum(raw: String, values: List<T>): T =
        values.firstOrNull { it.name == raw }
            ?: throw IllegalArgumentException("数据库中出现未知的枚举值：$raw")
}
