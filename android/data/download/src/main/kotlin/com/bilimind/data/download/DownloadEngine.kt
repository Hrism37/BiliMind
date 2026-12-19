package com.bilimind.data.download

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.result.AppResult
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 下载引擎：把「一次性描述」[DownloadSpec] 变成「后台跑起来的任务」。
 *
 * 它只做四件事，其余全部委托给本模块已有的分工——
 * [RangeProbe] 探测能力、[ChunkPlanner] 切块、[ChunkedDownloader] 真正搬字节、
 * [DownloadRepository] 落库。引擎自己**不碰 socket、不写字节**，只负责调度与生命周期，
 * 这样每一层都能单独测。
 *
 * ## 为什么要有这一层
 *
 * `ChunkedDownloader` 是 `internal class`：它被设计成「一次下载会话」，无状态、可被多个任务共享，
 * 但外部（`:app`）拿不到它，也没有任何东西负责「谁在跑、跑到哪一步、失败要不要落库」。
 * 下载功能因此等于不可用。引擎补的就是这个缺口。
 *
 * ## 任务级并发为什么限在 2
 *
 * 两层并发是相乘的：**任务数 × [DownloadSpec.concurrency]**。
 * 单任务默认 `concurrency = 4`（见 `docs/01-技术实施方案.md` 3.2），
 * 任务级并发上限由会话/偏好设置（最高 32），每个任务各自受限。
 *
 * - B站音频 CDN 对单 IP 的并发连接有风控，超过 10 条左右容易出现 403 / 限速，
 *   而 403 在下载里的语义是「直链失效」，会把本来正常的任务打成失败（详见 [HttpRangeSource]）。
 * - 手机上 2 个任务并行已经能吃满绝大多数宽带了，再多只是把每个任务的平均速度切得更碎，
 *   总完成时间几乎不变，但「第一个任务下完」的时间明显变晚。
 *
 * 所以任务级用 2（[DEFAULT_MAX_CONCURRENT_TASKS]），并且**排队中的任务保持 `WAITING` 状态**，
 * UI 上就是「排队中」，用户能看懂为什么它还没动。
 *
 * ## 状态机由谁驱动
 *
 * | 时刻 | 状态 | 是否节流 |
 * |---|---|---|
 * | `enqueue()` 落库 | `WAITING` | — （仓库写） |
 * | Range 探测通过 | `DOWNLOADING` | **立刻** |
 * | 搬字节过程中的进度 | — | 每 200ms 或每 1%，节流在 [ChunkedDownloader] 内部 |
 * | 全部块写完 | `MERGING` → `COMPLETED` | **立刻** |
 * | 用户暂停 / 中断 / 资源变化 | `PAUSED` / `FAILED` | **立刻** |
 *
 * 状态变更一律立刻落库：它们次数极少（每个任务个位数），而且是 UI 唯一能感知「发生了什么」的信号；
 * 只有**进度**字节数需要节流，因为它是每 64 KiB 一次的高频写入。
 *
 * ## 断点续传的入口
 *
 * [restorePending] 只调用 [DownloadRepository.restorePending]（把库里残留的 `DOWNLOADING` / `MERGING`
 * 退回 `PAUSED`），**不自动续传**：用户可能正在用流量、也可能只是打开应用看一眼，
 * 开机就偷偷跑满带宽不是这个应用的默认行为。要不要自动续由调用方按 `wifiOnlyDownload` 等偏好决定。
 */
