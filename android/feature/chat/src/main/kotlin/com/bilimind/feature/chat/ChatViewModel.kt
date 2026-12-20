package com.bilimind.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.common.repo.ChatEvent
import com.bilimind.core.common.repo.ChatRepository
import com.bilimind.core.common.repo.VideoChatEngine
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 对话页的消息模型（UI 层）。
 *
 * 为什么不直接用 `ChatMessage`：
 * - `ChatMessage.citationsJson` 是存储格式，UI 只需要解析后的 [citations]；
 * - 乐观插入的「正在生成的回答」还没有 DB id（用负数临时 id），`ChatMessage` 的语义是已落库消息；
 * - `modelLabel` 在流式阶段可能为空，展示为可选。
 *
 * @param id DB 行 id（正数）或临时 id（负数，表示尚未落库的乐观消息）
 * @param role 发送方
 * @param content 消息正文；AI 流式阶段是当前已收到的全部文本（只增不减）
 * @param reasoning 模型思考过程（仅本轮内存态，不落库、不进入 content / 复制内容）
 * @param citations 引用片段（来自 `ChatEvent.Citations` 或解析 `citationsJson`）
 * @param modelLabel 生成该回答的模型显示名（仅 AI 消息可能有）
 * @param createdAt 创建时间（毫秒）
 */
data class ChatUiMessage(
    val id: Long,
    val role: ChatRole,
    val content: String,
    val reasoning: String = "",
    val citations: List<RetrievedSegment> = emptyList(),
    val modelLabel: String? = null,
    val createdAt: Long = 0L,
)

/**
 * 对话页 UI 状态。
 *
 * @param messages 当前展示的消息列表（已按时间顺序；不包含被「重新生成」隐藏的旧回答）
 * @param input 输入框当前内容（由 VM 持有，保证配置校验失败时不清空用户输入）
 * @param isGenerating 是否正在生成回答（期间发送按钮变「停止」）
 * @param error 最近一次错误（生成失败 / 清空失败等）；下一次发送或停止时清除
 * @param videoTitle 顶栏标题（视频标题；为空时 UI 显示「AI 对话」）
 */
data class ChatUiState(
    val messages: List<ChatUiMessage> = emptyList(),
    val input: String = "",
    val isGenerating: Boolean = false,
    val error: AppError? = null,
    val videoTitle: String = "",
)

/**
 * AI 对话页 ViewModel：负责检索增强问答（RAG）的流式收集、会话持久化、停止/重试/清空。
 *
 * 关键设计：
 * - **依赖注入**：构造注入 `VideoChatEngine`、`ChatRepository` 与 `suspend () -> AiProviderConfig?`。
 *   当前对话模型由 `:app` 从 `AiModelRepository` 的 `observeProviders()` 中选 `isDefaultForChat`
 *   后提供（`AiModelRepository` 没有同步读取默认模型的方法，不适合让 VM 自己猜默认值）。
 * - **消息持久化归属**：按 `VideoChatEngineImpl` 契约，引擎只负责落库 AI 回答；**用户消息由本 VM
 *   在调用 `ask` 前落库**。历史传给引擎的是当前展示列表（不含本次问题）。
 * - **乐观消息 + DB 观察流**：发送时立刻插入本地临时消息（负数 id），回答流式增长；
 *   `observeMessages` 回来的已落库消息会替换掉本地中内容相同的乐观消息，避免重复。
 *   本地叠加层保留那些尚未（或永远没能）落库的消息，所以 DB 写入失败时用户仍能看到本次回答。
 * - **停止**：真的取消协程 Job；未完成的半截回答不入库也不留在界面上（引擎取消时不会落库半截回答，
 *   留着它会在重进页面后消失，还会被当历史传给模型）。用户消息保留。
 * - **重新生成**：用最后一条用户问题重新提问；旧回答靠 [hiddenIds] 在本次会话内隐藏
 *   （`ChatRepository` 没有删除单条消息的方法——这是契约缺口，数据库仍会多出一条回答记录）。
 *   若重新生成失败或用户中途停止，旧回答恢复显示。
 * - 所有状态写入都有请求代数（[requestToken]）保护：取消/切换会话后，晚到的事件不会污染新状态。
 */
