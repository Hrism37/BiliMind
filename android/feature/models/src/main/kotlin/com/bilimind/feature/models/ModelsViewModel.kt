package com.bilimind.feature.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 连接测试的状态机。
 *
 * 为什么不把结果塞成 `report: ConnectionTestReport?` + `error: AppError?` 两个可空字段：
 * 那样会出现「同时非空」和「都为 null 但正在测试」两种无法区分的组合，
 * 而界面必须能分别说清「还没测」「正在测」「测了通过/不通过」「测都没测成」。
 *
 * 注意 [Done] 里带着**完整报告**而不是一个 bool：报告里有 6 个独立项，
 * 界面要逐条展示，不能只给一个「通过/失败」。
 */
sealed interface ConnectionTestUi {
    /** 还没发起过测试。界面不显示任何结果区。 */
    data object Idle : ConnectionTestUi

    /** 正在探测。界面禁用按钮并显示进度。 */
    data class Running(val providerId: String) : ConnectionTestUi

    /** 拿到真实报告。[report] 内部的 `allPassed` 才是整体结论。 */
    data class Done(val providerId: String, val report: ConnectionTestReport) : ConnectionTestUi

    /**
     * 连报告都没拿到（仓库层直接拒绝、网络异常等）。
     *
     * 当前 `AiModelRepositoryImpl.testConnection` 恒定返回
     * `PROVIDER_UNSUPPORTED`——因为真实探测属于 `:data:ai` 的职责。
     * 这个分支就是为它准备的：界面必须如实显示「未装配」，
     * **绝不能把这种情况渲染成全部通过**。
     */
    data class Failed(val providerId: String, val error: AppError) : ConnectionTestUi
}

/**
 * 模型页状态。
 *
 * [providers] 是唯一真源（来自数据库 Flow），ViewModel 不维护本地副本，
 * 所以「删了一个但列表没动」这类不同步在结构上就不可能发生。
 */
data class ModelsUiState(
    val loading: Boolean = true,
    val providers: List<AiProviderConfig> = emptyList(),
    /** 用户可见的操作失败。读取失败与动作失败共用，但文案在各自分支里区分。 */
    val error: AppError? = null,
    /** 待二次确认删除的 provider。非空时界面弹确认框，确认前不动数据。 */
    val pendingDelete: AiProviderConfig? = null,
    /** 正在执行动作的 provider id，用于禁用对应按钮防重复点击。 */
    val busyIds: Set<String> = emptySet(),
    val connectionTest: ConnectionTestUi = ConnectionTestUi.Idle,
    /**
     * 「密钥已保存成功」的计数器。
     *
     * **API Key 明文既不能进 uiState、更不能进日志**，所以界面无法通过状态
     * 拿到「该清空输入框了」这个信号。这里用一个只增不减的计数代替：
     * 界面 `LaunchedEffect(keyInputEpoch)` 一变化就清空本地输入框。
     * 计数器不携带任何密钥信息，即使被快照化也无害。
     */
    val keyInputEpoch: Long = 0L,
) {
    /** 有数据但一条都没有：用于区分「空态」与「加载中」。 */
    val showEmpty: Boolean get() = providers.isEmpty() && !loading
}

/**
 * 模型管理页 ViewModel。
 *
 * 构造参数只有 [AiModelRepository] **接口**——feature 模块不允许依赖 `:data:*`
 * 或 `:core:database`，实现由 `:app` 的组合根（`AppGraph.aiModelRepository`）注入。
 */