class DownloadEngine(
    /** 进度 / 状态 / Range 能力的唯一落盘点。任何一个写入返回 Failure 都意味着任务行没了，引擎必须停手。 */
    private val tasks: DownloadRepository,
    private val dispatchers: AppDispatchers,
    /**
     * 引擎协程的宿主作用域。
     *
     * 用 `SupervisorJob`：一个任务的失败不能连坐其它任务 —— 普通 `Job` 的子协程失败会取消整个作用域，
     * 表现会是「一个任务 403，所有在下的任务全停」，这是最难查的一类 bug。
     * 每个任务内部还有自己的 try/catch，两层保护。
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.io),
    /**
     * HTTP 客户端。抽成参数是为了让本模块的单测能塞假实现（见 [DownloadHttpClient] 的 KDoc），
     * 默认值复用全局的 `HttpClientFactory.download`。
     */
    private val httpClient: DownloadHttpClient = OkHttpDownloadClient(),
    /**
     * 直链过期（401/403）时的刷新回调：入参是 taskId，应返回该任务**新的**播放地址。
     *
     * 为什么让调用方注入而不是引擎自己拼 playurl 请求：取直链需要登录态（Cookie）、
     * 需要知道 bvid/cid、还要走接口层的限流，那些都是 `:data:parser` / `:network` 的职责。
     * 引擎只负责「拿到新地址后按已下载偏移继续」，不越界碰鉴权。
     *
     * 默认实现返回一个明确的 Failure，而不是静默忽略：没配回调时用户应该看到
     * 「直链已过期，请重新添加下载任务」，而不是一个被包装成「网络错误」的 403。
     */
    private val refreshUrl: suspend (taskId: String) -> AppResult<String> = { taskId ->
        AppResult.Failure(
            AppError(
                code = ErrorCode.NO_PERMISSION,
                message = "下载直链已过期，请重新添加这个下载任务",
                detail = "no_refresher taskId=$taskId",
                retryable = false,
            )
        )
    },
    /**
     * 剩余可用空间（字节）。入参是**目标文件的完整路径**。
     *
     * 为什么带参数而不是 `() -> Long`：下载目录可能落在不同卷上
     * （应用私有目录在 `/data`，用户可见的音频在 `/sdcard`），两处的剩余空间不是一回事，
     * 用全局常量查容量会在「内部存储还够、外置卡已满」时给出错误结论。
     *
     * 默认实现用 `java.io.File.usableSpace` 而不是 `android.os.StatFs`：后者需要
     * Context 或路径构造，而 `usableSpace` 本身就是同一份 `statvfs` 结果，还不用引 Context。
     * 返回负数表示「查不出来」，此时引擎**不拦**（见 [ensureStorageAvailable]）。
     */
    private val freeBytes: (targetPath: String) -> Long = ::usableSpaceFor,
    /** 同时进行的**任务**数上限，见类注释里的相乘关系。 */
    private val maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_TASKS,
) {

    /** 任务级信号量。排队中的任务停在 [enqueue] 里等许可，不占连接。 */
    private val taskSlots: Semaphore = Semaphore(maxConcurrentTasks.coerceAtLeast(1))

    /** 活跃任务表：taskId → 协程。**只**在协程体内移除，保证「表里有 = 协程还活着」。 */
    private val activeJobs: ConcurrentHashMap<String, Job> = ConcurrentHashMap()

    /**
     * 暂停 / 中止信号表。与 [activeJobs] 分开维护而不是合成一个数据类：
     * `pause()` / `cancel()` 需要在**协程还没跑起来**（正等信号量）时就能拿到 token，
     * 那时 Job 已存在但语义上是「排队中」，两者生命周期起点不同。
     */
    private val pauseTokens: ConcurrentHashMap<String, PauseToken> = ConcurrentHashMap()

    /**
     * 本进程内的任务描述缓存。
     *
     * 为什么还需要缓存：`DownloadRepository.observeTask()` 返回的
     * [com.bilimind.core.common.model.DownloadTaskView] 不含 `url` / `headers` / `chunkCount`，
     * 搬字节必须用完整 [DownloadSpec]。同进程内入队/恢复时顺手缓存可免去重复查库；
     * **跨进程重启后缓存为空**，[resume] 会回落到 [DownloadRepository.loadSpec]，
     * 从库里读回入队时持久化的描述（`url` / 脱敏 `headers` / 块数 / 并发 / 归属）。
     *
     * 注意：[DownloadRepository.enqueue] 写库时会对 `headers` 按白名单脱敏（Cookie / Authorization
     * 不落库），所以进程重启后读回的 [DownloadSpec.headers] 可能比入队时少几个头——这是有意的
     * 安全边界，续传仍会带上 Referer / User-Agent 等允许的请求头。
     */
    private val specCache: ConcurrentHashMap<String, DownloadSpec> = ConcurrentHashMap()

    // -----------------------------------------------------------------
    // 对外 API
    // -----------------------------------------------------------------

    /**
     * 建任务并**立刻返回**，真正的下载在 [scope] 里异步跑。
     *
     * 为什么不 await 到下完（甚至不等 Range 探测）：探测本身要发两次网络请求，
     * 让 `enqueue()` 挂在那里会让 UI 的「开始下载」按钮转圈好几秒；
     * 而探测失败、空间不足这类结论通过 [DownloadRepository.observeTask] 的 Flow 回到 UI，
     * 状态会从 `WAITING` 变成 `FAILED` 并带上错误文案。
     *
     * 前置校验（空间不足、文件大小未知）在**落库之前**做：
     * 库里留一条注定失败的任务，用户看到的是「失败」，但他其实什么都没下，
     * 而且要手动删一条垃圾记录。
     */
    suspend fun enqueue(spec: DownloadSpec): AppResult<String> {
        if (activeJobs.containsKey(spec.taskId)) {
            // 幂等：用户连点两次「下载」不该跑两个协程抢同一个 `.part`。
            AppLogger.i(TAG, "任务 ${spec.taskId} 已在下载队列中，忽略重复入队")
            specCache[spec.taskId] = spec
            return AppResult.Success(spec.taskId)
        }
        val spaceError = ensureStorageAvailable(spec)
        if (spaceError != null) {
            AppLogger.w(TAG, "任务 ${spec.taskId} 空间检查未通过：" + spaceError.logLine())
            return AppResult.Failure(spaceError)
        }
        val persisted = tasks.enqueue(spec)
        if (persisted is AppResult.Failure) {
            return persisted
        }
        specCache[spec.taskId] = spec
        launchTask(spec)
        return AppResult.Success(spec.taskId)
    }

    /**
     * 暂停。先落库再发信号，顺序是刻意的：
     *
     * 如果先发信号再落库，而落库失败（比如任务已经 `COMPLETED`），就会得到一个
     * 「下载已停但状态还是下载中」的僵尸任务；反过来先落库，失败时直接返回错误、
     * 不去动正在跑的下载，把「暂停失败」如实告诉用户。
     */
    suspend fun pause(taskId: String): AppResult<Unit> {
        val result = tasks.pause(taskId)
        if (result is AppResult.Failure) {
            AppLogger.w(TAG, "暂停任务 $taskId 失败：" + result.error.logLine())
            return result
        }
        // token 可能不存在（任务还没被本进程跑起来），那就只改状态，无需停协程。
        pauseTokens[taskId]?.pause()
        return AppResult.Success(Unit)
    }

    /**
     * 继续下载。
     *
     * @param spec 可选覆盖：缺省时先查内存缓存，再向仓库 [DownloadRepository.loadSpec] 读回
     *   入队时落库的任务描述，因此**进程重启后也能续传**（`url` / `headers` / 块数 / 并发都在库里）。
     *   只有任务记录已不存在或读不出描述时才会返回「缺少下载地址」。
     *
     * 已下载的字节数不需要重新告知：它记在 `.part` 伴生进度文件里，
     * [ChunkedDownloader] 会在 `prepareForResume` 阶段自己读回来，从断点接着写。
     */
    suspend fun resume(taskId: String, spec: DownloadSpec? = null): AppResult<Unit> {
        if (activeJobs.containsKey(taskId)) {
            AppLogger.i(TAG, "任务 $taskId 已在下载中，忽略重复恢复")
            if (spec != null) specCache[taskId] = spec
            return AppResult.Success(Unit)
        }
        val resolved = spec ?: specCache[taskId] ?: tasks.loadSpec(taskId)
        if (resolved == null) {
            AppLogger.w(TAG, "任务 $taskId 缺少下载描述，无法恢复（任务记录不存在或已损坏）")
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "无法继续下载：缺少下载地址，请重新添加这个下载任务",
                    detail = "taskId=$taskId missing_spec",
                    retryable = false,
                )
            )
        }
        // 复用仓库的状态机校验：它会把 COMPLETED 拦下来，也会把 PAUSED/FAILED/WAITING 放行。
        // 引擎自己再判一遍只会多出一份会漂移的规则。
        val transition = tasks.resume(taskId)
        if (transition is AppResult.Failure) {
            AppLogger.w(TAG, "恢复任务 $taskId 失败：" + transition.error.logLine())
            return transition
        }
        specCache[taskId] = resolved
        launchTask(resolved)
        return AppResult.Success(Unit)
    }

    /**
     * 取消（= 删除任务）。
     *
     * 仓库的 `cancel` 实现是**物理删除任务行与块行**，所以引擎在这里必须自己收拾磁盘：
     * 正在跑的协程会收到 [PauseToken.abort] 并在退出时删掉 `.part` 与进度文件；
     * 没有在跑的（暂停中的）任务没人会替它删，由本方法补上。
     */
    suspend fun cancel(taskId: String): AppResult<Unit> {
        // 必须在删行之前读：删完就查不到 targetPath 了。
        val cachedPath = specCache[taskId]?.targetPath
        val observedPath = if (cachedPath == null) {
            tasks.observeTask(taskId).first()?.targetPath
        } else {
            null
        }
        val targetPath = cachedPath ?: observedPath

        val token = pauseTokens[taskId]
        token?.abort()
        val result = tasks.cancel(taskId)
        if (result is AppResult.Failure) {
            AppLogger.w(TAG, "取消任务 $taskId 失败：" + result.error.logLine())
            return result
        }
        specCache.remove(taskId)
        if (token == null) {
            deleteTempFiles(taskId, targetPath)
        }
        return AppResult.Success(Unit)
    }

    /**
     * 启动时恢复。**只是把残留状态重置掉**，不自动开始下载（理由见类注释）。
     *
     * 不在这里自己写 SQL：`DownloadRepositoryImpl` 已经实现（`DOWNLOADING` / `MERGING` → `PAUSED`，
     * 不动 `WAITING` / `PAUSED`），重写一遍只会让两边的状态定义慢慢分叉。
     *
     * @return 被重置的任务条数。
     */
    suspend fun restorePending(): AppResult<Int> {
        val result = tasks.restorePending()
        when (result) {
            is AppResult.Success -> AppLogger.i(TAG, "启动恢复：${result.data} 个未完成任务已重置为暂停")
            is AppResult.Failure -> AppLogger.w(TAG, "启动恢复失败：" + result.error.logLine())
        }
        return result
    }

    /** 该任务此刻是否真在跑（排队等信号量的也算，因为它已经占了这个 id）。 */
    fun isActive(taskId: String): Boolean = activeJobs.containsKey(taskId)

    /** 当前活跃任务 id 快照，供调试面板 / 测试断言用。 */
    fun activeTaskIds(): Set<String> = activeJobs.keys.toSet()

    /**
     * 关闭引擎：中止所有任务并取消作用域。
     *
     * 用 `abort` 而不是 `pause`：进程要退出了，没必要再走一次「优雅收尾写状态」，
     * 反正下次冷启动的 [restorePending] 会把残留状态统一重置。
     *
     * **不删 `.part`**：中止只是让协程尽快退出，已下载的字节保留，下次还能续传。
     */
    fun shutdown() {
        AppLogger.i(TAG, "下载引擎关闭：中止 ${pauseTokens.size} 个在跑任务")
        for (token in pauseTokens.values) {
            token.abort()
        }
        pauseTokens.clear()
        activeJobs.clear()
        specCache.clear()
        scope.cancel()
    }

    // -----------------------------------------------------------------
    // 单个任务的执行
    // -----------------------------------------------------------------

    /**
     * 启动一个任务协程。
     *
     * 用 `CoroutineStart.LAZY` + 先入表再 `start()`，是为了消掉一个很隐蔽的竞态：
     * 若先 `launch` 再 `activeJobs[id] = job`，协程可能在 `launch` 返回前就跑完并从表里 remove，
     * 然后我们把一个**已完成**的 Job 塞进表里，这个 id 就永远「活跃」了 ——
     * 之后 `resume` 会一直走「已在下载中」的分支，用户再也点不动。
     */
    private fun launchTask(spec: DownloadSpec) {
        val token = PauseToken()
        pauseTokens[spec.taskId] = token
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                taskSlots.withPermit { runTask(spec, token) }
            } catch (e: CancellationException) {
                // 引擎关闭 / 作用域取消：如实往外抛，不包装成失败状态。
                throw e
            } catch (e: Throwable) {
                // 兜底：`runTask` 自己已经把已知错误写成 FAILED，走到这里说明是没预料到的 bug
                // （例如 OOM、磁盘 IO 抛了个没被 catch 的子类）。仍然要落库，否则任务会卡在 DOWNLOADING。
                AppLogger.e(TAG, "任务 ${spec.taskId} 抛未预期异常：" + e::class.java.simpleName, e)
                markFailed(spec.taskId, "下载失败：" + (e.message ?: e::class.java.simpleName))
            } finally {
                pauseTokens.remove(spec.taskId)
                activeJobs.remove(spec.taskId)
            }
        }
        activeJobs[spec.taskId] = job
        job.start()
    }

    /** 一个任务的完整生命周期：探测 → 落库能力 → 搬字节 → 合并 → 收尾状态。 */
    private suspend fun runTask(spec: DownloadSpec, token: PauseToken) {
        val source = HttpRangeSource(
            client = httpClient,
            initialUrl = spec.url,
            // 直链过期由 HttpRangeSource 内部处理：刷新一次后**重发同一个区间请求**，
            // 而请求起点是「块起点 + 已写字节」，所以刷新后天然就是按已下载偏移续传，
            // 不需要引擎再记账。绝不拿同一个 URL 无限重试——那既无效又像在压测对方鉴权。
            urlRefresher = { refreshUrl(spec.taskId) },
            extraHeaders = spec.headers,
        )

        val probed = when (val result = RangeProbe(source).probe()) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> {
                AppLogger.w(TAG, "任务 ${spec.taskId} Range 探测失败：" + result.error.logLine())
                markFailed(spec.taskId, result.error.message)
                return
            }
        }

        // 探测到的总长度与任务记录不一致，说明这个地址已经不是当初那个文件了
        // （直链被复用 / 资源被替换）。此时**必须失败**：块边界是按旧长度切并存进库的，
        // 硬下只会得到一个大小对、内容错的文件 —— 那比下载失败严重得多。
        val probedTotal = probed.totalBytes
        if (probedTotal > 0L && probedTotal != spec.totalBytes) {
            val mismatch = "下载资源已变化（当前 ${formatBytes(probedTotal)}，任务记录 ${formatBytes(spec.totalBytes)}），请重新添加下载任务"
            AppLogger.w(
                TAG,
                "任务 ${spec.taskId} 资源大小不一致：probed=$probedTotal spec=${spec.totalBytes}",
            )
            markFailed(spec.taskId, mismatch)
            return
        }

        // 先把「能不能续传」写进库：UI 第一帧就要显示这个结论，而它只取决于探测。
        if (tasks.updateRangeSupported(spec.taskId, probed.supported) is AppResult.Failure) {
            AppLogger.w(TAG, "任务 ${spec.taskId} 已不存在，放弃下载")
            return
        }
        if (tasks.updateState(spec.taskId, DownloadState.DOWNLOADING) is AppResult.Failure) {
            AppLogger.w(TAG, "任务 ${spec.taskId} 无法进入下载中状态（可能已被删除），放弃下载")
            return
        }

        val downloader = ChunkedDownloader(
            source = source,
            repository = tasks,
            dispatchers = dispatchers.io,
        )
        val outcome = when (val result = downloader.download(spec, probed.supported, token)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> {
                AppLogger.w(TAG, "任务 ${spec.taskId} 下载失败：" + result.error.logLine())
                markFailed(spec.taskId, result.error.message)
                return
            }
        }

        when (outcome) {
            DownloadOutcome.COMPLETED -> completeTask(spec)
            DownloadOutcome.ABORTED -> {
                // 任务行已被删除（用户取消）：ChunkedDownloader 已经把临时文件清掉了，这里什么都不该写。
                AppLogger.i(TAG, "任务 ${spec.taskId} 已中止（任务记录已删除）")
                specCache.remove(spec.taskId)
            }
            DownloadOutcome.PAUSED -> {
                if (token.isPaused) {
                    writeState(spec.taskId, DownloadState.PAUSED)
                } else {
                    // ChunkedDownloader 把「失败」也报成 PAUSED（为了保住已下载字节，见 reportFailure），
                    // 这里补回真实语义：用户没点暂停却停下来了，那就是中断。
                    // 状态写 FAILED 而不是 PAUSED，UI 才会显示失败并提供「重试」按钮；
                    // 已下载进度照旧保留（`.part` + 进度文件都在），重试是续传不是重下。
                    writeState(spec.taskId, DownloadState.FAILED, "下载中断，已保留已下载进度，可以重试")
                }
            }
        }
    }

    /** 收尾：MERGING → 改名 → COMPLETED。 */
    private suspend fun completeTask(spec: DownloadSpec) {
        if (tasks.updateState(spec.taskId, DownloadState.MERGING) is AppResult.Failure) {
            AppLogger.w(TAG, "任务 ${spec.taskId} 无法进入合并状态（可能已被删除），跳过改名")
            return
        }
        when (val renamed = renamePartFile(spec)) {
            is AppResult.Failure -> {
                AppLogger.w(TAG, "任务 ${spec.taskId} 合并失败：" + renamed.error.logLine())
                markFailed(spec.taskId, renamed.error.message)
                return
            }
            is AppResult.Success -> Unit
        }
        // 不再单独调 updateProgress(total)：仓库在目标状态是 COMPLETED 时会自己把
        // downloadedBytes 补齐成 totalBytes 并写 completedAt（见 DownloadRepositoryImpl.updateState）。
        writeState(spec.taskId, DownloadState.COMPLETED)
        specCache.remove(spec.taskId)
        AppLogger.i(TAG, "任务 ${spec.taskId} 下载完成：" + File(spec.targetPath).name)
    }

    /**
     * 把 `<targetPath>.part` 改名成正式文件。
     *
     * 为什么用 rename 而不是「读到内存再写出」：rename 在同一文件系统内是元数据操作，
     * 不搬字节；而 `.part` 本来就是按最终长度预分配的，改完名立刻就是一个完整文件。
     * 这也是整个方案敢用单 `.part` 的理由之一（见 [ChunkedDownloader] 的类注释）。
     */
    private fun renamePartFile(spec: DownloadSpec): AppResult<Unit> {
        val part = File(spec.targetPath + PART_SUFFIX)
        if (!part.isFile) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "下载临时文件已丢失，无法完成合并",
                    detail = "taskId=${spec.taskId} part=" + part.name,
                    retryable = true,
                )
            )
        }
        val actual = part.length()
        if (spec.totalBytes > 0L && actual != spec.totalBytes) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "下载未完成：已收到 " + formatBytes(actual) + "，应为 " + formatBytes(spec.totalBytes),
                    detail = "taskId=${spec.taskId} actual=$actual expect=${spec.totalBytes}",
                    retryable = true,
                )
            )
        }
        val target = File(spec.targetPath)
        val parent = target.absoluteFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.STORAGE_FULL,
                    message = "无法创建下载目录：" + parent.absolutePath,
                    detail = "taskId=${spec.taskId}",
                    retryable = true,
                )
            )
        }
        // 目标文件已存在时先删再改：Android 各机型对「rename 覆盖已有文件」的行为不一致，
        // 显式删掉能把不确定性消掉；失败也算失败，不静默。
        if (target.exists() && !target.delete()) {
            AppLogger.w(TAG, "覆盖已有的同名文件失败：" + target.name)
        }
        if (part.renameTo(target)) {
            return AppResult.Success(Unit)
        }
        // 极少数文件系统不允许 rename（例如跨挂载点），退化成复制 + 删源。
        // 这一步是 O(文件大小) 的，正常路径不该走到。
        return try {
            part.copyTo(target, overwrite = true)
            if (!part.delete()) {
                AppLogger.w(TAG, "复制完成后删除临时文件失败：" + part.name)
            }
            AppResult.Success(Unit)
        } catch (e: IOException) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.STORAGE_FULL,
                    message = "保存下载文件失败：" + (e.message ?: "未知原因"),
                    detail = "taskId=${spec.taskId}",
                    retryable = true,
                    cause = e,
                )
            )
        }
    }

    // -----------------------------------------------------------------
    // 落库与磁盘清理的小工具
    // -----------------------------------------------------------------

    private suspend fun writeState(taskId: String, state: DownloadState, errorText: String? = null) {
        val result = tasks.updateState(taskId, state, errorText)
        if (result is AppResult.Failure) {
            // 写不进去只可能是任务行没了（被删除/取消）。不抛异常：引擎的生命周期比任务长。
            AppLogger.w(TAG, "任务 $taskId 状态写回失败（目标 $state）：" + result.error.logLine())
        }
    }

    private suspend fun markFailed(taskId: String, message: String) {
        writeState(taskId, DownloadState.FAILED, message.ifBlank { "下载失败，请重试" })
    }

    /**
     * 入队前的空间检查。
     *
     * 为什么留 [MIN_FREE_RESERVE_BYTES] 的余量而不是刚好等于文件大小：
     * `.part` 是按总长**预分配**的（`RandomAccessFile.setLength`），写满之后
     * 合并阶段的复制兜底、系统日志、以及其它应用同时在写的文件都会抢同一块空间。
     * 差几十 MB 时下载到 99% 才失败、还得回滚，体验远差于一开始就说「空间不够」。
     *
     * @return 出错时返回错误，通过检查返回 null。
     */
    private fun ensureStorageAvailable(spec: DownloadSpec): AppError? {
        if (spec.totalBytes <= 0L) {
            return AppError(
                code = ErrorCode.DOWNLOAD_INCOMPLETE,
                message = "无法开始下载：还没有拿到文件大小",
                detail = "taskId=${spec.taskId} totalBytes=${spec.totalBytes}",
                retryable = true,
            )
        }
        val free = freeBytes(spec.targetPath)
        if (free < 0L) {
            // 查不出容量（路径还不存在 / 被 SELinux 挡住）时不拦：
            // 把「不知道」当成「不够」，会让一部分机型永远下载不了。
            AppLogger.w(TAG, "无法获取剩余空间，跳过空间检查：${spec.targetPath}")
            return null
        }
        val needed = spec.totalBytes + MIN_FREE_RESERVE_BYTES
        if (free >= needed) return null
        return AppError(
            code = ErrorCode.STORAGE_FULL,
            message = "存储空间不足：这次下载需要 " + formatBytes(needed) + "，当前只剩 " + formatBytes(free) + "，请清理后重试",
            detail = "taskId=${spec.taskId} need=$needed free=$free",
            retryable = false,
        )
    }

    private fun deleteTempFiles(taskId: String, targetPath: String?) {
        if (targetPath == null || targetPath.isBlank()) {
            AppLogger.w(TAG, "任务 $taskId 取消时拿不到目标路径，跳过临时文件清理")
            return
        }
        val part = File(targetPath + PART_SUFFIX)
        if (part.exists() && !part.delete()) {
            AppLogger.w(TAG, "删除临时文件失败：" + part.name)
        }
        ChunkProgressStore(File(targetPath + CHUNK_PROGRESS_SUFFIX)).clear()
    }

    internal companion object {
        private const val TAG = "DlEngine"

        /** 同时进行的任务数上限。理由见类注释里的「任务数 × 单任务并发」相乘关系。 */
        const val DEFAULT_MAX_CONCURRENT_TASKS: Int = 2

        /** 预留给合并、日志与其它应用的余量。 */
        const val MIN_FREE_RESERVE_BYTES: Long = 50L * 1024L * 1024L
    }
}