class ChatViewModel(
    private val chatEngine: VideoChatEngine,
    private val chatRepository: ChatRepository,
    private val chatProvider: suspend () -> AiProviderConfig?,
    private val videoRepository: VideoRepository? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    /** 当前视频 bvid；由 [loadHistory] 设置。 */
    private var currentBvid: String? = null

    /** 当前会话 id；`0` 表示尚未在 DB 建会话（首次发送时 ensureSession）。 */
    private var sessionId: Long = 0L

    /** 已加载的 (bvid, sessionId) 路由键：避免同一路由参数重复触发加载把状态冲掉。 */
    private var loadedKey: Pair<String, Long>? = null

    /** 请求代数：每次开始生成、停止、清空、切换加载都自增；过期回调直接丢弃。 */
    private var requestToken: Long = 0L

    /** 正在进行的生成任务。 */
    private var job: Job? = null

    /** 消息观察任务（每个会话一个）。 */
    private var observeJob: Job? = null
    private var observingSessionId: Long = 0L

    /** DB 观察流最近一次回读出的消息（已解析 citations、过滤 hidden）。 */
    private var persisted: List<ChatUiMessage> = emptyList()

    /**
     * 本地叠加层：尚未被 DB 观察流确认的乐观消息（含正在流式增长的 AI 占位）。
     * 顺序即插入顺序；[rebuildMessages] 把它接在 persisted 之后，保证「用户消息 → AI 回答」成对出现。
     */
    private var local: List<ChatUiMessage> = emptyList()

    /** 被「重新生成」隐藏的旧回答 DB id（仅本 VM 生命周期内有效；重进页面后会重新显示）。 */
    private val hiddenIds: MutableSet<Long> = mutableSetOf()

    /** 本次重新生成隐藏的 id 集合；失败/停止时用于恢复旧回答。 */
    private var hiddenForRegenerate: List<Long> = emptyList()

    /** 本轮正在流式生成的 AI 占位消息 id；停止时按它精确移除。 */
    private var pendingAssistantId: Long? = null

    /**
     * 本轮已完成的回答正文 → 思考过程。DB 回读确认落库后会替换本地占位消息，
     * 这里让思考过程在本次页面生命周期内继续可折叠查看；不写入数据库，重进页面后不再保留。
     */
    private val reasoningByContent = mutableMapOf<String, String>()

    /** 临时消息 id 生成器（从 -1 递减），与 DB 正数 id 永不相交。 */
    private var tempIdCounter: Long = 0L

    /**
     * 输入框内容变化。仅更新 state，不触发请求。
     * 生成期间也允许继续编辑输入（发送会被忽略，避免并发提问）。
     */
    fun onInputChange(input: String) {
        if (_uiState.value.input == input) return
        _uiState.value = _uiState.value.copy(input = input)
    }

    /**
     * 加载某个视频的历史对话。
     *
     * @param bvid 视频 bvid（必填；空白时忽略）
     * @param sessionId 指定会话 id；传 `0` 表示自动取该视频已有会话（`ChatRepository.sessionFor`），
     *   没有会话则保持空态，等首次 [send] 时由 `ensureSession` 创建
     */
    fun loadHistory(bvid: String, sessionId: Long) {
        if (bvid.isBlank()) return
        val key = bvid to sessionId
        // 同一路由参数重复调用（如重组触发的 LaunchedEffect）不重置状态：
        // 否则输入到一半的文字或正在生成的回答会被清掉。
        if (loadedKey == key) return
        loadedKey = key

        cancelGenerationInternal()
        pendingAssistantId = null
        observeJob?.cancel()
        observeJob = null
        observingSessionId = 0L

        currentBvid = bvid
        this.sessionId = if (sessionId > 0L) sessionId else 0L
        persisted = emptyList()
        local = emptyList()
        hiddenIds.clear()
        hiddenForRegenerate = emptyList()
        reasoningByContent.clear()
        _uiState.value = ChatUiState()

        val token = ++requestToken
        viewModelScope.launch {
            // 顶栏标题：优先从本地视频库补；`:app` 也可以经 ChatRoute 的 videoTitle 参数兜底。
            val title = safeCall("读取视频标题失败") { videoRepository?.getVideo(bvid)?.title }.orEmpty()
            if (token != requestToken) return@launch
            if (title.isNotBlank()) {
                _uiState.value = _uiState.value.copy(videoTitle = title)
            }

            // 路由没指定 sessionId 时复用该视频已有会话；不存在则等首次发送再创建。
            val resolved = if (sessionId > 0L) {
                sessionId
            } else {
                safeCall("查询对话会话失败") { chatRepository.sessionFor(bvid) } ?: 0L
            }
            if (token != requestToken) return@launch
            if (resolved > 0L) {
                this@ChatViewModel.sessionId = resolved
                observeSession(resolved)
            }
        }
    }

    /**
     * 发送问题并开始流式收集回答。
     *
     * 规则：
     * - 空白问题、或正在生成时重复点击 → 忽略（不排队，避免用户以为点了两次就问了两次）；
     * - 没有可用模型配置 → 进入 `error`，**不清空输入**，用户配好模型后可直接再发；
     * - 会话 id 解析失败（`ensureSession` 返回 0）→ 仍继续回答，只是不落库，不因此阻断提问；
     * - 用户消息由本 VM 在调用引擎前落库（引擎只落库 AI 回答）。
     *
     * @param question 问题文本；VM 会 trim，空串直接忽略
     */
    fun send(question: String) {
        val q = question.trim()
        if (q.isEmpty()) return
        if (_uiState.value.isGenerating) return
        val bvid = currentBvid
        if (bvid.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(
                error = AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "还没有打开视频，无法提问",
                    detail = "missing_bvid",
                    retryable = false,
                )
            )
            return
        }
        // 发送前的展示消息就是本轮历史（不含本次问题）；把角色原样转成引擎的 AiMessage。
        val history = _uiState.value.messages.map { AiMessage(role = it.role, content = it.content) }
        // 新的一轮提问不再保留上一次「重新生成」的隐藏集合（旧回答已自然留在历史里）。
        hiddenForRegenerate = emptyList()
        launchAsk(
            bvid = bvid,
            question = q,
            history = history,
            persistUserMessage = true,
            clearInputOnStart = true,
        )
    }

    /**
     * 重新生成最后一条回答：用最后一条用户问题重问，历史取该问题之前的消息。
     *
     * 为什么只支持最后一条 AI 消息（UI 也只在最后一条回答上显示「重新生成」按钮）：
     * 引擎没有「重写中间某条回答」的接口；重写更早的回答会让后续对话历史失去一致性。
     * 旧回答用 [hiddenIds] 隐藏；若本次重新生成失败或被 [stop]，旧回答会恢复显示。
     * `ChatRepository` 没有删除单条消息的方法：新回答落库后数据库会多一条记录（契约缺口），
     * 本次会话界面不会重复展示它。
     */
    fun regenerate() {
        if (_uiState.value.isGenerating) return
        val bvid = currentBvid
        if (bvid.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(
                error = AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "还没有打开视频，无法重新生成",
                    detail = "missing_bvid",
                    retryable = false,
                )
            )
            return
        }
        val messages = _uiState.value.messages
        val lastUserIndex = messages.indexOfLast { it.role == ChatRole.USER }
        if (lastUserIndex < 0) return // 没有可重新生成的提问（空会话）：不发请求、不伪造用户消息
        val question = messages[lastUserIndex].content
        val history = messages.take(lastUserIndex).map { AiMessage(role = it.role, content = it.content) }

        // 隐藏该提问之后的旧回答（含流式占位）；新回答生成成功后旧回答保持隐藏。
        val oldAnswers = messages.drop(lastUserIndex + 1).filter { it.role == ChatRole.ASSISTANT }
        val oldAnswerIds = oldAnswers.map { it.id }
        val oldPersistedIds = oldAnswerIds.filter { it > 0L }
        hiddenIds.addAll(oldPersistedIds)
        hiddenForRegenerate = oldPersistedIds
        // 本地叠加层里去掉旧回答（临时 id 为负）；该用户消息本身保留。
        local = local.filterNot { it.id in oldAnswerIds }
        rebuildMessages()

        // 若最后一条用户消息还没落库（id 为负：上次落库失败或会话未建），重新生成时补写一次。
        val persistUserMessage = messages[lastUserIndex].id < 0L
        launchAsk(
            bvid = bvid,
            question = question,
            history = history,
            persistUserMessage = persistUserMessage,
            clearInputOnStart = false,
        )
    }

    /**
     * 停止生成：真的取消 Job，清掉 `isGenerating` 与未完成的半截回答占位；保留用户消息。
     * 若在「重新生成」中途停止，恢复被隐藏的旧回答，避免问题失去回答。
     * 没有在生成时调用是无害的（幂等）。
     */
    fun stop() {
        if (!_uiState.value.isGenerating) return
        // 先记下占位 id 再取消：cancelGenerationInternal 不改 pendingAssistantId，
        // 但显式置空能防后续误用（例如连续两次 stop 的第二次）。
        val pendingId = pendingAssistantId
        cancelGenerationInternal()
        pendingAssistantId = null
        if (pendingId != null) {
            local = local.filterNot { it.id == pendingId }
        }
        if (hiddenForRegenerate.isNotEmpty()) {
            hiddenIds.removeAll(hiddenForRegenerate.toSet())
            hiddenForRegenerate = emptyList()
        }
        _uiState.value = _uiState.value.copy(isGenerating = false, error = null)
        rebuildMessages()
    }

    /**
     * 清空当前会话的全部消息（二次确认由 UI 负责，本方法执行清空）。
     *
     * 实现顺序：先把界面乐观清空，再落库；落库失败时恢复重新观察 DB（旧消息会回来）并显示错误，
     * 避免「以为清了、重进页面又出现」的错觉。
     * 若正在生成，会先停止生成。
     * 从未落库过的会话（`sessionId == 0` 且 `sessionFor` 为空）只清界面。
     */
    fun clearSession() {
        if (_uiState.value.isGenerating) {
            cancelGenerationInternal()
            pendingAssistantId = null
        }
        hiddenIds.clear()
        hiddenForRegenerate = emptyList()
        local = emptyList()
        persisted = emptyList()
        reasoningByContent.clear()
        _uiState.value = _uiState.value.copy(isGenerating = false, error = null)
        rebuildMessages()

        val token = ++requestToken
        val knownSession = sessionId
        val bvid = currentBvid
        viewModelScope.launch {
            val sid = when {
                knownSession > 0L -> knownSession
                bvid != null -> safeCall("查询对话会话失败") { chatRepository.sessionFor(bvid) } ?: 0L
                else -> 0L
            }
            if (token != requestToken) return@launch
            // 从未落过库：界面清空即完成，不需要也无从调用仓库。
            if (sid <= 0L) return@launch
            sessionId = sid

            // clearSession 返回 AppResult：直接 when 分支处理；只兜仓库实现层可能抛出的裸异常。
            val result: AppResult<Unit> = try {
                chatRepository.clearSession(sid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppResult.Failure(
                    AppError(
                        code = ErrorCode.DB_WRITE_FAILED,
                        message = "清空会话失败，请重试",
                        detail = "clear_session_exception: " + e::class.java.simpleName,
                        retryable = true,
                        cause = e,
                    )
                )
            }
            if (token != requestToken) return@launch
            when (result) {
                is AppResult.Success -> {
                    persisted = emptyList()
                    rebuildMessages()
                    // 观察流通常也会再发一次空列表；即使没发，界面也已空。
                }

                is AppResult.Failure -> {
                    // 落库失败：旧消息仍留在 DB，重新观察一次把界面恢复成真实状态。
                    AppLogger.w(TAG, "清空会话失败：" + result.error.logLine())
                    _uiState.value = _uiState.value.copy(error = result.error)
                    observingSessionId = 0L
                    observeSession(sid)
                }
            }
        }
    }

    // ---- 内部实现 ----

    /**
     * 启动一轮问答：校验模型配置 → 乐观插入用户消息与 AI 占位 → 落库用户消息 → 收集引擎事件。
     *
     * @param bvid 视频 bvid
     * @param question 本轮问题（不进 history）
     * @param history 本轮问题之前的对话历史（AiMessage 列表）
     * @param persistUserMessage 是否把用户消息写入 `ChatRepository`（`send` 为 true；`regenerate` 时若该用户消息已落库则 false）
     * @param clearInputOnStart 配置校验通过后是否清空输入框（只有 `send` 清；`regenerate` 不动输入框）
     */
    private fun launchAsk(
        bvid: String,
        question: String,
        history: List<AiMessage>,
        persistUserMessage: Boolean,
        clearInputOnStart: Boolean,
    ) {
        cancelGenerationInternal()
        pendingAssistantId = null // 上一轮占位（若有）随取消一并作废
        val token = ++requestToken
        job = viewModelScope.launch {
            val config = safeCall("读取对话模型配置失败") { chatProvider() }
            if (token != requestToken) return@launch
            if (config == null || config.disabledReason != null) {
                val message: String
                val detail: String
                if (config == null) {
                    message = "还没有配置可用的 AI 模型，请先到「模型」页添加并设为默认"
                    detail = "no_provider"
                } else {
                    message = "当前模型不可用：" + config.disabledReason
                    detail = "provider_disabled"
                }
                _uiState.value = _uiState.value.copy(
                    isGenerating = false,
                    error = AppError(
                        code = ErrorCode.PROVIDER_UNSUPPORTED,
                        message = message,
                        detail = detail,
                        // 可重试：用户去「模型」页配好后再点发送/重新生成即可；输入框未被清空。
                        retryable = true,
                    ),
                )
                return@launch
            }

            // 乐观插入：用户消息与空的 AI 占位立刻出现在列表里，流式期间逐字填充。
            val now = System.currentTimeMillis()
            val userUi = if (persistUserMessage) {
                ChatUiMessage(id = nextTempId(), role = ChatRole.USER, content = question, createdAt = now)
            } else {
                null
            }
            val assistantUi = ChatUiMessage(
                id = nextTempId(),
                role = ChatRole.ASSISTANT,
                content = "",
                citations = emptyList(),
                createdAt = now + 1L,
            )
            if (userUi != null) local = local + userUi
            local = local + assistantUi
            pendingAssistantId = assistantUi.id
            _uiState.value = _uiState.value.copy(
                isGenerating = true,
                error = null,
                input = if (clearInputOnStart) "" else _uiState.value.input,
            )
            rebuildMessages()

            // 会话：优先已有；不存在则创建。ensureSession 失败返回 0 时仍继续回答，只是不落库。
            val sid = resolveSession(bvid)
            observeSession(sid)
            if (persistUserMessage && sid > 0L) {
                val saved = appendMessage(
                    ChatMessage(
                        id = 0L,
                        sessionId = sid,
                        role = ChatRole.USER,
                        content = question,
                        createdAt = now,
                        modelLabel = null,
                        citationsJson = null,
                    )
                )
                when (saved) {
                    is AppResult.Success -> Unit
                    is AppResult.Failure -> AppLogger.w(TAG, "用户消息落库失败：" + saved.error.logLine())
                }
            }

            var citations: List<RetrievedSegment> = emptyList()
            var sawReasoning = false
            var terminal = false
            try {
                chatEngine.ask(
                    bvid = bvid,
                    sessionId = sid,
                    question = question,
                    history = history,
                    providerConfig = config,
                ).collect { event ->
                    // 取消/停止后仍在路上的事件一律丢弃：取消是正常路径，不能写回旧回答。
                    currentCoroutineContext().ensureActive()
                    if (token != requestToken) return@collect
                    when (event) {
                        is ChatEvent.Citations -> {
                            // 引用先于正文到达；暂存并挂到占位上，Done 时正文与引用一起定稿。
                            val segments = event.segments
                            citations = segments
                            updatePendingAssistant(assistantUi.id) { it.copy(citations = segments) }
                        }

                        is ChatEvent.Delta -> {
                            if (event.text.isNotEmpty()) {
                                appendPendingAssistant(assistantUi.id, event.text)
                            }
                        }

                        is ChatEvent.Reasoning -> {
                            if (event.text.isNotEmpty()) {
                                sawReasoning = true
                                appendPendingReasoning(assistantUi.id, event.text)
                            }
                        }

                        is ChatEvent.Done -> {
                            val content = event.fullText.ifBlank {
                                local.firstOrNull { it.id == assistantUi.id }?.content.orEmpty()
                            }
                            if (content.isBlank()) {
                                terminal = true
                                failAsk(
                                    token = token,
                                    assistantId = assistantUi.id,
                                    error = AppError(
                                        code = ErrorCode.UNKNOWN,
                                        message = if (sawReasoning) {
                                            "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考"
                                        } else {
                                            "模型没有返回回答内容，请重试"
                                        },
                                        detail = if (sawReasoning) "reasoning_only" else "empty_answer",
                                        retryable = true,
                                    ),
                                )
                            } else {
                                terminal = true
                                pendingAssistantId = null
                                finishAssistant(assistantUi.id, content, citations)
                                _uiState.value = _uiState.value.copy(isGenerating = false)
                            }
                        }

                        is ChatEvent.Failed -> {
                            terminal = true
                            failAsk(token = token, assistantId = assistantUi.id, error = event.error)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppException) {
                if (token == requestToken) failAsk(token = token, assistantId = assistantUi.id, error = e.error)
            } catch (e: Exception) {
                if (token == requestToken) {
                    AppLogger.w(TAG, "对话生成异常：" + e::class.java.simpleName)
                    failAsk(
                        token = token,
                        assistantId = assistantUi.id,
                        error = AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "回答生成失败，请重试",
                            detail = "chat_exception: " + e::class.java.simpleName + ": " + (e.message ?: ""),
                            retryable = true,
                            cause = e,
                        ),
                    )
                }
            }

            // 流意外结束（既没 Done 也没 Failed）时切到失败态，避免 UI 一直显示「生成中」。
            if (token == requestToken && !terminal) {
                failAsk(
                    token = token,
                    assistantId = assistantUi.id,
                    error = AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "回答生成意外中断，请重试",
                        detail = "stream_ended_without_terminal_event",
                        retryable = true,
                    ),
                )
            }
        }
    }

    /** 取消当前生成任务并让旧回调失效（不负责重置 UI 状态，由调用方按场景处理）。 */
    private fun cancelGenerationInternal() {
        requestToken++
        job?.cancel()
        job = null
    }

    /**
     * 解析/创建当前视频的会话 id。
     * 返回 `0` 表示会话不可用（仓库失败），调用方仍可继续回答，只是不落库。
     */
    private suspend fun resolveSession(bvid: String): Long {
        if (sessionId > 0L) return sessionId
        val existing = safeCall("查询对话会话失败") { chatRepository.sessionFor(bvid) } ?: 0L
        if (existing > 0L) {
            sessionId = existing
            return existing
        }
        val created = safeCall("创建对话会话失败") { chatRepository.ensureSession(bvid) } ?: 0L
        sessionId = created
        return created
    }

    /**
     * 开始观察某个会话的已落库消息。每个会话只订阅一次；切换会话时先清旧订阅。
     */
    private fun observeSession(sid: Long) {
        if (sid <= 0L) return
        if (observingSessionId == sid) return
        observingSessionId = sid
        observeJob?.cancel()
        observeJob = viewModelScope.launch {
            try {
                chatRepository.observeMessages(sid).collect { rows ->
                    onPersisted(rows.map { it.toUi() })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 观察流失败不阻断对话：已有本地消息继续展示，只是不再同步 DB 变化。
                AppLogger.w(TAG, "观察对话消息失败：" + e::class.java.simpleName)
            }
        }
    }

    /**
     * 收到 DB 回读的消息列表：
     * 1. 更新 [persisted]（hiddenIds 在重建时过滤）；
     * 2. 把内容已与库中某条消息相同的本地乐观消息移除，避免重复展示；
     * 3. 重建 `messages`。
     */
    private fun onPersisted(rows: List<ChatUiMessage>) {
        // 库里的回答没有思考过程；用本轮内存映射补回，保证 Done 后仍可展开查看思考。
        persisted = rows.map { row ->
            if (row.role == ChatRole.ASSISTANT) {
                val reasoning = reasoningByContent[row.content]
                if (!reasoning.isNullOrEmpty()) row.copy(reasoning = reasoning) else row
            } else {
                row
            }
        }
        if (local.isNotEmpty()) {
            local = local.filter { pending ->
                val alreadyStored = persisted.any { stored ->
                    stored.id !in hiddenIds &&
                        stored.role == pending.role &&
                        stored.content == pending.content &&
                        // 空的 AI 占位不与空内容消息匹配（防御：万一库里有空白消息）；
                        // 非空 AI 消息按全文内容匹配——流式结束时它等于最终落库内容。
                        (pending.role != ChatRole.ASSISTANT || pending.content.isNotBlank())
                }
                !alreadyStored
            }
        }
        rebuildMessages()
    }

    /** 用 DB 回读消息 + 本地叠加层重建 `messages`（过滤被隐藏的旧回答）。 */
    private fun rebuildMessages() {
        val merged = persisted.filter { it.id !in hiddenIds } + local
        _uiState.value = _uiState.value.copy(messages = merged)
    }

    /** 更新本地叠加层中指定 id 的消息（不存在时无操作）。 */
    private fun updatePendingAssistant(id: Long, transform: (ChatUiMessage) -> ChatUiMessage) {
        if (local.none { it.id == id }) return
        local = local.map { if (it.id == id) transform(it) else it }
        rebuildMessages()
    }

    /** 向本地叠加层的 AI 占位追加流式文本；只增不减。 */
    private fun appendPendingAssistant(id: Long, delta: String) {
        if (local.none { it.id == id }) return
        local = local.map { if (it.id == id) it.copy(content = it.content + delta) else it }
        rebuildMessages()
    }

    /** 向本地叠加层的 AI 占位追加思考过程；只增不减，绝不改动 content。 */
    private fun appendPendingReasoning(id: Long, delta: String) {
        if (local.none { it.id == id }) return
        local = local.map { if (it.id == id) it.copy(reasoning = it.reasoning + delta) else it }
        rebuildMessages()
    }

    /** 回答完成：把占位替换为最终全文与引用，并结束生成本轮。 */
    private fun finishAssistant(id: Long, fullText: String, citations: List<RetrievedSegment>) {
        val fallbackCitations = local.firstOrNull { it.id == id }?.citations.orEmpty()
        val finalCitations = if (citations.isNotEmpty()) citations else fallbackCitations
        val reasoning = local.firstOrNull { it.id == id }?.reasoning.orEmpty()
        if (reasoning.isNotEmpty()) reasoningByContent[fullText] = reasoning
        local = local.map {
            if (it.id == id) it.copy(content = fullText, citations = finalCitations) else it
        }
        hiddenForRegenerate = emptyList()
        rebuildMessages()
    }

    /**
     * 生成失败：移除未完成的 AI 占位，展示结构化错误；若在重新生成中途失败，恢复被隐藏的旧回答。
     * 只处理当前请求代数，过期回调直接忽略。
     */
    private fun failAsk(token: Long, assistantId: Long, error: AppError) {
        if (token != requestToken) return
        if (pendingAssistantId == assistantId) pendingAssistantId = null
        local = local.filterNot { it.id == assistantId }
        if (hiddenForRegenerate.isNotEmpty()) {
            hiddenIds.removeAll(hiddenForRegenerate.toSet())
            hiddenForRegenerate = emptyList()
        }
        _uiState.value = _uiState.value.copy(isGenerating = false, error = error)
        rebuildMessages()
    }

    /** 追加一条消息并处理 AppResult；仓库实现层若抛裸异常，包装成可重试的 DB 错误。 */
    private suspend fun appendMessage(message: ChatMessage): AppResult<Long> = try {
        chatRepository.appendMessage(message)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppResult.Failure(
            AppError(
                code = ErrorCode.DB_WRITE_FAILED,
                message = "保存对话消息失败",
                detail = "append_message_exception: " + e::class.java.simpleName,
                retryable = true,
                cause = e,
            )
        )
    }

    /** 把 DB 消息转成 UI 消息：citationsJson → 引用列表（容错解析，坏 JSON 退化为无引用）。 */
    private fun ChatMessage.toUi(): ChatUiMessage = ChatUiMessage(
        id = id,
        role = role,
        content = content,
        citations = parseCitations(citationsJson),
        modelLabel = modelLabel,
        createdAt = createdAt,
    )

    /** 生成一个负数临时消息 id（与 DB 正数 id 永不相交）。 */
    private fun nextTempId(): Long {
        tempIdCounter -= 1L
        return tempIdCounter
    }

    /**
     * 包装非 AppResult 的挂起读取（配置 / 视频标题 / 会话查询）：异常降级为 null 并只记类名，
     * CancellationException 原样抛出（取消不是失败，不能被吞掉）。
     */
    private suspend fun <T> safeCall(label: String, block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, label + "：" + e::class.java.simpleName)
        null
    }

    private companion object {
        const val TAG = "ChatViewModel"
    }
}

/**
 * 手写 Factory（与 `SummaryViewModelFactory`/`TranscriptViewModelFactory` 一致，本工程不引 Hilt）。
 * 参数顺序与 [ChatViewModel] 构造一致，`:app` 装配时原样传入即可。
 */
class ChatViewModelFactory(
    private val chatEngine: VideoChatEngine,
    private val chatRepository: ChatRepository,
    private val chatProvider: suspend () -> AiProviderConfig?,
    private val videoRepository: VideoRepository? = null,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            "ChatViewModelFactory 不能创建 " + modelClass.name
        }
        return ChatViewModel(
            chatEngine = chatEngine,
            chatRepository = chatRepository,
            chatProvider = chatProvider,
            videoRepository = videoRepository,
        ) as T
    }
}
