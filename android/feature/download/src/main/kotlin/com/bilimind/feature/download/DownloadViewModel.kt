package com.bilimind.feature.download

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 列表里一行的展示模型。
 *
 * 为什么不直接把 [DownloadTaskView] 丢给 UI：
 * 1. 速度与剩余时间是**派生量**，需要两次采样对比才能算，属于 ViewModel 的职责；
 * 2. 文案（"下载中"、"1.2 MB/s"）与状态枚举的映射必须集中在一处，
 *    否则每个 Composable 都要写一遍 when，改文案时会漏改。
 */
data class DownloadRowUi(
    val taskId: String,
    val title: String,
    val state: DownloadState,
    /** 状态徽标文案，已按 [DownloadState] 的**真实枚举**映射。 */
    val stateLabel: String,
    /** 0f..1f，直接来自 [DownloadTaskView.progress]。 */
    val progress: Float,
    val percentText: String,
    /** "12.3 MB / 48.0 MB"。 */
    val bytesText: String,
    /** 算不出速度时为 null，UI 不显示该行——宁可不显示，也不显示 0 B/s。 */
    val speedText: String?,
    /** 算不出剩余时间时为 null（下载刚开始、总量未知、已暂停都算算不出）。 */
    val etaText: String?,
    val errorText: String?,
    /** "12/40 块"；不支持断点续传时附带说明。 */
    val detailText: String,
    val targetPath: String,
    /**
     * 已下载字节数（真实字段）。
     *
     * 阶段指示需要它来区分「排队时就暂停（还没下过任何字节）」和「下载中途暂停」；
     * 现有字段里 progress 虽然也能近似判断，但那是浮点比值，保留原始字节更直观、可测。
     */
    val downloadedBytes: Long = 0L,
    /** 已完成块数，来自 [DownloadTaskView.chunkCompleted]。 */
    val chunkCompleted: Int = 0,
    /** 总块数，来自 [DownloadTaskView.chunkTotal]；入队时已按 chunkCount 建好分块行，因此排队阶段也可靠。 */
    val chunkTotal: Int = 0,
    /** 配置的并发数，来自 [DownloadTaskView.concurrency]。 */
    val concurrency: Int = 0,
    /** Range 探测是否支持分块续传，来自 [DownloadTaskView.rangeSupported]。 */
    val rangeSupported: Boolean = false,
) {
    /**
     * 下载模式文案。放在数据类上而不是 Composable 里，是为了让「分块并发 / 普通流式 / 待探测」
     * 的判定只有一个来源，并被纯函数单测覆盖。
     */
    internal val modeLabel: String
        get() = downloadModeLabel(state, rangeSupported, chunkTotal, concurrency)

    /** 「模式 · 分块进度 · 断点续传说明」一行；分块信息为空时不拼多余的「·」。 */
    internal val modeText: String
        get() = if (detailText.isNotBlank()) modeLabel + " · " + detailText else modeLabel

    /** 四步阶段指示的数据，由真实状态与分块字段推导。 */
    internal val stageSteps: List<StageProgress>
        get() = stageStepsFor(state, downloadedBytes, chunkCompleted, chunkTotal)
}

/** 下载页的全部可观察状态。 */
data class DownloadUiState(
    val rows: List<DownloadRowUi> = emptyList(),
    val loading: Boolean = true,
    /** 用户可见的操作失败文案。action 失败必须落到这里，不能只写日志。 */
    val error: String? = null,
    /** 正在执行动作的任务 id，用于禁用按钮防止重复点击。 */
    val busyIds: Set<String> = emptySet(),
) {
    /** 已有数据但一条任务都没有：用于区分"空态"与"加载中"。 */
    val showEmpty: Boolean get() = rows.isEmpty() && !loading
}

/**
 * 下载列表的 ViewModel。
 *
 * 构造参数只有 [DownloadRepository] **接口**——feature 模块不允许依赖 `:data:*` / `:core:database`，
 * 实现由 `:app` 的组合根注入。
 *
 * [clock] 可注入是为了让节流与环境时间无关：单测里可以传入假时钟，
 * 而不是依赖真实时间流逝。
 */
