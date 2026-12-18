package com.bilimind.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 设置页 ViewModel。
 *
 * 构造参数只有 [PreferencesStore] 与可选的 [AiModelRepository] **接口**——
 * feature 模块不允许依赖 `:core:database` / `:data:*`，实现由 `:app` 的组合根注入。
 *
 * 为什么仓库是可选的：设置页的「默认总结 / 对话模型」下拉需要当前已配置的服务商清单，
 * 而清单的唯一真源是模型仓库；但旧的接线（以及只测偏好读写的调用方）只传
 * [PreferencesStore] 也能工作——此时 [providers] 恒为空，设置页会显示「还没有服务商」的
 * 引导文案而不是假装有数据。**要启用默认模型选择，`:app` 必须把 `graph.aiModelRepository`
 * 一起传进来。**
 */
class SettingsViewModel(
    private val store: PreferencesStore,
    private val aiModelRepository: AiModelRepository? = null,
) : ViewModel() {

    private val _preferences = MutableStateFlow(UserPreferences())
    val preferences: StateFlow<UserPreferences> = _preferences.asStateFlow()

    /**
     * 已配置的 AI 服务商清单（只读投影）。
     *
     * 不在这里维护副本：模型页增删改后数据库 Flow 会推新值，设置页的默认模型选项
     * 自动跟着变，不需要跨页刷新。未注入仓库时保持空列表。
     */
    private val _providers = MutableStateFlow<List<AiProviderConfig>>(emptyList())
    val providers: StateFlow<List<AiProviderConfig>> = _providers.asStateFlow()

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
        observeProviders()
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

    /**
     * 订阅模型清单，供「默认总结 / 对话模型」选择。
     *
     * 失败不静默：读不到清单时界面只能看到「未选择」，如果不报错，用户会以为配置丢了。
     * 这里复用 [error] 通道（与读取偏好失败同一套展示）。
     */
    private fun observeProviders() {
        val repository = aiModelRepository ?: return
        viewModelScope.launch {
            repository.observeProviders()
                .catch { throwable ->
                    _error.value = "读取模型列表失败：" + (throwable.message ?: "未知原因")
                }
                .collect { list ->
                    _providers.value = list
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

    /**
     * 默认解析模式（首页 / 解析页初始选中的模式）。
     *
     * 只写偏好，不触碰任务数据：已有任务各自的模式已经固化在任务记录里，
     * 改默认值只影响下一次新建。
     */
    fun setLastParseMode(mode: ParseMode) = write { current -> current.copy(lastParseMode = mode) }

    /**
     * 默认总结模型。
     *
     * 同时写两处：偏好里的 `defaultSummaryProviderId`（本功能的需求字段）与模型仓库里的
     * `isDefaultForSummary` 标记。为什么双写：模型页的「总结默认」PILL 读的是数据库标记，
     * 若只写偏好，两个页面会各显示一个「默认」，用户无法判断哪个生效；模型仓库现在也已
     * 具备该能力，双写让两处指向同一个服务商。未注入仓库时只写偏好。
     *
     * 空串表示「不指定」，此时不碰数据库标记——仓库没有「清除默认」的接口，
     * 界面因此也不提供「不指定」选项，避免出现偏好为空但模型页仍标着默认的假象。
     */
    fun setDefaultSummaryProvider(id: String) = writeDefaultModel(
        id = id,
        mark = { repository, target -> repository.setDefaultForSummary(target) },
        apply = { current, target -> current.copy(defaultSummaryProviderId = target) },
    )

    /** 默认对话模型（同 [setDefaultSummaryProvider]，写 `defaultChatProviderId` 与 `isDefaultForChat`）。 */
    fun setDefaultChatProvider(id: String) = writeDefaultModel(
        id = id,
        mark = { repository, target -> repository.setDefaultForChat(target) },
        apply = { current, target -> current.copy(defaultChatProviderId = target) },
    )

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

    /**
     * 默认模型的双写。
     *
     * 先写模型仓库、成功后再写偏好：如果反过来，仓库失败时偏好已经指向新服务商，
     * 界面会显示「设置没保存成功」但值却变了，用户重进设置页更困惑。
     * 仓库失败直接中止并给出它自己的原因（例如服务商已不存在）。
     */
    private fun writeDefaultModel(
        id: String,
        mark: suspend (AiModelRepository, String) -> AppResult<Unit>,
        apply: (UserPreferences, String) -> UserPreferences,
    ) {
        val target = id.trim()
        viewModelScope.launch {
            try {
                val repository = aiModelRepository
                if (repository != null && target.isNotEmpty()) {
                    val result = mark(repository, target)
                    if (result is AppResult.Failure) {
                        _error.value = "默认模型没保存成功：" + result.error.message
                        return@launch
                    }
                }
                store.update { current -> apply(current, target) }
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
 *
 * [aiModelRepository] 带默认值 `null`，旧的单参数构造调用不用改；传入后设置页的
 * 「默认总结 / 对话模型」才能列出真实服务商。`:app` 接线时应传 `graph.aiModelRepository`。
 */
class SettingsViewModelFactory(
    private val store: PreferencesStore,
    private val aiModelRepository: AiModelRepository? = null,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            "SettingsViewModelFactory 不能创建 " + modelClass.name
        }
        return SettingsViewModel(store, aiModelRepository) as T
    }
}
