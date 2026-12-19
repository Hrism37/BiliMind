package com.bilimind.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.history.HistoryCleaner
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.common.repo.WorkBuddyAccount
import com.bilimind.core.common.repo.WorkBuddyAccountGateway
import com.bilimind.core.common.repo.WorkBuddyLoginPollResult
import com.bilimind.core.common.repo.WorkBuddyLoginPrompt
import com.bilimind.core.common.repo.WorkBuddyModelSyncResult
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 设置页 ViewModel。
 *
 * 构造参数只有 [PreferencesStore]、可选的 [AiModelRepository] 与可选的 [SecretStore] **接口**——
 * feature 模块不允许依赖 `:core:database` / `:data:*`，实现由 `:app` 的组合根注入。
 *
 * 为什么仓库是可选的：设置页的「默认总结 / 对话模型」下拉需要当前已配置的服务商清单，
 * 而清单的唯一真源是模型仓库；但旧的接线（以及只测偏好读写的调用方）只传
 * [PreferencesStore] 也能工作——此时 [providers] 恒为空，设置页会显示「还没有服务商」的
 * 引导文案而不是假装有数据。**要启用默认模型选择，`:app` 必须把 `graph.aiModelRepository`
 * 一起传进来。**
 *
 * 为什么 [SecretStore] 也是可选的：B站 Cookie 设置同样依赖加密存储；未注入时状态行显示
 * 「未配置」，点保存/删除会给出明确错误，而不是假装写入成功。**要启用 B站 Cookie 设置，
 * `:app` 必须把 `graph.secretStore` 一起传进来。**
 *
 * 为什么 [WorkBuddyAccountGateway] 也是可选的：WorkBuddy 授权登录由 `:data:llm` 的
 * `WorkBuddyAuth` 完成，feature 不能依赖它；`:app` 通过适配器注入。未注入时 WorkBuddy
 * 分区降级为「不可用」，不会出现点了没反应的按钮。**要启用 WorkBuddy 账号分区，
 * `:app` 必须把 `graph.workBuddyAccountGateway` 一起传进来。**
 */