class DownloadViewModel(
    private val repository: DownloadRepository,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadUiState())
    val uiState: StateFlow<DownloadUiState> = _uiState.asStateFlow()

    /** 上一次真正推给 UI 的"结构签名"，用于判断这次更新是不是只有进度变了。 */
    private var lastSignature: List<String> = emptyList()

    /** 上一次真正推给 UI 的时间戳，配合 [PROGRESS_EMIT_INTERVAL_MS] 做节流。 */
    private var lastEmitAtMs: Long = 0L

    /**
     * 每个任务上一次**采样**的字节数与时刻。
     *
     * 注意它与"上次推送"是两回事：即使这次因为节流没推给 UI，
     * 也必须更新采样点，否则速度会按两倍/三倍的时间间隔去算，数值偏小。
     */
    private val samples = HashMap<String, Sample>()

    init {
        observeTasks()
    }

    // --- 观察 -----------------------------------------------------------------

    private fun observeTasks() {
        viewModelScope.launch {
            repository.observeTasks()
                .catch { throwable ->
                    // Flow 上游炸了（数据库损坏等）。这里不能让它静默结束，
                    // 否则页面会永远停在 loading 圈上。
                    AppLogger.e(TAG, "观察下载任务失败：" + (throwable.message ?: ""))
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        error = "无法读取下载任务，请重启应用后重试",
                    )
                }
                .collect { tasks -> onTasks(tasks) }
        }
    }

    private fun onTasks(tasks: List<DownloadTaskView>) {
        val now = clock()
        val rows = ArrayList<DownloadRowUi>(tasks.size)
        // 签名只包含"一变化就必须立刻重绘"的字段：任务增删、状态跃迁、错误文案。
        // 不包含 downloadedBytes——字节数每几百毫秒都在变，让它参与签名等于放弃节流。
        val signature = ArrayList<String>(tasks.size)

        for (task in tasks) {
            val speed = computeSpeed(task, now)
            rows.add(
                DownloadRowUi(
                    taskId = task.taskId,
                    // 标题为空时给可辨识的占位，避免卡片只剩一片空白。
                    title = task.title.ifBlank { "未命名任务" },
                    state = task.state,
                    stateLabel = stateLabel(task.state),
                    progress = task.progress,
                    percentText = percentOf(task),
                    bytesText = DownloadFormat.bytesPair(task.downloadedBytes, task.totalBytes),
                    speedText = speed?.takeIf { it > 0L }?.let { DownloadFormat.speed(it) },
                    etaText = etaText(task, speed),
                    errorText = task.errorText?.takeIf { it.isNotBlank() },
                    detailText = detailOf(task),
                    targetPath = task.targetPath,
                    downloadedBytes = task.downloadedBytes,
                    chunkCompleted = task.chunkCompleted,
                    chunkTotal = task.chunkTotal,
                    concurrency = task.concurrency,
                    rangeSupported = task.rangeSupported,
                )
            )
            signature.add(task.taskId + "|" + task.state.name + "|" + (task.errorText ?: ""))
        }

        // 结构变了就立刻推；只有进度变了就按固定间隔推。
        val structuralChanged = signature != lastSignature
        val intervalPassed = now - lastEmitAtMs >= PROGRESS_EMIT_INTERVAL_MS
        if (!structuralChanged && !intervalPassed) return

        lastSignature = signature
        lastEmitAtMs = now
        _uiState.value = _uiState.value.copy(rows = rows, loading = false)
    }

    /**
     * 计算速度。只有**两次采样都处于 DOWNLOADING** 且间隔够长时才给值。
     *
     * 为什么这么严格：暂停→继续、合并、刚入队这些时刻字节数不变或跃变，
     * 按此算出的速度要么是 0 要么是天文数字，UI 上显示出来就是纯噪音。
     */
    private fun computeSpeed(task: DownloadTaskView, now: Long): Long? {
        val prev = samples[task.taskId]
        samples[task.taskId] = Sample(task.downloadedBytes, now, task.state)
        if (prev == null) return null
        if (prev.state != DownloadState.DOWNLOADING || task.state != DownloadState.DOWNLOADING) return null
        val dtMs = now - prev.atMs
        if (dtMs < MIN_SAMPLE_INTERVAL_MS) return null
        val dBytes = task.downloadedBytes - prev.bytes
        if (dBytes <= 0L) return null
        return dBytes * 1000L / dtMs
    }

    /**
     * 剩余时间。算不出就返回 null，**不返回"0 秒"**——那会让用户以为马上就完成。
     * 只有"还在下载 + 有速度 + 总量已知且未下完"三者同时成立才给值。
     */
    private fun etaText(task: DownloadTaskView, speed: Long?): String? {
        if (task.state != DownloadState.DOWNLOADING) return null
        if (speed == null || speed <= 0L) return null
        if (task.totalBytes <= 0L) return null
        val remain = task.totalBytes - task.downloadedBytes
        if (remain <= 0L) return null
        return "约 " + DownloadFormat.shortDuration(remain * 1000L / speed)
    }

    // --- 用户动作 -------------------------------------------------------------

    /** 暂停。仅 WAITING / DOWNLOADING 可暂停，非法跃迁由仓库拒绝并把原因透传到 [DownloadUiState.error]。 */
    fun pause(taskId: String) = runAction(taskId) { repository.pause(taskId) }

    /**
     * 继续。
     *
     * **重试也走它**：契约里 `resume` 允许从 PAUSED / FAILED / WAITING 进入 DOWNLOADING，
     * 且会清空 `errorText`。仓库没有独立的 retry 方法，UI 上"重试"就是 resume。
     */
    fun resume(taskId: String) = runAction(taskId) { repository.resume(taskId) }

    /** 重试失败任务。语义等同 [resume]，保留独立入口是为了 UI 文案与意图对应。 */
    fun retry(taskId: String) = runAction(taskId) { repository.resume(taskId) }

    /**
     * 取消。
     *
     * 逐步核实过的语义：`DownloadRepositoryImpl.cancel` 在一个事务里删掉任务行与全部块行，
     * 即**物理删除**。因此这里没有单独调用仓库的"删除"。
     */
    fun cancel(taskId: String) = runAction(taskId) { repository.cancel(taskId) }

    /**
     * 删除任务。
     *
     * 契约（`Repositories.kt`）里 `DownloadRepository` 只有 observeTasks / observeTask /
     * enqueue / pause / resume / cancel / restorePending 七个方法，**没有 delete**；
     * 而 cancel 的实现就是删行。所以"删除"复用 cancel——
     * 这不是偷懒，是不去发明一个契约里不存在的写入口。
     *
     * 注意：数据库删不掉磁盘上的临时分块文件，文件清理属于 `:data:download` 引擎的职责。
     */
    fun delete(taskId: String) = runAction(taskId) { repository.cancel(taskId) }

    /**
     * 恢复上次未完成的任务（把 DOWNLOADING / MERGING 退回 PAUSED）。
     *
     * 这个方法**不应该由本页面自动调用**：它属于应用启动流程（`restorePending` 的设计意图是
     * "应用刚启动、引擎还没跑，先把状态改成与事实一致的 PAUSED"）。页面每次进入都调一次，
     * 会把用户刚点的"继续"又打回暂停。由 `:app` 在启动时调用一次。
     */
    fun restorePending() {
        viewModelScope.launch {
            // 不能写 `appRunCatching { repository.restorePending() }`：restorePending()
            // 自己就返回 AppResult<Int>，再套一层会得到 AppResult<AppResult<Int>>，
            // `result.data` 变成一个 AppResult 而不是 Int，比较大小自然编译不过。
            // 仓库已经守约返回 AppResult，这里直接 when 分支即可；
            // 额外的 catch 只兜「仓库违约抛裸异常」这一种情况。
            try {
                when (val result = repository.restorePending()) {
                    is AppResult.Success -> {
                        if (result.data > 0) {
                            AppLogger.i(TAG, "已恢复未完成任务数=" + result.data)
                        }
                    }
                    is AppResult.Failure -> publish(result.error.message, result.error.logLine())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppException) {
                publish(e.error.message, e.error.logLine())
            } catch (e: Throwable) {
                AppLogger.e(TAG, "恢复未完成任务抛异常：" + (e::class.java.simpleName), e)
                publish("恢复未完成任务失败", "throwable=" + e::class.java.simpleName)
            }
        }
    }

    /** 用户关掉错误横幅。 */
    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /**
     * 统一动作执行器。
     *
     * 三层保证：
     * 1. 执行期间把 taskId 放进 [DownloadUiState.busyIds]，按钮禁用，避免连点重复提交；
     * 2. 失败时把**用户文案**写进 uiState（不只是打日志）——需求明确要求"失败要能在 UI 显示出来"；
     * 3. 异常也被转换成 Failure：仓库约定不抛裸异常，但这里不能假设它永远守约。
     */
    private fun runAction(taskId: String, block: suspend () -> AppResult<Unit>) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(busyIds = _uiState.value.busyIds + taskId)
            try {
                when (val outcome = block()) {
                    is AppResult.Success -> _uiState.value = _uiState.value.copy(error = null)
                    is AppResult.Failure -> publish(outcome.error.message, outcome.error.logLine())
                }
            } catch (e: CancellationException) {
                // 协程被取消（用户离开页面）不是"操作失败"，必须原样抛出，
                // 否则会污染错误提示，也会破坏结构化并发。
                throw e
            } catch (e: AppException) {
                publish(e.error.message, e.error.logLine())
            } catch (e: Throwable) {
                // 仓库约定不抛裸异常，但这里不假设它永远守约：任何异常都要变成用户可见的提示。
                AppLogger.e(TAG, "下载操作抛异常：" + (e::class.java.simpleName), e)
                publish("操作失败，请稍后再试", "throwable=" + e::class.java.simpleName)
            } finally {
                // finally 而不是成功分支：动作失败或抛异常时也必须解锁按钮，
                // 否则那个任务的按钮会永久禁用。
                _uiState.value = _uiState.value.copy(busyIds = _uiState.value.busyIds - taskId)
            }
        }
    }

    private fun publish(userMessage: String, logLine: String) {
        AppLogger.w(TAG, "下载操作失败：" + logLine)
        _uiState.value = _uiState.value.copy(
            error = userMessage.ifBlank { "操作没有完成，请重试" },
        )
    }

    private data class Sample(val bytes: Long, val atMs: Long, val state: DownloadState)

    private companion object {
        const val TAG = "DownloadViewModel"

        /**
         * 进度推送间隔（毫秒）。
         *
         * 任务观察者会在每个分块写入后触发，一秒内可能十几次；如果每次 copy 一次 state，
         * Compose 会把整张列表重组十几次。300ms 一次（≈3fps）对"进度条在动"的观感已经足够，
         * 又不会让主线程被重组淹没。
         */
        const val PROGRESS_EMIT_INTERVAL_MS = 300L

        /** 计算速度所需的最小采样间隔，低于它就认为样本噪声太大，不给速度。 */
        const val MIN_SAMPLE_INTERVAL_MS = 200L
    }
}

