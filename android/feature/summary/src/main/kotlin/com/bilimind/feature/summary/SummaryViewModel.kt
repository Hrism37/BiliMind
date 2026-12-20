package com.bilimind.feature.summary

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.SummaryEvent
import com.bilimind.core.common.repo.SummaryRepository
import com.bilimind.core.common.repo.SummaryStage
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.repo.VideoSummarizer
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
 * AI 总结页的五态模型：
 * [Idle]（还没有总结）→ [Running]（分段/合并阶段，带真实进度）→ [Streaming]（最终正文逐字流出）
 * → [Done]（落库并可阅读）或 [Failed]（结构化错误）。
 *
 * 为什么不把阶段、流式文本、最终文档塞进同一个 data class：
 * 这些状态互斥，密封接口能让 UI 的 `when` 穷尽检查在新增状态时直接编译报错，
 * 而不是悄悄显示一个空白区域。
 */
sealed interface SummaryUiState {
    /** 还没有总结，等待用户点击「生成总结」。 */
    data object Idle : SummaryUiState

    /**
     * 引擎仍在估算/分段/合并，[fraction] 是引擎给出的真实进度（0..1，已裁剪）。
     * 不在 UI 层伪造平滑动画：进度只反映引擎真实报告的值。
     */
    data class Running(val stage: SummaryStage, val fraction: Float) : SummaryUiState

    /** 最终正文正在流式输出，[text] 是当前已收到的全部内容（只增不减）。 */
    data class Streaming(val text: String) : SummaryUiState

    /** 最终文档已就绪（同时会 best-effort 落库）。 */
    data class Done(val doc: SummaryDoc) : SummaryUiState

    /** 生成失败，[error] 可直接交给 `ErrorCallout` 展示与重试。 */
    data class Failed(val error: AppError) : SummaryUiState
}

/**
 * AI 总结页 ViewModel。
 *
 * 设计取舍：
 * - 依赖通过构造注入，不引 Hilt（本工程统一手写 Factory 装配，见 `:app` 的 AppGraph）。
 * - 当前使用的模型配置由 `suspend () -> AiProviderConfig?` 提供：`AiModelRepository` 没有可同步读取
 *   「默认总结模型」的方法（只有 `observeProviders(): Flow` 与 `setDefaultForSummary`），
 *   直接把 Flow 装配逻辑留给 `:app`，VM 只负责消费一次配置，避免在 VM 里猜默认值。
 *   `:app` 可传 `{ aiModelRepository.observeProviders().firstOrNull { it.isDefaultForSummary } }`。
 * - `videoRepository` / `transcriptRepository` 是可选依赖：只有 `loadExisting` 与
 *   「Idle 时点生成/重试」需要从本地取回视频标题与转写；不传时仍可用 `generate(...)` 正常工作。
 *
 * 调用方约定：
 * - 已持有 [VideoInfo]/[Transcript] 时直接调用 [generate]；
 * - 从历史进入时调用 [loadExisting]；
 * - 取消/停止走 [cancel]，它保证状态回到运行前的稳定态，不会停在 [SummaryUiState.Running] 或
 *   [SummaryUiState.Streaming]。
 */