class ModelsViewModel(
    private val repository: AiModelRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ModelsUiState())
    val uiState: StateFlow<ModelsUiState> = _uiState.asStateFlow()

    init {
        observeProviders()
    }

    // --- 观察 -----------------------------------------------------------------

    /**
     * 订阅 provider 列表。
     *
     * `catch` 必须放在 `collect` **之前**：上游查询抛错时把它转成可见错误，
     * 否则协程静默结束，界面永远停在加载中。
     */
    private fun observeProviders() {
        viewModelScope.launch {
            repository.observeProviders()
                .catch { throwable ->
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        error = AppError(
                            // 这是读取失败，`DB_WRITE_FAILED` 会误导排查方向，所以用 UNKNOWN
                            // 并由 message 说清「读不出来」。
                            code = ErrorCode.UNKNOWN,
                            message = "读取 AI 配置失败，请重启应用后重试",
                            detail = throwable::class.java.simpleName,
                            retryable = true,
                        ),
                    )
                }
                .collect { providers ->
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        providers = providers,
                        // 成功拿到数据就清掉上次的读取错误，否则错误条会一直挂着。
                        error = null,
                    )
                }
        }
    }

    // --- 增删改 ---------------------------------------------------------------

    /**
     * 新增 provider。
     *
     * [config] 的 `id` 为空时在这里补一个：id 是主键，空串会让所有新建项互相覆盖。
     * 正常路径下由编辑页生成并传入，这里的兜底是为了防止调用方漏填。
     *
     * **本方法不写密钥**（`saveProvider` 明确忽略 `hasKey`），密钥要单独调 [saveApiKey]。
     */
    fun addProvider(config: AiProviderConfig) {
        val normalized = if (config.id.isBlank()) {
            config.copy(id = "provider_" + System.currentTimeMillis())
        } else {
            config
        }
        runWrite(normalized.id) { repository.saveProvider(normalized) }
    }

    /** 更新已有 provider。与 [addProvider] 是同一个仓库方法，分开只是为了界面语义清晰。 */
    fun updateProvider(config: AiProviderConfig) {
        runWrite(config.id) { repository.saveProvider(config) }
    }

    /**
     * 请求删除，先等二次确认。
     *
     * 为什么不直接删：删配置会**连带删掉密钥**（仓库层行为），不可恢复。
     */
    fun requestDelete(provider: AiProviderConfig) {
        _uiState.value = _uiState.value.copy(pendingDelete = provider)
    }

    fun cancelDelete() {
        _uiState.value = _uiState.value.copy(pendingDelete = null)
    }

    /** 确认删除。先关确认框再发请求，避免用户看着一个卡住的对话框。 */
    fun confirmDelete() {
        val target = _uiState.value.pendingDelete ?: return
        _uiState.value = _uiState.value.copy(pendingDelete = null)
        // 删掉的 provider 若正是当前展示测试结果的那一个，结果也要一起清掉，
        // 否则面板会挂在一个已经不存在的配置上。
        if (_uiState.value.connectionTest.providerIdOrNull() == target.id) {
            _uiState.value = _uiState.value.copy(connectionTest = ConnectionTestUi.Idle)
        }
        runWrite(target.id) { repository.deleteProvider(target.id) }
    }

    fun setDefaultForSummary(id: String) {
        runWrite(id) { repository.setDefaultForSummary(id) }
    }

    fun setDefaultForChat(id: String) {
        runWrite(id) { repository.setDefaultForChat(id) }
    }

    // --- 密钥 -----------------------------------------------------------------

    /**
     * 保存 API Key。
     *
     * 三条纪律：
     * 1. 空串直接忽略——用户没输入时界面**不该调这个方法**，这里是第二道防线，
     *    因为仓库层把空串视作「删除密钥」，静默删掉用户已有的 Key 是灾难。
     * 2. 密钥只作为参数向下传，**绝不写入 [ModelsUiState]**，绝不记日志。
     * 3. 成功后把 [ModelsUiState.keyInputEpoch] 加一，让界面清空输入框。
     */
    fun saveApiKey(providerId: String, apiKey: String) {
        if (apiKey.isBlank()) return
        runWrite(providerId) {
            repository.saveApiKey(providerId, apiKey).also { result ->
                if (result is AppResult.Success) {
                    _uiState.value = _uiState.value.copy(
                        keyInputEpoch = _uiState.value.keyInputEpoch + 1L,
                    )
                }
            }
        }
    }

    fun deleteApiKey(providerId: String) {
        runWrite(providerId) { repository.deleteApiKey(providerId) }
    }

    // --- 连接测试 -------------------------------------------------------------

    /**
     * 发起连接测试。
     *
     * 同一时刻只允许一个测试在跑：重复点击会让「正在测 A」被「正在测 B」覆盖，
     * 结果回来时无法判断属于谁。
     */
    fun testConnection(providerId: String) {
        if (_uiState.value.connectionTest is ConnectionTestUi.Running) return
        _uiState.value = _uiState.value.copy(connectionTest = ConnectionTestUi.Running(providerId))

        viewModelScope.launch {
            when (val result = repository.testConnection(providerId)) {
                is AppResult.Success -> {
                    _uiState.value = _uiState.value.copy(
                        connectionTest = ConnectionTestUi.Done(providerId, result.data),
                    )
                }
                is AppResult.Failure -> {
                    _uiState.value = _uiState.value.copy(
                        connectionTest = ConnectionTestUi.Failed(providerId, result.error),
                    )
                }
            }
        }
    }

    /** 关掉测试结果面板。 */
    fun clearTestResult() {
        _uiState.value = _uiState.value.copy(connectionTest = ConnectionTestUi.Idle)
    }

    // --- 通用 -----------------------------------------------------------------

    /** 用户主动关掉错误条。 */
    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /**
     * 统一包一次写操作：登记 busy、把 Failure 落到 uiState、结束后取消 busy。
     *
     * 为什么写操作要登记 busy：删除/设默认都是数据库事务，用户连点两下会触发
     * 两次事务，第二次可能落在「目标已不存在」上并弹一个令人困惑的错误。
     */
    private fun runWrite(providerId: String, block: suspend () -> AppResult<Unit>) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                busyIds = _uiState.value.busyIds + providerId,
            )
            try {
                when (val result = block()) {
                    is AppResult.Success -> Unit
                    is AppResult.Failure -> {
                        _uiState.value = _uiState.value.copy(error = result.error)
                    }
                }
            } finally {
                // finally 而不是成功分支：协程被取消时 busy 也必须撤销，
                // 否则按钮会永久灰掉。
                _uiState.value = _uiState.value.copy(
                    busyIds = _uiState.value.busyIds - providerId,
                )
            }
        }
    }
}

/** 取出测试状态对应的 provider id（没有则 null）。专供内部清理逻辑使用。 */
private fun ConnectionTestUi.providerIdOrNull(): String? = when (this) {
    ConnectionTestUi.Idle -> null
    is ConnectionTestUi.Running -> providerId
    is ConnectionTestUi.Done -> providerId
    is ConnectionTestUi.Failed -> providerId
}

/**
 * 手写的 Factory。
 *
 * 与本工程其它 feature 模块保持一致：不用 `viewModelFactory { initializer { } }` DSL，
 * 一个显式 Factory 类让「这个 ViewModel 需要什么」一眼可见。
 */
class ModelsViewModelFactory(
    private val repository: AiModelRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ModelsViewModel::class.java)) {
            "ModelsViewModelFactory 不能创建 " + modelClass.name
        }
        return ModelsViewModel(repository) as T
    }
}