/**
 * 手写的 Factory。
 *
 * 不用 `viewModelFactory { initializer { ... } }` 那一套 DSL：本工程手写依赖装配，
 * 一个显式 Factory 类让"这个 ViewModel 需要什么"一眼可见，且不引入额外 API 依赖。
 */
class DownloadViewModelFactory(
    private val repository: DownloadRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(DownloadViewModel::class.java)) {
            "DownloadViewModelFactory 不能创建 " + modelClass.name
        }
        return DownloadViewModel(repository) as T
    }
}

// --- 展示层格式化（模块内私有）---------------------------------------------------
//
// 放在本文件而不是单独文件：只有本模块用，且与 ViewModel 的文案一一对应。
// 注意不能复用 `:feature:transcript` 的 TimestampFormatter——feature 模块之间不互相依赖。

internal object DownloadFormat {

    private const val KB = 1024.0
    private const val MB = 1024.0 * 1024.0
    private const val GB = 1024.0 * 1024.0 * 1024.0

    /** "12.3 MB" / "1.02 GB" / "512 KB"。总量为 0 时显示"未知"。 */
    fun bytes(value: Long): String {
        if (value <= 0L) return "0 B"
        val d = value.toDouble()
        return when {
            d >= GB -> trim(d / GB, 2) + " GB"
            d >= MB -> trim(d / MB, 1) + " MB"
            d >= KB -> trim(d / KB, 0) + " KB"
            else -> value.toString() + " B"
        }
    }