class SettingsViewModel(
    private val store: PreferencesStore,
    private val aiModelRepository: AiModelRepository? = null,
    private val secretStore: SecretStore? = null,
    private val workBuddyAccountGateway: WorkBuddyAccountGateway? = null,
    private val historyCleaner: HistoryCleaner? = null,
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

    /**
     * B站 Cookie 是否已配置（只读布尔投影）。
     *
     * 为什么不把 Cookie 值放进 UI 状态：界面只需要知道「有没有」，明文一旦进入
     * Compose 状态就可能被重组、调试工具或日志意外带出。
     */
    private val _cookieConfigured = MutableStateFlow(false)
    val cookieConfigured: StateFlow<Boolean> = _cookieConfigured.asStateFlow()

    /**
     * B站 Cookie 最近一次操作的回执文案（保存成功 / 删除成功 / 空输入被忽略）。
     *
     * 为什么不复用 [error]：成功回执不是错误，用红色 ErrorCallout 展示会误导；
     * 失败仍然走 [error]，保证 Keystore 拒绝写入时用户看到 AppError 的原因。
     */
    private val _cookieNotice = MutableStateFlow<String?>(null)
    val cookieNotice: StateFlow<String?> = _cookieNotice.asStateFlow()

    /**
     * 保存成功计数，每次成功 +1。
     *
     * 界面拿它当「清空输入草稿」的信号：只有保存成功才清；失败时保留用户刚粘贴的内容，
     * 免得 Keystore 暂时不可用时用户还要回浏览器重新复制一遍 Cookie。
     */
    private val _cookieSavedTick = MutableStateFlow(0)
    val cookieSavedTick: StateFlow<Int> = _cookieSavedTick.asStateFlow()

    /** 清空历史的结果提示。 */
    private val _historyNotice = MutableStateFlow<String?>(null)
    val historyNotice: StateFlow<String?> = _historyNotice.asStateFlow()

    /**
     * 本次页面会话是否已发起过保存/删除。
     *
     * 只用于让 [observeCookieState] 的迟到结果失效：初始读取可能在用户已点保存之后才返回，
     * 若把旧值写回 [_cookieConfigured]，界面会显示「未配置」而存储里其实已有 Cookie。
     * 读写都在 viewModelScope 的 Main 调度器上，不需要额外同步。
     */
    private var cookieMutated = false

    /**
     * WorkBuddy 账号分区的状态（账号概览 + 一次授权流程）。
     *
     * 初始 loading 跟随网关是否注入：注入了就表示首次读取凭据尚未返回，界面显示「读取中」；
     * 没注入则直接显示「不可用」。
     */
    private val _workBuddy = MutableStateFlow(
        WorkBuddyUiState(
            available = workBuddyAccountGateway != null,
            loading = workBuddyAccountGateway != null,
        ),
    )
    val workBuddy: StateFlow<WorkBuddyUiState> = _workBuddy.asStateFlow()

    /**
     * 授权轮询协程。
     *
     * 放在 viewModelScope 里是生命周期保证的关键：离开设置页 → ViewModel 被清理 →
     * viewModelScope 自动取消 → 轮询随协程退出，不会在后台继续打授权接口。
     * 用户点「取消授权」或打开浏览器失败时也会取消它。
     */
    private var workBuddyLoginJob: Job? = null

    /**
     * WorkBuddy 模型目录同步协程。
     *
     * 与授权轮询分开持有：同步不是授权流程的一部分，退出登录或离开页面时要能单独取消，
     * 取消后不再把结果写回状态。
     */
    private var workBuddyModelSyncJob: Job? = null

    /** 一次性授权事件的递增序号；只在主线程（viewModelScope 默认 Main）读写。 */
    private var workBuddyAuthNonce = 0

    init {
        observePreferences()
        observeProviders()
        observeCookieState()
        refreshWorkBuddyAccount()
    }

    /**
     * 离开设置页、ViewModel 被清理时显式取消 WorkBuddy 轮询协程。
     *
     * viewModelScope 本身也会在清理时取消，这里再取消一次，是为了把「页面销毁 = 授权中止」
     * 这个意图直接写在代码里，而不是只依赖框架的隐式行为；也避免轮询协程在清理窗口期
     * 写回已经无人观察的状态。
     */
    override fun onCleared() {
        workBuddyLoginJob?.cancel()
        workBuddyLoginJob = null
        workBuddyModelSyncJob?.cancel()
        workBuddyModelSyncJob = null
        super.onCleared()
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

    /**
     * 读一次 B站 Cookie 的配置状态。
     *
     * 不订阅 Flow：SecretStore 没有变更通知，且设置页是唯一写入方；保存/删除后直接更新
     * [_cookieConfigured]，比为 SecretStore 增加 Flow 接口更省。
     */
    private fun observeCookieState() {
        val secrets = secretStore ?: return
        viewModelScope.launch {
            when (val result = secrets.get(SecretKeys.BILI_COOKIE)) {
                is AppResult.Success -> {
                    // 初始化读取可能晚于用户点的保存/删除返回；迟到的旧值不能覆盖新状态。
                    // 与 SecretBackedCookieProvider 同口径：纯空白在读取端会被当成未配置。
                    if (!cookieMutated) {
                        _cookieConfigured.value = result.data?.trim()?.isNotEmpty() == true
                    }
                }
                is AppResult.Failure -> {
                    if (!cookieMutated) {
                        _cookieConfigured.value = false
                        _error.value = "读取 B站 Cookie 状态失败：" + result.error.message
                    }
                }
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
     * 钳制在 1..32：下限 1 否则等于不下载；上限 32 是协议与内存的安全边界。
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

    fun clearHistory() {
        val cleaner = historyCleaner
        if (cleaner == null) {
            _error.value = "清空历史未接入"
            return
        }
        viewModelScope.launch {
            when (val result = cleaner.clearHistory()) {
                is AppResult.Success -> {
                    _error.value = null
                    _historyNotice.value = "已清空转写稿、AI 总结与对话记录"
                }
                is AppResult.Failure -> {
                    _historyNotice.value = null
                    _error.value = "清空历史失败：" + result.error.message
                }
            }
        }
    }

    /** 用户重新编辑输入时收起上一次的 Cookie 回执。 */
    fun dismissCookieNotice() {
        _cookieNotice.value = null
    }

    /**
     * 保存用户粘贴的 B站 Cookie。
     *
     * 空输入直接忽略而不是删除已有值：输入框采用「留空不修改」语义，误点保存不该把
     * 已经配好的 Cookie 清掉；删除必须走明确的「删除」按钮。
     */
    fun saveCookie(raw: String) {
        val normalized = normalizeCookieInput(raw)
        if (normalized.isEmpty()) {
            _cookieNotice.value = "输入为空，未修改现有 B站 Cookie。"
            return
        }
        val secrets = secretStore
        if (secrets == null) {
            _error.value = "B站 Cookie 没保存成功：当前版本未接入加密存储（SecretStore）。"
            return
        }
        cookieMutated = true
        viewModelScope.launch {
            when (val result = secrets.put(SecretKeys.BILI_COOKIE, normalized)) {
                is AppResult.Success -> {
                    _error.value = null
                    _cookieConfigured.value = true
                    _cookieSavedTick.value += 1
                    _cookieNotice.value = "B站 Cookie 已保存到加密存储，之后的解析请求会立即带上它。"
                }
                is AppResult.Failure -> {
                    // 失败时不清输入草稿、也不改「已配置」：真实存储里可能还是旧值，界面不能撒谎。
                    _error.value = "B站 Cookie 没保存成功：" + result.error.message
                }
            }
        }
    }

    /**
     * 删除已保存的 B站 Cookie，恢复匿名访问。
     *
     * 显式调用 [SecretStore.remove] 而不是写空串：空串在实现里虽等价删除，但显式删除
     * 语义更清楚，也不依赖实现细节。
     */
    fun deleteCookie() {
        val secrets = secretStore
        if (secrets == null) {
            _error.value = "B站 Cookie 没删除成功：当前版本未接入加密存储（SecretStore）。"
            return
        }
        cookieMutated = true
        viewModelScope.launch {
            when (val result = secrets.remove(SecretKeys.BILI_COOKIE)) {
                is AppResult.Success -> {
                    _error.value = null
                    _cookieConfigured.value = false
                    _cookieNotice.value = "已删除 B站 Cookie，解析将恢复匿名访问。"
                }
                is AppResult.Failure -> {
                    _error.value = "B站 Cookie 没删除成功：" + result.error.message
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // WorkBuddy 账号：OAuth 授权码登录 + 轮询 + 退出
    // -----------------------------------------------------------------------

    /**
     * 重新读取已保存的 WorkBuddy 账号概览。
     *
     * 只读加密存储里有没有凭据与不含 token 的字段，不会触发刷新 token；token 过期由
     * 后续真正调用 WorkBuddy 的服务自行处理。
     */
    fun refreshWorkBuddyAccount() {
        val gateway = workBuddyAccountGateway ?: return
        _workBuddy.update { it.copy(loading = true, accountError = null) }
        viewModelScope.launch {
            when (val result = runWorkBuddyCall { gateway.loadAccount() }) {
                is AppResult.Success -> {
                    _workBuddy.update {
                        it.copy(loading = false, account = result.data, accountError = null)
                    }
                    // 已登录时顺带刷新一次模型目录：重启后模型配置仍在，但目录可能已更新；
                    // 同步失败只展示错误，不会清掉已有模型配置。
                    if (result.data.loggedIn) startWorkBuddyModelSync(gateway)
                }
                is AppResult.Failure -> _workBuddy.update {
                    // 读取失败不改 account：保留上一次已知状态，只把失败原因挂出来。
                    it.copy(
                        loading = false,
                        accountError = result.error.userMessage("读取 WorkBuddy 账号失败"),
                    )
                }
            }
        }
    }

    /**
     * 发起 WorkBuddy 授权登录。
     *
     * 流程：申请会话 → 把授权 URL 作为一次性事件交给界面用浏览器打开 → 在 viewModelScope
     * 里每 2 秒轮询一次，直到用户同意、取消、超时或连续失败。轮询过程中离开设置页，
     * 协程随 [viewModelScope] 一起取消。
     */
    fun startWorkBuddyLogin() {
        val gateway = workBuddyAccountGateway ?: return
        // 防连点：已经有一次授权在等待时，重复点击不应再开第二条轮询。
        if (_workBuddy.value.authorizing) return
        workBuddyLoginJob?.cancel()
        _workBuddy.update {
            it.copy(authorizing = true, authUrl = null, notice = null, accountError = null)
        }
        workBuddyLoginJob = viewModelScope.launch {
            when (val started = runWorkBuddyCall { gateway.startLogin() }) {
                is AppResult.Failure -> {
                    _workBuddy.update {
                        it.copy(
                            authorizing = false,
                            notice = started.error.userMessage("发起 WorkBuddy 授权失败，请稍后重试"),
                        )
                    }
                }
                is AppResult.Success -> {
                    // 若在申请会话期间用户已取消/离开页面，这里不再发布 URL，也不再轮询。
                    if (!isActive) return@launch
                    val prompt = started.data
                    workBuddyAuthNonce += 1
                    _workBuddy.update {
                        it.copy(authUrl = prompt.authUrl, authNonce = workBuddyAuthNonce)
                    }
                    pollWorkBuddyLogin(gateway, prompt)
                }
            }
        }
    }

    /**
     * 轮询授权进度，直到完成 / 取消 / 超时 / 连续失败。
     *
     * 总超时取 [WorkBuddyLoginPrompt.expiresInSec]（与平台 state 有效期对齐，默认 600 秒）：
     * 后端 state 都过期了还继续查只会一直拿到「pending」，白白耗电。
     */
    private suspend fun pollWorkBuddyLogin(
        gateway: WorkBuddyAccountGateway,
        prompt: WorkBuddyLoginPrompt,
    ) {
        val timeoutMs = prompt.expiresInSec.coerceAtLeast(60L) * 1000L
        val deadline = System.currentTimeMillis() + timeoutMs
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive) {
            if (System.currentTimeMillis() >= deadline) {
                finishWorkBuddyLogin("授权已超时，请重新点击「连接 WorkBuddy」发起授权。")
                return
            }
            // 先等一轮再查：浏览器刚打开时用户不可能已经点完同意，立刻请求只是白费一次往返。
            delay(WORKBUDDY_POLL_INTERVAL_MS)
            val polled = runWorkBuddyCall { gateway.pollLogin(prompt.state) }
            // 若轮询请求期间用户已点取消（或被清理），不要再把结果写回状态、更不能用失败文案
            // 覆盖「已取消」回执：取消后状态归界面本次操作所有，迟到的结果一律丢弃。
            if (!currentCoroutineContext().isActive) return
            when (polled) {
                is AppResult.Success -> when (polled.data) {
                    WorkBuddyLoginPollResult.Completed -> {
                        finishWorkBuddyLoginCompleted(gateway)
                        return
                    }
                    WorkBuddyLoginPollResult.Pending -> {
                        consecutiveFailures = 0
                    }
                }
                is AppResult.Failure -> {
                    consecutiveFailures += 1
                    // 一次网络抖动不足以判定授权失败：连续失败 3 次（约 6 秒）才放弃，
                    // 否则地铁里一次丢包就会把刚扫完码的用户踢回起点。
                    if (consecutiveFailures >= WORKBUDDY_MAX_CONSECUTIVE_FAILURES) {
                        finishWorkBuddyLogin(
                            "查询 WorkBuddy 授权状态失败：" +
                                polled.error.userMessage("请稍后重试"),
                        )
                        return
                    }
                }
            }
        }
    }

    /**
     * 授权已成功落盘后收尾：重新读一次账号概览，把昵称/过期时间带回来。
     *
     * 读概览失败不算授权失败：适配器里的 completeLogin 已经成功，凭据确实保存了，
     * 所以仍显示「已连接」，只把资料读取的失败原因挂在旁边。
     */
    private suspend fun finishWorkBuddyLoginCompleted(gateway: WorkBuddyAccountGateway) {
        workBuddyLoginJob = null
        when (val accountResult = runWorkBuddyCall { gateway.loadAccount() }) {
            is AppResult.Success -> _workBuddy.update {
                it.copy(
                    authorizing = false,
                    authUrl = null,
                    loading = false,
                    account = accountResult.data,
                    accountError = null,
                    notice = "WorkBuddy 账号已连接。",
                )
            }
            is AppResult.Failure -> _workBuddy.update {
                it.copy(
                    authorizing = false,
                    authUrl = null,
                    loading = false,
                    account = WorkBuddyAccount(loggedIn = true),
                    accountError = accountResult.error.userMessage("读取账号资料失败"),
                    notice = "WorkBuddy 账号已连接，但读取账号资料失败。",
                )
            }
        }
        // 登录成功（或重新登录成功）后立刻拉取模型目录，让模型页/默认模型选项可用。
        startWorkBuddyModelSync(gateway)
    }

    /** 轮询失败/超时收尾：清掉待打开 URL，让界面回到可再次发起的状态。 */
    private fun finishWorkBuddyLogin(notice: String) {
        workBuddyLoginJob = null
        _workBuddy.update { it.copy(authorizing = false, authUrl = null, notice = notice) }
    }

    /**
     * 用户点「取消授权」。
     *
     * cancel 后 delay / 网络请求会抛 CancellationException 并沿结构化并发退出；这里同步把
     * authorizing 置 false，界面立刻恢复可操作，不必等协程真正结束。取消不是错误，
     * 所以只给一条中性回执，不写 [error]。
     */
    fun cancelWorkBuddyLogin() {
        workBuddyLoginJob?.cancel()
        workBuddyLoginJob = null
        _workBuddy.update {
            it.copy(authorizing = false, authUrl = null, notice = "已取消 WorkBuddy 授权。")
        }
    }

    /**
     * 界面用 Intent 打开授权页失败（设备没有浏览器 / 系统拒绝）。
     *
     * 继续轮询没有意义：授权页打不开，用户永远点不了同意。中止轮询并给出原因，
     * 让用户装好浏览器后重新发起。
     */
    fun reportWorkBuddyAuthUrlOpenFailure(message: String) {
        workBuddyLoginJob?.cancel()
        workBuddyLoginJob = null
        _workBuddy.update {
            it.copy(
                authorizing = false,
                authUrl = null,
                notice = message.ifBlank {
                    "无法打开浏览器完成授权，请确认设备有可用的浏览器后重试。"
                },
            )
        }
    }

    /** 界面取走待打开的授权 URL 后立刻清空，保证一次性事件不会被重组重复触发。 */
    fun consumeWorkBuddyAuthUrl() {
        _workBuddy.update { if (it.authUrl == null) it else it.copy(authUrl = null) }
    }

    /** 用户关掉 WorkBuddy 分区的回执/错误条。 */
    fun dismissWorkBuddyNotice() {
        _workBuddy.update {
            it.copy(
                notice = null,
                accountError = null,
                modelSyncError = null,
                modelSyncNotice = null,
            )
        }
    }

    /**
     * 手动刷新 WorkBuddy 模型目录。
     *
     * 已登录时可直接调用；未登录也会走到适配器并给出「先完成授权」的失败文案，
     * 比在 UI 层静默忽略更容易排查。
     */
    fun refreshWorkBuddyModels() {
        val gateway = workBuddyAccountGateway ?: return
        startWorkBuddyModelSync(gateway)
    }

    /**
     * 启动一次模型同步（同一时刻只跑一份）。
     *
     * 目录抓取与合并都可能在后台持续几秒；用独立协程是为了不阻塞账号读取/授权收尾，
     * 结果通过 [WorkBuddyUiState.modelSyncing] / [WorkBuddyUiState.modelSyncError] /
     * [WorkBuddyUiState.modelSyncNotice] 回传。
     */
    private fun startWorkBuddyModelSync(gateway: WorkBuddyAccountGateway) {
        if (_workBuddy.value.modelSyncing) return
        _workBuddy.update {
            it.copy(modelSyncing = true, modelSyncError = null, modelSyncNotice = null)
        }
        workBuddyModelSyncJob = viewModelScope.launch {
            when (val result = runWorkBuddyCall { gateway.syncModels() }) {
                is AppResult.Success -> _workBuddy.update {
                    it.copy(
                        modelSyncing = false,
                        modelSyncError = null,
                        modelSyncNotice = describeWorkBuddyModelSync(result.data),
                    )
                }
                is AppResult.Failure -> _workBuddy.update {
                    it.copy(
                        modelSyncing = false,
                        modelSyncNotice = null,
                        modelSyncError = "同步 WorkBuddy 模型失败：" +
                            result.error.userMessage("请稍后重试"),
                    )
                }
            }
        }
    }

    /**
     * 退出 WorkBuddy 账号并删除本机凭据。
     *
     * 先中止可能仍在进行的授权轮询：凭据都要删了，再连上只会造成状态打架。
     * 失败时不改「已连接」：真实存储里可能还有凭据，界面不能撒谎。
     */
    fun logoutWorkBuddy() {
        val gateway = workBuddyAccountGateway ?: return
        workBuddyLoginJob?.cancel()
        workBuddyLoginJob = null
        workBuddyModelSyncJob?.cancel()
        workBuddyModelSyncJob = null
        _workBuddy.update {
            it.copy(
                loading = true,
                authorizing = false,
                authUrl = null,
                notice = null,
                accountError = null,
                modelSyncing = false,
                modelSyncError = null,
                modelSyncNotice = null,
            )
        }
        viewModelScope.launch {
            when (val result = runWorkBuddyCall { gateway.logout() }) {
                is AppResult.Success -> _workBuddy.update {
                    it.copy(
                        loading = false,
                        account = WorkBuddyAccount(),
                        accountError = null,
                        notice = "已退出 WorkBuddy 账号，本机凭据已删除。",
                    )
                }
                is AppResult.Failure -> _workBuddy.update {
                    it.copy(
                        loading = false,
                        notice = "退出 WorkBuddy 失败：" +
                            result.error.userMessage("请稍后重试"),
                    )
                }
            }
        }
    }

    /**
     * 包一层 WorkBuddy 网关调用，把意外异常转成可见失败。
     *
     * 网关按契约返回 [AppResult] 不抛业务异常；但加密存储/平台解析仍可能抛出运行时异常，
     * 不接住的话协程会静默死掉、界面永远停在「授权中」。不吞 [CancellationException]：
     * 协程被取消不是错误，吃掉它会让结构化并发失效。
     */
    private suspend fun <T> runWorkBuddyCall(block: suspend () -> AppResult<T>): AppResult<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "WorkBuddy 账号操作失败：" + (e.message ?: e::class.java.simpleName),
                ),
            )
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

        /** 与 `DataStorePreferencesStore.MAX_CONCURRENCY` 同值：上限 32 路。 */
        const val MAX_CONCURRENCY = 32

        /** 与 `DataStorePreferencesStore.MIN_CHUNK_SIZE_BYTES` 同值：256 KiB。 */
        const val MIN_CHUNK_SIZE_BYTES = 256L * 1024L

        /**
         * 授权轮询间隔：与 `WorkBuddyAuth.WB_AUTH_POLL_INTERVAL_MS` 同值（2 秒）。
         * 那个常量是 internal，feature 模块引用不到，所以在这里另立一份并靠注释对齐；
         * 间隔再短只是更频繁地打授权接口，对用户来说没有体感收益。
         */
        const val WORKBUDDY_POLL_INTERVAL_MS = 2_000L

        /** 连续查询失败几次后判定授权失败：3 次 × 2 秒 ≈ 6 秒，能扛过短暂抖动又不至于干等。 */
        const val WORKBUDDY_MAX_CONSECUTIVE_FAILURES = 3
    }
}

/**
 * 手写 Factory，与本工程其余 feature 模块一致。
 *
 * 不用 `viewModelFactory { initializer { } }`：显式类让「这个 ViewModel 需要什么」一眼可见，
 * 也避免多引一套 API 依赖。
 *
 * [aiModelRepository] 与 [secretStore] 都带默认值 `null`，旧的单参数构造调用不用改；
 * `:app` 接线时应传 `graph.aiModelRepository` 与 `graph.secretStore`，否则默认模型选择
 * 与 B站 Cookie 设置都不会启用。
 *
 * [workBuddyAccountGateway] 同样带默认值 `null`；`:app` 应传 `graph.workBuddyAccountGateway`，
 * 否则设置页的 WorkBuddy 账号分区显示「不可用」。
 */
class SettingsViewModelFactory(
    private val store: PreferencesStore,
    private val aiModelRepository: AiModelRepository? = null,
    private val secretStore: SecretStore? = null,
    private val workBuddyAccountGateway: WorkBuddyAccountGateway? = null,
    private val historyCleaner: HistoryCleaner? = null,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            "SettingsViewModelFactory 不能创建 " + modelClass.name
        }
        return SettingsViewModel(
            store = store,
            aiModelRepository = aiModelRepository,
            secretStore = secretStore,
            workBuddyAccountGateway = workBuddyAccountGateway,
            historyCleaner = historyCleaner,
        ) as T
    }
}

/**
 * 存储前先把用户输入整成单行 Cookie 值。
 *
 * 与 `SecretBackedCookieProvider` 的读取端归一化同口径：去掉 DevTools / curl 复制时常带的
 * `Cookie:` 前缀与 CR/LF。写前先整一次是为了让「已配置」状态与请求头实际取值一致——
 * 否则粘贴 `Cookie:` 这种空壳会被存成非空、显示已配置，请求时却被当成未配置。
 */
private fun normalizeCookieInput(raw: String): String {
    val trimmed = raw.trim()
    val withoutPrefix = if (trimmed.startsWith("Cookie:", ignoreCase = true)) {
        trimmed.substring("Cookie:".length).trim()
    } else {
        trimmed
    }
    return withoutPrefix
        .replace("\r", "")
        .replace("\n", " ")
        .trim()
}

/**
 * 错误实现里的 message 可能为空串：给调用方一个可读兜底，避免界面出现「退出 WorkBuddy 失败：」这种半句话。
 */
private fun AppError.userMessage(fallback: String): String = message.ifBlank { fallback }

/** 模型同步结果的一句话回执：只在真的新增/更新时强调变化，重复刷新保持简短。 */
private fun describeWorkBuddyModelSync(result: WorkBuddyModelSyncResult): String = when {
    result.total <= 0 -> "WorkBuddy 账号下没有可用模型。"
    result.added == 0 && result.updated == 0 ->
        "WorkBuddy 模型已是最新（共 " + result.total + " 个）。"
    else ->
        "已同步 WorkBuddy 模型：共 " + result.total + " 个" +
            "（新增 " + result.added + "，更新 " + result.updated + "）。"
}
