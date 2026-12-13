package com.bilimind.core.database.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.UserPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * 用 AndroidX DataStore（Preferences）实现 [PreferencesStore]。
 *
 * 为什么是 DataStore 而不是 SharedPreferences：
 * - SharedPreferences 的 `apply()` 是异步落盘但**读是同步的**，在主线程读会阻塞；
 *   DataStore 从 API 上就只有 `Flow`，逼着调用方不阻塞主线程。
 * - DataStore 的写入是**串行化**的，天然不会出现两个协程同时改偏好导致丢更新——
 *   SharedPreferences 的 read-modify-write 需要调用方自己加锁。
 *
 * 为什么放在 `:core:database` 而不是新建模块：
 * 契约（docs/01）把「Repository 实现 · Room · DataStore」划在同一个数据层，
 * 两者共享同一个 `Context` 生命周期与 IO 调度器，拆开只会多一层空壳。
 *
 * 存的是**扁平键值**而不是序列化整个 `UserPreferences` 对象，
 * 这样新增字段时旧版本数据不会因为反序列化失败而整体丢失（缺省走默认值）。
 */
private val Context.preferenceDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "bilimind_prefs",
)

class DataStorePreferencesStore(
    context: Context,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : PreferencesStore {

    // 只保留 applicationContext，避免把 Activity 关在 DataStore 里造成泄漏。
    private val appContext: Context = context.applicationContext

    private val store: DataStore<Preferences> get() = appContext.preferenceDataStore

    /**
     * 读取全部偏好。任何单个字段缺失都回退到 [UserPreferences] 的默认值，
     * 不做「整份对象缺失就整份重置」——那会让用户改过一个开关后其它设置全部丢失。
     */
    override val preferences: Flow<UserPreferences> = store.data.map { it.toUserPreferences() }

    /**
     * 取当前值的快照。`first()` 是必需的：`Flow` 本身不是值，
     * 调用方要「现在就拿到配置」只能取第一帧。
     */
    override suspend fun current(): UserPreferences = preferences.first()

    /**
     * 读改写。DataStore 的 `edit` 内部持有写锁，所以这里的 [transform]
     * 在**同一个临界区**内执行，不会出现两次并发 update 互相覆盖。
     *
     * 注意 transform 与 edit 的 transform 不是一回事：前者是我们自己的
     * 领域变换（`UserPreferences -> UserPreferences`），后者拿到的是 `MutablePreferences`。
     */
    override suspend fun update(transform: (UserPreferences) -> UserPreferences) {
        withContext(dispatchers.io) {
            store.edit { mutable ->
                val before = mutable.toUserPreferences()
                val after = transform(before)
                if (after == before) return@edit
                mutable.writeAll(after)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 键定义与映射。集中在一处，避免读写两边的键名拼写不一致（这类 bug 不会编译报错，
// 只会表现为「设置保存后重启就丢」，极难排查）。
// ---------------------------------------------------------------------------

private val KEY_DARK_MODE = stringPreferencesKey("dark_mode")
private val KEY_AMOLED = booleanPreferencesKey("amoled_black")
private val KEY_DOWNLOAD_CONCURRENCY = intPreferencesKey("download_concurrency")
private val KEY_CHUNK_SIZE = longPreferencesKey("download_chunk_size_bytes")
private val KEY_WIFI_ONLY = booleanPreferencesKey("wifi_only_download")
private val KEY_ASR_PROVIDER = stringPreferencesKey("default_asr_provider_id")
private val KEY_SUMMARY_PROVIDER = stringPreferencesKey("default_summary_provider_id")
private val KEY_CHAT_PROVIDER = stringPreferencesKey("default_chat_provider_id")
private val KEY_AUTO_FALLBACK = booleanPreferencesKey("auto_fallback_to_asr")
private val KEY_KEEP_TEMP = booleanPreferencesKey("keep_temp_files")
private val KEY_TABLET_DUAL_PANE = booleanPreferencesKey("tablet_dual_pane")

/** 下载并发数的合理区间：下限 1（否则完全不下载），上限 8（B站有风控，再多只是自我限流）。 */
private const val MIN_CONCURRENCY = 1
private const val MAX_CONCURRENCY = 8

/** 分块下限 256 KiB：再小的话单块 HTTP 开销会超过实际传输。 */
private const val MIN_CHUNK_SIZE_BYTES = 256L * 1024L

/**
 * 解析 [DarkMode]。用 `entries.find` 而不是 `valueOf`：
 * 枚举被重命名或历史值被移除时，`valueOf` 会抛 `IllegalArgumentException`
 * 让整个偏好读取崩掉，而这里回退到默认值即可。
 */
private fun String.toDarkModeOrNull(): DarkMode? =
    DarkMode.entries.find { it.name == this }

/** `MutablePreferences` → 领域对象。缺键走默认值。 */
private fun Preferences.toUserPreferences(): UserPreferences {
    val defaults = UserPreferences()
    return UserPreferences(
        darkMode = get(KEY_DARK_MODE)?.toDarkModeOrNull() ?: defaults.darkMode,
        amoledBlack = get(KEY_AMOLED) ?: defaults.amoledBlack,
        downloadConcurrency = (get(KEY_DOWNLOAD_CONCURRENCY) ?: defaults.downloadConcurrency)
            .coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY),
        downloadChunkSizeBytes = (get(KEY_CHUNK_SIZE) ?: defaults.downloadChunkSizeBytes)
            .coerceAtLeast(MIN_CHUNK_SIZE_BYTES),
        wifiOnlyDownload = get(KEY_WIFI_ONLY) ?: defaults.wifiOnlyDownload,
        defaultAsrProviderId = get(KEY_ASR_PROVIDER) ?: defaults.defaultAsrProviderId,
        defaultSummaryProviderId = get(KEY_SUMMARY_PROVIDER) ?: defaults.defaultSummaryProviderId,
        defaultChatProviderId = get(KEY_CHAT_PROVIDER) ?: defaults.defaultChatProviderId,
        autoFallbackToAsr = get(KEY_AUTO_FALLBACK) ?: defaults.autoFallbackToAsr,
        keepTempFiles = get(KEY_KEEP_TEMP) ?: defaults.keepTempFiles,
        tabletDualPane = get(KEY_TABLET_DUAL_PANE) ?: defaults.tabletDualPane,
    )
}

/** 领域对象 → `MutablePreferences`。全量写入，保证与 [toUserPreferences] 对称。 */
private fun MutablePreferences.writeAll(value: UserPreferences) {
    this[KEY_DARK_MODE] = value.darkMode.name
    this[KEY_AMOLED] = value.amoledBlack
    this[KEY_DOWNLOAD_CONCURRENCY] = value.downloadConcurrency
    this[KEY_CHUNK_SIZE] = value.downloadChunkSizeBytes
    this[KEY_WIFI_ONLY] = value.wifiOnlyDownload
    this[KEY_ASR_PROVIDER] = value.defaultAsrProviderId
    this[KEY_SUMMARY_PROVIDER] = value.defaultSummaryProviderId
    this[KEY_CHAT_PROVIDER] = value.defaultChatProviderId
    this[KEY_AUTO_FALLBACK] = value.autoFallbackToAsr
    this[KEY_KEEP_TEMP] = value.keepTempFiles
    this[KEY_TABLET_DUAL_PANE] = value.tabletDualPane
}