    /** "已下载 / 总量"。总量未知时只显示已下载，不编造分母。 */
    fun bytesPair(downloaded: Long, total: Long): String =
        if (total > 0L) bytes(downloaded) + " / " + bytes(total) else bytes(downloaded) + " / 未知"

    /** "1.2 MB/s"。 */
    fun speed(bytesPerSec: Long): String = bytes(bytesPerSec) + "/s"

    /**
     * 时长的人类可读形式，供"剩余时间"用。
     *
     * 规则固定下来便于阅读：>=1h 只到"分"；<1h 到"秒"；<1s 说"不到 1 秒"。
     */
    fun shortDuration(ms: Long): String {
        if (ms <= 0L) return "不到 1 秒"
        val totalSec = ms / 1000L
        if (totalSec <= 0L) return "不到 1 秒"
        return if (totalSec >= 3600L) {
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            if (m > 0L) h.toString() + " 小时 " + m + " 分" else h.toString() + " 小时"
        } else if (totalSec >= 60L) {
            val m = totalSec / 60L
            val s = totalSec % 60L
            if (s > 0L) m.toString() + " 分 " + s + " 秒" else m.toString() + " 分"
        } else {
            totalSec.toString() + " 秒"
        }
    }

    /** 固定小数位，避免 0.999999 → "1.0" 之类显示抖动。 */
    private fun trim(value: Double, digits: Int): String {
        if (digits <= 0) return Math.round(value).toString()
        val factor = if (digits == 1) 10.0 else 100.0
        val rounded = Math.round(value * factor) / factor
        return if (Math.abs(rounded - Math.floor(rounded)) < 1e-9) {
            // 整数就不带小数点，减少视觉噪音
            Math.floor(rounded).toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%." + digits + "f", rounded)
        }
    }
}