/**
 * 目标路径所在卷的剩余可用字节数，失败返回 -1。
 *
 * 目标目录可能还不存在（首次下载），所以要一路往上找第一个存在的祖先再问容量；
 * 直接用不存在的路径问会得到 0，把「未知」误判成「已满」。
 */
private fun usableSpaceFor(targetPath: String): Long {
    val target = File(targetPath).absoluteFile
    var dir: File? = target.parentFile ?: target
    var hops = 0
    while (dir != null && !dir.exists() && hops < 16) {
        dir = dir.parentFile
        hops++
    }
    val existing = dir ?: return -1L
    return try {
        val space = existing.usableSpace
        if (space > 0L) space else -1L
    } catch (e: SecurityException) {
        AppLogger.w("DlEngine", "读取可用空间被拒绝：" + (e.message ?: ""))
        -1L
    }
}

/** 人类可读的体积文案，只用于用户提示。 */
private fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "未知大小"
    if (bytes < 1024L) return bytes.toString() + " B"
    val kib = bytes.toDouble() / 1024.0
    if (kib < 1024.0) return String.format(Locale.US, "%.0f KiB", kib)
    val mib = kib / 1024.0
    if (mib < 1024.0) return String.format(Locale.US, "%.1f MiB", mib)
    return String.format(Locale.US, "%.2f GiB", mib / 1024.0)
}