class SummaryViewModel(
    private val summarizer: VideoSummarizer,
    private val summaryRepository: SummaryRepository,
    private val summaryProvider: suspend () -> AiProviderConfig?,
    private val videoRepository: VideoRepository? = null,
    private val transcriptRepository: TranscriptRepository? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow<SummaryUiState>(SummaryUiState.Idle)
    val uiState: StateFlow<SummaryUiState> = _uiState.asStateFlow()

    /** 当前视频标题：顶栏 subtitle 与 Done 页的文章标题都用它（SummaryDoc 不带标题）。 */
    private val _videoTitle = MutableStateFlow("")
    val videoTitle: StateFlow<String> = _videoTitle.asStateFlow()

    /**
     * 本轮模型思考过程（DeepSeek reasoning_content 等），只增不减；正文开始/完成/Done 后仍保留，
     * 供页面折叠查看。绝不写入总结文档、复制全文或数据库。
     */
    private val _streamingReasoning = MutableStateFlow("")
    val streamingReasoning: StateFlow<String> = _streamingReasoning.asStateFlow()

    /** 当前视频/分 P 的转写稿；供完成态「查看转写稿 / 导出 TXT·DOCX」使用。 */
    private val _transcript = MutableStateFlow<Transcript?>(null)
    val transcript: StateFlow<Transcript?> = _transcript.asStateFlow()

    /** 最近一次生成请求的输入；用于 tmux 结束后的取消恢复，以及 regenerate/retry 复用。 */
    private data class SummaryInput(
        val video: VideoInfo,
        val partIds: List<Long>,
        val transcript: Transcript,
    )

    /** 正在跑的生成任务。任何新请求/取消都要先取消它，避免旧事件串台。 */
    private var job: Job? = null

    /** 最近一次成功或即将执行的输入，用于 regenerate / retry，避免重传整份转写。 */
    private var lastInput: SummaryInput? = null

    /** 当前上下文（由 generate/loadExisting 记录），用于无缓存输入时按 bvid 从本地补齐。 */
    private var currentBvid: String? = null
    private var currentPartId: Long = 0L

    /**
     * 请求代数：每次新请求、取消、重新加载都自增。
     * 异步读取（本地仓库 / 配置）恢复后先比对代数，过期结果直接丢弃——
     * 否则「先 loadExisting 后立刻点生成」时，晚到的旧总结会把新生成的状态覆盖掉。
     */
    private var requestToken: Long = 0L

    /** 取消生成时要回到的稳定状态：通常是 Idle；从 Done 重新生成时回到旧 Done 文档。 */
    private var stateBeforeRun: SummaryUiState = SummaryUiState.Idle

    /**
     * 用调用方已准备好的视频、分 P 与转写生成总结。
     *
     * 会先记住这次输入（供 [regenerate]/[retry] 复用），并取消上一次仍在跑的任务。
     * 若当前没有可用模型配置，会进入 [SummaryUiState.Failed]（不抛异常）。
     */
    fun generate(video: VideoInfo, partIds: List<Long>, transcript: Transcript) {
        cancelRunningForReplacement()
        val input = SummaryInput(
            video = video,
            partIds = partIds.ifEmpty { listOf(transcript.partId) },
            transcript = transcript,
        )
        currentBvid = video.bvid.ifBlank { transcript.videoId }
        currentPartId = transcript.partId
        _videoTitle.value = video.title
        _transcript.value = transcript
        lastInput = input
        start(input)
    }

    /**
     * 加载某个视频已保存的总结。
     *
     * 有已存总结 → [SummaryUiState.Done]；没有 → [SummaryUiState.Idle]（让用户点「生成总结」）。
     * 若注入了 `videoRepository`/`transcriptRepository`，会顺带缓存视频与转写，
     * 这样 Idle 状态下点「生成」或 Done 后点「重新生成」无需调用方再传一次输入。
     */
    fun loadExisting(bvid: String, partId: Long) {
        if (bvid.isBlank()) return
        cancelRunningForReplacement()
        job?.cancel()
        job = null
        val token = ++requestToken
        currentBvid = bvid
        currentPartId = partId
        lastInput = null
        _videoTitle.value = ""
        _transcript.value = null
        _streamingReasoning.value = ""
        _uiState.value = SummaryUiState.Idle

        viewModelScope.launch {
            val video = safeCall("读取视频信息失败") { videoRepository?.getVideo(bvid) }
            if (token != requestToken) return@launch
            if (video != null) _videoTitle.value = video.title

            val resolvedPartId = if (partId > 0L) partId else video?.parts?.firstOrNull()?.cid ?: 0L
            val transcript = safeCall("读取转写失败") {
                if (resolvedPartId > 0L) transcriptRepository?.getTranscript(bvid, resolvedPartId) else null
            }
            if (token != requestToken) return@launch
            // 只要读到了转写就先交给完成态页面（即使视频信息缺失，也能查看/导出转写稿）。
            if (transcript != null) _transcript.value = transcript
            if (video != null && transcript != null) {
                currentPartId = transcript.partId
                lastInput = SummaryInput(
                    video = video,
                    partIds = listOf(transcript.partId),
                    transcript = transcript,
                )
            }

            val existing = safeCall("读取已存总结失败") { summaryRepository.getSummary(bvid) }
            if (token != requestToken) return@launch
            // 没有已存总结时保持 Idle；读取失败也退回 Idle，用户点「生成总结」会重新走生成并给出明确错误，
            // 比在这里展示一个「读取失败」页更不容易卡住用户（本地库读失败极罕见）。
            _uiState.value = if (existing != null) SummaryUiState.Done(existing) else SummaryUiState.Idle
        }
    }

    /** 失败后重试：复用上一次输入（或按 bvid 从本地补齐）重新生成。 */
    fun retry() {
        startFromCache()
    }

    /**
     * 重新生成：语义与 [retry] 相同——用当前上下文重新跑一次生成。
     * 之所以单独保留：UI 的「重新生成」确认弹窗与「重试」是两个入口，行为一致但命名各自贴合场景。
     */
    fun regenerate() {
        startFromCache()
    }

    /**
     * 取消正在进行的生成。
     *
     * 这里做三件事：让当前任务失效（代数值自增）、真的取消协程 Job、把状态切回运行前的稳定状态。
     * 只做 `job.cancel()` 而不切状态是不够的：取消是协作式的，若引擎正阻塞在网络调用上，
     * Flow 收集要过一会儿才会抛 CancellationException，期间 UI 会一直停在 Running/Streaming。
     */
    fun cancel() {
        val current = _uiState.value
        if (current !is SummaryUiState.Running && current !is SummaryUiState.Streaming) return
        SummaryTaskHooks.cancelled(currentBvid.orEmpty(), _videoTitle.value)
        requestToken++
        job?.cancel()
        job = null
        _uiState.value = stateBeforeRun
    }

    // ---- 内部实现 ----

    /**
     * 替换/取消正在进行的任务时，先移除旧视频对应的前台进度通知。
     * 之所以不区分成功结束：监听器收到 [SummaryTaskHooks.cancelled] 只会做
     * 「按 bvid 移除任务」，已经结束的任务重复移除是安全的空操作。
     */
    private fun cancelRunningForReplacement() {
        val active = _uiState.value
        if (active is SummaryUiState.Running || active is SummaryUiState.Streaming) {
            SummaryTaskHooks.cancelled(currentBvid.orEmpty(), _videoTitle.value)
        }
    }

    override fun onCleared() {
        cancelRunningForReplacement()
        super.onCleared()
    }

    private fun start(input: SummaryInput) {
        cancelRunningForReplacement()
        job?.cancel()
        val token = ++requestToken
        stateBeforeRun = stableStateBeforeRun()
        _streamingReasoning.value = ""
        _uiState.value = SummaryUiState.Running(SummaryStage.ESTIMATING_TOKENS, 0f)
        val launched = viewModelScope.launch {
            collectGeneration(input, token)
        }
        job = launched
    }

    /**
     * 没有缓存输入时（例如只在 `loadExisting` 后点了「生成总结」）：按 bvid 从本地仓库补齐
     * video/transcript 再生成。仓库不可用或转写缺失时给出不可重试的明确错误，不伪造进度。
     */
    private fun startFromCache() {
        val cached = lastInput
        if (cached != null) {
            start(cached)
            return
        }
        val bvid = currentBvid
        if (bvid.isNullOrBlank()) {
            _uiState.value = SummaryUiState.Failed(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "缺少视频信息，无法生成总结，请返回后重试",
                    detail = "missing_video",
                    retryable = false,
                )
            )
            return
        }
        job?.cancel()
        cancelRunningForReplacement()
        val token = ++requestToken
        stateBeforeRun = stableStateBeforeRun()
        _streamingReasoning.value = ""
        _uiState.value = SummaryUiState.Running(SummaryStage.ESTIMATING_TOKENS, 0f)
        val launched = viewModelScope.launch {
            val video = safeCall("读取视频信息失败") { videoRepository?.getVideo(bvid) }
            if (token != requestToken) return@launch
            val resolvedPartId = if (currentPartId > 0L) currentPartId else video?.parts?.firstOrNull()?.cid ?: 0L
            val transcript = safeCall("读取转写失败") {
                if (resolvedPartId > 0L) transcriptRepository?.getTranscript(bvid, resolvedPartId) else null
            }
            if (token != requestToken) return@launch
            if (video == null || transcript == null) {
                _uiState.value = SummaryUiState.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "还没有可用的视频转写，请先完成转写后再生成总结",
                        detail = "missing_transcript",
                        // 可重试：转写完成后再点重试，startFromCache 会重新从仓库读取。
                        retryable = true,
                    )
                )
                return@launch
            }
            val input = SummaryInput(
                video = video,
                partIds = listOf(transcript.partId),
                transcript = transcript,
            )
            lastInput = input
            _videoTitle.value = video.title
            _transcript.value = transcript
            collectGeneration(input, token)
        }
        job = launched
    }

    /**
     * 真正收集 `summarizer.summarize(...)` 的事件流并更新状态。
     *
     * 关键规则：
     * - 收到第一个 `Delta` 之后不再把 `Stage` 事件切回 Running：引擎在最终正文流完后
     *   还会补发 `Stage(FINALIZING/1f)` 再发 `Done`，若照单全收，界面会在 Done 前闪几帧进度条。
     * - 最终状态一律以 `Done(doc)` 为准，不拿累加的 Delta 去覆盖 `doc.content`。
     * - `Done` 时 best-effort 落库；落库失败只记日志，不把已经生成好的总结变成错误页。
     * - 流意外结束（既没 Done 也没 Failed）时切到 Failed，避免卡在 Running/Streaming。
     */
    private suspend fun collectGeneration(input: SummaryInput, token: Long) {
        val config = safeCall("读取总结模型配置失败") { summaryProvider() }
        if (token != requestToken) return
        if (config == null) {
            SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, "no_provider")
            _uiState.value = SummaryUiState.Failed(
                AppError(
                    code = ErrorCode.PROVIDER_UNSUPPORTED,
                    message = "还没有配置可用的 AI 模型，请先到「模型」页添加并设为默认",
                    detail = "no_provider",
                    // 可重试：用户去「模型」页配好默认模型后回到本页点重试即可，不必退出重进。
                    retryable = true,
                )
            )
            return
        }
        val disabled = config.disabledReason
        if (disabled != null) {
            SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, "provider_disabled")
            _uiState.value = SummaryUiState.Failed(
                AppError(
                    code = ErrorCode.PROVIDER_UNSUPPORTED,
                    message = "当前模型不可用：" + disabled,
                    detail = "provider_disabled",
                    retryable = true,
                )
            )
            return
        }

        val buffer = StringBuilder()
        val reasoningBuffer = StringBuilder()
        var sawDelta = false
        var streamingReported = false
        SummaryTaskHooks.progress(input.video.bvid, input.video.title, "准备总结", 0f)
        try {
            summarizer.summarize(input.video, input.partIds, input.transcript, config).collect { event ->
                // 取消后仍在路上的事件一律丢弃：取消是正常路径，不能让它把状态再写回 Streaming。
                currentCoroutineContext().ensureActive()
                if (token != requestToken) return@collect
                when (event) {
                    is SummaryEvent.Stage -> {
                        if (token == requestToken) {
                            SummaryTaskHooks.progress(
                                input.video.bvid,
                                input.video.title,
                                summaryStageLabel(event.stage),
                                event.fraction.coerceIn(0f, 1f),
                            )
                        }
                        if (!sawDelta && _uiState.value !is SummaryUiState.Done) {
                            _uiState.value = SummaryUiState.Running(
                                stage = event.stage,
                                fraction = event.fraction.coerceIn(0f, 1f),
                            )
                        }
                    }

                    is SummaryEvent.Delta -> {
                        if (event.text.isNotEmpty()) {
                            buffer.append(event.text)
                            sawDelta = true
                            if (!streamingReported) {
                                streamingReported = true
                                if (token == requestToken) {
                                    SummaryTaskHooks.progress(input.video.bvid, input.video.title, "生成正文", null)
                                }
                            }
                            _uiState.value = SummaryUiState.Streaming(buffer.toString())
                        }
                    }

                    is SummaryEvent.Reasoning -> {
                        if (event.text.isNotEmpty()) {
                            reasoningBuffer.append(event.text)
                            _streamingReasoning.value = reasoningBuffer.toString()
                            SummaryTaskHooks.progress(input.video.bvid, input.video.title, "正在思考", null)
                        }
                    }

                    is SummaryEvent.Done -> {
                        if (event.doc.content.isBlank()) {
                            if (token == requestToken) {
                                SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, "empty_summary")
                            }
                            _uiState.value = SummaryUiState.Failed(
                                AppError(
                                    code = ErrorCode.UNKNOWN,
                                    message = if (reasoningBuffer.isNotEmpty()) {
                                        "模型只返回了思考过程，没有最终回答，请重试或关闭深度思考"
                                    } else {
                                        "模型没有返回总结内容，请重新生成"
                                    },
                                    detail = if (reasoningBuffer.isNotEmpty()) "reasoning_only" else "empty_summary",
                                    retryable = true,
                                )
                            )
                        } else {
                            if (token == requestToken) {
                                SummaryTaskHooks.finished(input.video.bvid, input.video.title, true, "总结已完成")
                            }
                            _uiState.value = SummaryUiState.Done(event.doc)
                            persistSummary(event.doc, token)
                        }
                    }

                    is SummaryEvent.Failed -> {
                        if (token == requestToken) {
                            SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, event.error.message)
                        }
                        _uiState.value = SummaryUiState.Failed(event.error)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppException) {
            if (token == requestToken) {
                SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, e.error.message)
                _uiState.value = SummaryUiState.Failed(e.error)
            }
        } catch (e: Exception) {
            if (token == requestToken) {
                AppLogger.w(TAG, "生成总结异常：" + e::class.java.simpleName)
                SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, "summary_exception")
                _uiState.value = SummaryUiState.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "生成总结失败，请重试",
                        detail = "summary_exception: " + e::class.java.simpleName + ": " + (e.message ?: ""),
                        retryable = true,
                        cause = e,
                    )
                )
            }
        }

        // 流结束时若还没到终态（引擎契约保证会发 Done 或 Failed；这里只是兜底，防止界面一直转圈）。
        if (token == requestToken) {
            val current = _uiState.value
            if (current is SummaryUiState.Running || current is SummaryUiState.Streaming) {
                SummaryTaskHooks.finished(input.video.bvid, input.video.title, false, "stream_ended_without_terminal_event")
                _uiState.value = SummaryUiState.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "总结生成意外中断，请重试",
                        detail = "stream_ended_without_terminal_event",
                        retryable = true,
                    )
                )
            }
        }
    }

    /**
     * 把最终文档写入 [SummaryRepository]。`saveSummary` 返回 AppResult，直接 `when` 分支处理，
     * 不再套 `appRunCatching`（否则会得到 `AppResult<AppResult<Unit>>`）。
     * 仓库实现层可能抛出裸异常，这里只兜异常并确保取消不被吞。
     */
    private suspend fun persistSummary(doc: SummaryDoc, token: Long) {
        val result: AppResult<Unit> = try {
            summaryRepository.saveSummary(doc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.DB_WRITE_FAILED,
                    message = "保存总结失败，请重试",
                    detail = "save_summary_exception: " + e::class.java.simpleName,
                    retryable = true,
                    cause = e,
                )
            )
        }
        if (result is AppResult.Failure && token == requestToken) {
            AppLogger.w(TAG, "总结落库失败（界面仍展示本次结果）：" + result.error.logLine())
        }
    }

    /** 把当前状态折算成「运行前/取消后」应回到的稳定状态：只有旧总结值得保留。 */
    private fun stableStateBeforeRun(): SummaryUiState =
        when (val current = _uiState.value) {
            is SummaryUiState.Done -> current
            else -> SummaryUiState.Idle
        }

    /**
     * 包装本地仓库/配置读取：异常降级为 null 并记日志（只有类名，不打印可能含敏感信息的 message），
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
        const val TAG = "SummaryViewModel"
    }
}

/**
 * 手写 Factory（与 `TranscriptViewModelFactory`/`DownloadViewModelFactory` 一致，本工程不引 Hilt）。
 * 所有参数顺序与 [SummaryViewModel] 构造一致，`:app` 装配时原样传入即可。
 */
class SummaryViewModelFactory(
    private val summarizer: VideoSummarizer,
    private val summaryRepository: SummaryRepository,
    private val summaryProvider: suspend () -> AiProviderConfig?,
    private val videoRepository: VideoRepository? = null,
    private val transcriptRepository: TranscriptRepository? = null,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SummaryViewModel::class.java)) {
            "SummaryViewModelFactory 不能创建 " + modelClass.name
        }
        return SummaryViewModel(
            summarizer = summarizer,
            summaryRepository = summaryRepository,
            summaryProvider = summaryProvider,
            videoRepository = videoRepository,
            transcriptRepository = transcriptRepository,
        ) as T
    }
}

/** 总结阶段的中文标签，用于前台服务通知与进度展示。 */
internal fun summaryStageLabel(stage: SummaryStage): String = when (stage) {
    SummaryStage.ESTIMATING_TOKENS -> "估算长度"
    SummaryStage.CHUNK_SUMMARIZING -> "分段总结"
    SummaryStage.REDUCING -> "合并结果"
    SummaryStage.FINALIZING -> "生成正文"
}