/** 状态 → 中文徽标文案。写成一个函数而不是散在 UI 里，是为了改文案时只改一处。 */
internal fun stateLabel(state: DownloadState): String = when (state) {
    DownloadState.WAITING -> "排队中"
    DownloadState.DOWNLOADING -> "下载中"
    DownloadState.PAUSED -> "已暂停"
    DownloadState.MERGING -> "合并中"
    DownloadState.COMPLETED -> "已完成"
    DownloadState.FAILED -> "失败"
}

/** 百分比文案，向下取整：99.9% 显示 99% 比显示 100% 更诚实。 */
internal fun percentOf(task: DownloadTaskView): String {
    if (task.totalBytes <= 0L) return "--"
    val p = (task.progress * 100f).toInt().coerceIn(0, 100)
    return p.toString() + "%"
}

/** 卡片底部的小字：分块进度 + 断点续传能力。 */
internal fun detailOf(task: DownloadTaskView): String {
    val base = if (task.chunkTotal > 0) {
        task.chunkCompleted.toString() + "/" + task.chunkTotal + " 块"
    } else {
        ""
    }
    val rangeNote = if (task.rangeSupported) "" else "不支持断点续传"
    return when {
        base.isEmpty() -> rangeNote
        rangeNote.isEmpty() -> base
        else -> base + " · " + rangeNote
    }
}
