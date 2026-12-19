package com.bilimind.core.common.repo

import kotlinx.coroutines.flow.Flow

enum class DarkMode { SYSTEM, LIGHT, DARK }

/**
 * 解析模式。由用户在首页每次提交前选择，并记忆上次选择。
 *
 * - [TEXT_ONLY] 仅转文字：字幕/ASR → 转写稿，**不调用任何 LLM**（不需要模型 Key）。
 * - [AI] 智能解析：转写后进入 AI 总结与对话。
 */
enum class ParseMode { TEXT_ONLY, AI }

/** 用户偏好（DataStore 持久化）。所有默认值必须可在设置页修改。 */
data class UserPreferences(
    val darkMode: DarkMode = DarkMode.SYSTEM,
    val amoledBlack: Boolean = false,
    val downloadConcurrency: Int = 4,
    val downloadChunkSizeBytes: Long = 2L * 1024 * 1024,
    val wifiOnlyDownload: Boolean = true,
    /** 语音识别 provider id。本地引擎已移除，唯一可用值为 `"deepseek"`；保留字段以兼容旧 DataStore 写入。 */
    val defaultAsrProviderId: String = "deepseek",
    val defaultSummaryProviderId: String = "",
    val defaultChatProviderId: String = "",
    /** 旧版本「本地 ASR 失败时自动回退云端」开关。本地引擎移除后恒无效果，仅保留字段兼容旧存储。 */
    val autoFallbackToAsr: Boolean = true,
    val keepTempFiles: Boolean = false,
    val tabletDualPane: Boolean = true,
    /** 上次使用的解析模式；首页默认选中它。 */
    val lastParseMode: ParseMode = ParseMode.AI,
    /** 阅读页字号倍率（0.85×–1.35×）。 */
    val readerFontScale: Float = 1f,
    /** 阅读页行距倍率（基于 ReaderTokens.bodyLineHeight 的倍数）。 */
    val readerLineHeightScale: Float = 1f,
    /** 阅读页段落间距（dp）。 */
    val readerParagraphGapDp: Int = 16,
)

interface PreferencesStore {
    val preferences: Flow<UserPreferences>
    suspend fun current(): UserPreferences
    suspend fun update(transform: (UserPreferences) -> UserPreferences)
}

/**
 * 每集（bvid + partId）的阅读位置：最后读到的段落序号。
 *
 * 独立于 [PreferencesStore] 的理由：阅读位置是「每集的流水数据」，
 * 数量随视频数增长；PreferencesStore 是「全应用只有一份的扁平键值」。
 * 混在一起会让每新增一条阅读记录都重写整份偏好快照。
 */
interface ReaderPositionStore {
    /** 没有记录时返回 null（不是 0：0 表示「就停在第一段」）。 */
    suspend fun get(videoId: String, partId: Long): Int?
    suspend fun save(videoId: String, partId: Long, segmentIndex: Int)
    suspend fun clear(videoId: String, partId: Long)
}
