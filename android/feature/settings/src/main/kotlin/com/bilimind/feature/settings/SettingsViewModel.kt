package com.bilimind.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.UserPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 设置页 ViewModel。
 *
 * 构造参数只有 [PreferencesStore] **接口**——feature 模块不允许依赖 `:core:database`，
 * 实现由 `:app` 的组合根注入。
 */
class SettingsViewModel(
    private val store: PreferencesStore,
) : ViewModel() {

    private val _preferences = MutableStateFlow(UserPreferences())
    val preferences: StateFlow<UserPreferences> = _preferences.asStateFlow()

    /**
     * 写入失败时的用户可见文案。
     *
     * 单独一路而不是塞进 [preferences]：偏好本身是值对象，加一个 error 字段会污染
     * 领域模型；而且写失败时我们希望界面上的开关**回弹到真实值**，错误则浮在上面。
     */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init {
        observePreferences()
    }

    /**
     * 订阅偏好。
     *
     * `catch` 放在 `collect` 之前：DataStore 读盘异常时把它转成可见文案，
     * 否则协程静默结束、界面永远显示默认值，用户会以为设置没保存。
     */
    private fun observePreferences() {
        viewModelScope.launch {
            store.preferences
                .catch { throwable ->
                    _error.value = "读取设置失败：" + (throwable.message ?: "未知原因")
                }
                .collect { value ->
                    _preferences.value = value
                }
        }
    }

    fun setDarkMode(mode: DarkMode) = write { current -> current.copy(darkMode = mode) }

    /**
     * AMOLED 纯黑开关。
     *
     * 这里**不做**「浅色模式下禁止打开」的拦阻——那是界面的职责（界面要知道
     * 当前该开关是否可用）。但值本身允许写：用户先从深色关了开关、再切浅色时，
     * 不该因为切主题而把偏好悄悄改掉。
     */
    fun setAmoled(enabled: Boolean) = write { current -> current.copy(amoledBlack = enabled) }

    /**
     * 下载并发数。
     *
     * 钳制在 1..8：下限 1 否则等于不下载；上限 8 是因为 B站有风控，再多只是自我限流。
     * 与 `DataStorePreferencesStore` 里的 `MIN_CONCURRENCY` / `MAX_CONCURRENCY` 一致——
     * 那两处常量是**读时兜底**，这里是**写时收口**，两边同值才不会出现
     * 「设置页显示 9、读回来却是 8」这种对不上的现象。
     */
    fun setDownloadConcurrency(count: Int) = write { current ->
        current.copy(downloadConcurrency = count.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY))
    }

    /**
     * 分块大小（字节）。
     *
     * 下限 256 KiB 由实现兜底（再小的话单块 HTTP 开销会超过实际传输），
     * 这里写时也先钳一次，让界面回读到的值与用户刚选的选项一致。
     */
    fun setChunkSize(bytes: Long) = write { current ->
        current.copy(downloadChunkSizeBytes = bytes.coerceAtLeast(MIN_CHUNK_SIZE_BYTES))
    }

    fun setWifiOnly(enabled: Boolean) = write { current -> current.copy(wifiOnlyDownload = enabled) }

    fun setDefaultAsrProvider(id: String) = write { current ->
        current.copy(defaultAsrProviderId = id)
    }

    fun setAutoFallback(enabled: Boolean) = write { current ->
        current.copy(autoFallbackToAsr = enabled)
    }

    fun setKeepTempFiles(enabled: Boolean) = write { current -> current.copy(keepTempFiles = enabled) }

    /** 用户关掉错误条。 */
    fun dismissError() {
        _error.value = null
    }

    /**
     * 统一包一次写操作。
     *
     * [PreferencesStore.update] 的返回类型是 `Unit`，**没有失败通道**——
     * 它内部靠 `appRunCatching` 之外的 try 语义，异常会直接抛出。所以这里必须自己
     * try/catch 才能把失败变成可见文案，否则就是"用户改了、界面动了、其实没存"。
     *
     * 不吞 [CancellationException]：协程被取消不是错误，吃掉它会让结构化并发失效。
     */
    private fun write(transform: (UserPreferences) -> UserPreferences) {
        viewModelScope.launch {
            try {
                store.update(transform)
                // 写成功就清掉上一次的错误，否则一条旧错误会一直挂着。
                _error.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _error.value = "设置没保存成功：" + (e.message ?: e::class.java.simpleName)
            }
        }
    }

    private companion object {
        /** 与 `DataStorePreferencesStore.MIN_CONCURRENCY` 同值：下限 1，否则完全不下载。 */
        const val MIN_CONCURRENCY = 1

        /** 与 `DataStorePreferencesStore.MAX_CONCURRENCY` 同值：B站有风控，再多只是自我限流。 */
        const val MAX_CONCURRENCY = 8

        /** 与 `DataStorePreferencesStore.MIN_CHUNK_SIZE_BYTES` 同值：256 KiB。 */
        const val MIN_CHUNK_SIZE_BYTES = 256L * 1024L
    }
}

/**
 * 手写 Factory，与本工程其余 feature 模块一致。
 *
 * 不用 `viewModelFactory { initializer { } }`：显式类让「这个 ViewModel 需要什么」一眼可见，
 * 也避免多引一套 API 依赖。
 */
class SettingsViewModelFactory(
    private val store: PreferencesStore,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            "SettingsViewModelFactory 不能创建 " + modelClass.name
        }
        return SettingsViewModel(store) as T
    }
}
