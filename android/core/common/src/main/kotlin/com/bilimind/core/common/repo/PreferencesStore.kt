package com.bilimind.core.common.repo

import kotlinx.coroutines.flow.Flow

enum class DarkMode { SYSTEM, LIGHT, DARK }

/** 用户偏好（DataStore 持久化）。所有默认值必须可在设置页修改。 */
data class UserPreferences(
    val darkMode: DarkMode = DarkMode.SYSTEM,
    val amoledBlack: Boolean = false,
    val downloadConcurrency: Int = 4,
    val downloadChunkSizeBytes: Long = 2L * 1024 * 1024,
    val wifiOnlyDownload: Boolean = true,
    val defaultAsrProviderId: String = "sensevoice_local",
    val defaultSummaryProviderId: String = "",
    val defaultChatProviderId: String = "",
    val autoFallbackToAsr: Boolean = true,
    val keepTempFiles: Boolean = false,
    val tabletDualPane: Boolean = true,
)

interface PreferencesStore {
    val preferences: Flow<UserPreferences>
    suspend fun current(): UserPreferences
    suspend fun update(transform: (UserPreferences) -> UserPreferences)
}
