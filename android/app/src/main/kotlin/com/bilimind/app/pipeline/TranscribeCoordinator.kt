package com.bilimind.app.pipeline

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.data.download.ChunkPlanner
import com.bilimind.data.download.DownloadEngine
import com.bilimind.data.download.DownloadHttpClient
import com.bilimind.data.download.HttpRangeSource
import com.bilimind.data.download.OkHttpDownloadClient
import com.bilimind.data.download.RangeProbe
import com.bilimind.data.parser.BiliParser
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * `解析详情 → 点「开始」` 之后的编排：**字幕优先，没有可用字幕才走音频 ASR**。
 *
 * 为什么编排放在 `:app` 而不是某个 `data:*` 模块：它要同时碰
 * parser（字幕/音频地址）、pipeline（音频提取 + ASR + 落库）与偏好（默认 ASR provider、
 * 保留临时文件），跨了所有业务模块，只有组合根适合做这件事。
 *
 * 输出事件与 `TranscribeEvent` 独立：这里多出「字幕检查/音频下载」两个阶段，
 * 且 fraction 是**整条流程**的 0..1（下载占 0.10–0.35，转写占 0.35–1.0），
 * UI 只认这一条进度，不需要自己拼两套。
 */
sealed interface PrepareEvent {

    /**
     * 阶段进度。[fraction] 在全流程内单调递增（0..1）。
     *
     * @param label 面向用户的一句中文状态，UI 直接显示，不再自己按阶段拼文案。
     */
    data class Stage(
        val stage: PrepareStage,
        val fraction: Float,
        val label: String,
    ) : PrepareEvent

    /** 转写稿已经保存到库。 */
    data class Done(val transcript: Transcript, val viaSubtitle: Boolean) : PrepareEvent

    data class Failed(val error: AppError) : PrepareEvent
}

enum class PrepareStage { SUBTITLE, DOWNLOADING_AUDIO, TRANSCRIBING }

/**
 * 解析 → 转写编排器（每次「开始」调用一次 [prepare]）。
 *
 * 单次使用的无状态对象：所有中间文件放 `cacheDir` 下按 `bvid-partId` 命名，
 * 不覆盖用户下载目录里的文件。
 *
 * 音频下载走 [DownloadEngine]（Range 探测 → 分块并发 → 合并），进度与终态通过
 * [DownloadRepository] 观察，因此转写时的音频下载会同步出现在下载页；
 * 探测不可用或拿不到总大小时降级回原来的单流下载（见 [downloadAudioWithEngine]）。
 */
class TranscribeCoordinator(
    private val parser: BiliParser,
    private val pipeline: TranscribePipeline,
    private val transcriptRepository: TranscriptRepository,
    private val preferences: PreferencesStore,
    private val dispatchers: AppDispatchers,
    private val cacheDir: File,
    /** 降级单流下载用的全局下载客户端（不带 B 站 Referer）。 */
    private val http: OkHttpClient = HttpClientFactory.download,
    /**
     * 分块并发音频下载引擎。必须与下载页共用 `AppGraph` 里同一个实例：
     * 任务表与「同时最多 2 个任务」的并发名额都按实例计数，多建一个会出现
     * 两个协程抢同一个 taskId、互相 abort。
     */
    private val downloadEngine: DownloadEngine,
    /** 音频下载任务的进度/状态/终态都写在这个仓库里，协调器通过它观察引擎。 */
    private val downloadRepository: DownloadRepository,
    /**
     * Range 探测用的 HTTP 抽象。默认实现复用全局下载客户端（[HttpClientFactory.download]）；
     * 抽成接口只为纯 JVM 单测能注入假实现，生产路径不改变客户端的连接池/超时配置。
     */
    private val downloadHttp: DownloadHttpClient = OkHttpDownloadClient(),
    /**
     * 当前是否处于 Wi-Fi / 以太网（不计费网络）。默认恒 true：
     * 单测或未注入判定函数时不误拦下载，真实判定由 `AppGraph` 用 ConnectivityManager 提供。
     */
    private val isOnWifi: () -> Boolean = { true },
    /**
     * 直链视频的原始 URL 存在 `VideoInfo.desc` 里：进程重启后 BiliParserImpl 的进程内
     * 直链缓存丢失，`resolveAudioUrl` 会返回 `direct_link_not_cached`。这时需要先读回
     * 原始 URL 重新 `parser.resolve(desc)` 填充缓存（幂等）。可选依赖：不注入时
     * 直链音频地址的恢复能力缺省（普通 B 站视频不受影响）。
     */
    private val videoRepository: VideoRepository? = null,
) {

    fun prepare(bvid: String, partId: Long): Flow<PrepareEvent> = flow {
        emit(PrepareEvent.Stage(PrepareStage.SUBTITLE, 0.02f, "正在检查视频是否有可用字幕"))

        // --- 1. B 站字幕优先（人工字幕优先于 AI 字幕，语言优先中文）----------------
        val tracksResult = parser.fetchSubtitleTracks(bvid, partId)
        if (tracksResult is AppResult.Success) {
            val track = pickPreferredTrack(tracksResult.data)
            if (track != null) {
                emit(PrepareEvent.Stage(PrepareStage.SUBTITLE, 0.06f, "正在下载视频字幕"))
                val content = parser.fetchSubtitleContent(bvid, partId, track)
                if (content is AppResult.Success) {
                    // 字幕拿到就不必再跑音频/ASR：真实句级时间戳比 ASR 更准也更省电。
                    // 落库失败必须显式报错，不能假装 Done——阅读页读库时会是空白。
                    when (val saved = transcriptRepository.saveTranscript(content.data)) {
                        is AppResult.Success -> {
                            emit(PrepareEvent.Stage(PrepareStage.SUBTITLE, 1f, "字幕已保存"))
                            emit(PrepareEvent.Done(content.data, viaSubtitle = true))
                            return@flow
                        }
                        is AppResult.Failure -> {
                            emit(PrepareEvent.Failed(saved.error))
                            return@flow
                        }
                    }
                }
                // 字幕下载失败（需要登录/网络波动）不直接终止：继续尝试音频 ASR 是更强兜底。
            }
        }

        // --- 2. 取音频直链并下载到缓存 -------------------------------------------
        emit(PrepareEvent.Stage(PrepareStage.DOWNLOADING_AUDIO, 0.10f, "正在获取音频地址"))
        // 直链视频的解析缓存是进程内的：进程重启后先按 VideoInfo.desc 里的原始 URL
        // 重新 resolve 一次（幂等）填充缓存，再取音频地址；取地址仍报缓存丢失时再恢复一次重试。
        if (bvid.startsWith(DIRECT_BVID_PREFIX)) {
            rehydrateDirectLinkCache(bvid)
        }
        var audioResult = parser.resolveAudioUrl(bvid, partId)
        if (
            audioResult is AppResult.Failure &&
            bvid.startsWith(DIRECT_BVID_PREFIX) &&
            audioResult.error.detail == DIRECT_LINK_NOT_CACHED
        ) {
            rehydrateDirectLinkCache(bvid)
            audioResult = parser.resolveAudioUrl(bvid, partId)
        }
        val audio = when (val r = audioResult) {
            is AppResult.Failure -> {
                emit(PrepareEvent.Failed(r.error))
                return@flow
            }
            is AppResult.Success -> r.data
        }

        val audioFile = File(cacheDir, "audio-$bvid-$partId.m4a")
        // 整条流程里下载段占 0.10–0.35；这里维护「已发出的最大进度」保证单调不减：
        // 引擎状态回放（WAITING 可能晚于进度到达）或降级路径的 0f 上报都不能把进度条拉回去。
        var lastDownloadFraction = 0.10f
        val downloaded = downloadAudioWithEngine(
            urls = audio.urls,
            target = audioFile,
            bvid = bvid,
            partId = partId,
        ) { fraction, label ->
            val mapped = (0.10f + 0.25f * fraction.coerceIn(0f, 1f)).coerceAtLeast(lastDownloadFraction)
            lastDownloadFraction = mapped
            emit(PrepareEvent.Stage(PrepareStage.DOWNLOADING_AUDIO, mapped, label))
        }
        if (downloaded is AppResult.Failure) {
            emit(PrepareEvent.Failed(downloaded.error))
            return@flow
        }

        // --- 3. 按用户设置跑转写管线 ----------------------------------------------
        val current = preferences.current()
        val requestedProviderId = current.defaultAsrProviderId
        // 只有「默认是本地 + 开了自动回退」才追加一次云端重试；默认就是云端时不再回退（无处可退）。
        // 用列表而不是 while 循环：长度恒为 1 或 2，结构上就杜绝了无限重试。
        val providerIds = if (
            current.autoFallbackToAsr && requestedProviderId != TranscribePipeline.PROVIDER_ID_DEEPSEEK
        ) {
            listOf(requestedProviderId, TranscribePipeline.PROVIDER_ID_DEEPSEEK)
        } else {
            listOf(requestedProviderId)
        }
        val outDir = File(cacheDir, "asr-$bvid-$partId").apply { mkdirs() }

        var done = false
        // 进度基线：本地尝试已经发到的最大 fraction；回退后云端尝试只允许在这个值之上继续涨。
        var lastFraction = 0.35f
        var lastError: AppError? = null
        try {
            for ((attemptIndex, providerId) in providerIds.withIndex()) {
                // 本地 SenseVoice 单块 30s 上限（显存/内存）；云端 DeepSeek 上限 120s 且带 2s 重叠更稳。
                val isCloud = providerId == TranscribePipeline.PROVIDER_ID_DEEPSEEK
                if (attemptIndex == 0) {
                    emit(
                        PrepareEvent.Stage(
                            PrepareStage.TRANSCRIBING,
                            0.35f,
                            if (isCloud) "正在云端识别语音" else "正在本地识别语音",
                        ),
                    )
                } else {
                    // 进度不回退：本地已经走到 60% 再换成云端，不能从 35% 重新开始。
                    emit(
                        PrepareEvent.Stage(
                            PrepareStage.TRANSCRIBING,
                            lastFraction,
                            "本地识别不可用，正在改用 DeepSeek 云端识别",
                        ),
                    )
                }

                var attemptError: AppError? = null
                pipeline.transcribe(
                    TranscribeRequest(
                        bvid = bvid,
                        partId = partId,
                        videoPath = audioFile.absolutePath,
                        outDir = outDir.absolutePath,
                        asrProviderId = providerId,
                        chunkTargetMs = if (isCloud) 110_000L else 30_000L,
                        overlapMs = if (isCloud) 2_000L else 0L,
                    ),
                ).collect { event ->
                    when (event) {
                        is TranscribeEvent.Stage -> {
                            // 第二轮回退时按同一个 0.35–1.0 区间映射，再夹到已发进度之上：
                            // 本地失败在 60% 时云端从头跑，进度条先停住（不回退），追上 60% 后继续涨。
                            val fraction = (0.35f + 0.65f * event.fraction.coerceIn(0f, 1f))
                                .coerceAtLeast(lastFraction)
                            lastFraction = fraction
                            emit(
                                PrepareEvent.Stage(
                                    PrepareStage.TRANSCRIBING,
                                    fraction,
                                    transcribeStageLabel(event.stage),
                                ),
                            )
                        }
                        is TranscribeEvent.Done -> {
                            done = true
                            emit(
                                PrepareEvent.Stage(
                                    PrepareStage.TRANSCRIBING,
                                    1f,
                                    "转写稿已保存",
                                ),
                            )
                            emit(PrepareEvent.Done(event.transcript, viaSubtitle = false))
                        }
                        is TranscribeEvent.Failed -> attemptError = event.error
                    }
                }
                if (done) break
                // 流结束却没有 Done/Failed（provider 违约）也要当作失败：既不能停在 35%，
                // 也不能让回退条件因为「没拿到 error」而失效。
                lastError = attemptError ?: AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "转写未返回结果，请重试",
                    detail = "provider=$providerId empty_transcribe_stream",
                    retryable = true,
                )
                // 还有下一轮（云端）就继续；云端也失败时循环结束，由下面的 Failed 用云端错误收尾。
            }
            if (!done) {
                // 走到这里说明所有尝试都失败：lastError 是最后一次（云端或唯一一次）的错误。
                emit(
                    PrepareEvent.Failed(
                        lastError ?: AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "转写失败，请重试",
                            retryable = true,
                        ),
                    ),
                )
            }
        } finally {
            // 失败/取消时**保留**已下载的音频：下载页的任务行仍是 COMPLETED，重试时
            // downloadAudioWithEngine 会直接复用缓存而不必重新下载；若这里立刻删除，
            // 用户会看到「下载已完成但转写/解析用不了」，且每次重试都要重新拉 30MB。
            // 音频放在应用缓存目录，系统会在空间紧张时回收。
            if (done && !preferences.current().keepTempFiles) {
                // 用户没开「保留临时文件」：转写稿才是产物，原始音频删掉省空间；
                // 同时清掉下载页里对应的音频任务行，避免留下指向已删除文件的「已完成」条目。
                audioFile.delete()
                withContext(NonCancellable) {
                    runCatching { downloadEngine.cancel(audioTaskId(bvid, partId)) }
                }
            }
        }
    }

    /**
     * 直链视频在进程重启后重新填充 parser 的进程内缓存。
     *
     * 原始 URL 存在 `VideoInfo.desc`，`parser.resolve(url)` 会把直链识别为
     * `bvid="direct_"+hash` 并写入缓存；该调用幂等，重复执行无副作用。
     * 读取仓库失败或没有 URL 时不在这里报错：后续 `resolveAudioUrl` 会给出明确错误。
     */
    private suspend fun rehydrateDirectLinkCache(bvid: String) {
        val rawUrl = runCatching { videoRepository?.getVideo(bvid)?.desc }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return
        when (val resolved = parser.resolve(rawUrl)) {
            is AppResult.Success -> Unit
            is AppResult.Failure -> AppLogger.w(
                TAG,
                "直链缓存恢复失败（继续尝试取音频地址）：${resolved.error.detail ?: resolved.error.message}",
            )
        }
    }

    private fun transcribeStageLabel(stage: TranscribeStage): String = when (stage) {
        TranscribeStage.EXTRACTING_AUDIO -> "正在提取音频"
        TranscribeStage.SPLITTING_AUDIO -> "正在切分音频"
        TranscribeStage.TRANSCRIBING -> "正在识别语音"
        TranscribeStage.SAVING -> "正在保存转写稿"
    }

    /** 人工字幕优先于 AI 字幕；同优先级中文优先（`zh-Hans` 等）。 */
    private fun pickPreferredTrack(tracks: List<SubtitleTrack>): SubtitleTrack? {
        val usable = tracks.filter { it.url.isNotBlank() }
        if (usable.isEmpty()) return null
        return usable.minByOrNull { track ->
            val ai = if (track.isAiGenerated) 1 else 0
            val lang = if (track.lan.startsWith("zh", ignoreCase = true)) 0 else 1
            ai * 10 + lang
        }
    }

    /**
     * 降级路径：沿用原来的单流 [downloadAudio]，但把进度回调搬回当前协程上下文。
     *
     * 为什么需要搬运：`downloadAudio` 在 `withContext(dispatchers.io)` 里回调进度，而它由
     * `flow {}` 收集；在别的上下文里 `emit` 会触发 kotlinx.coroutines 的
     * 「Flow invariant is violated」检查（收集器上下文不同），把下载进度变成一次崩溃。
     * 用 CONFLATED channel 只保留最新进度：既线程安全，也不会在慢消费者时堆积。
     */
    private suspend fun downloadAudioFallback(
        urls: List<String>,
        target: File,
        onProgress: suspend (fraction: Float, label: String) -> Unit,
    ): AppResult<File> = coroutineScope {
        val progress = Channel<Float>(Channel.CONFLATED)
        val result = async(dispatchers.io) {
            try {
                downloadAudio(urls, target) { fraction -> progress.trySend(fraction) }
            } finally {
                progress.close()
            }
        }
        for (fraction in progress) {
            val clamped = fraction.coerceIn(0f, 1f)
            onProgress(clamped, "正在下载音频（普通流式，${(clamped * 100).toInt()}%）")
        }
        result.await()
    }

    /**
     * 下载音频：优先走 [DownloadEngine] 分块并发；探测不可用或拿不到总大小时降级回单流下载。
     *
     * 为什么先自己探测再入队：`DownloadEngine.enqueue` 只接受 `totalBytes > 0` 的 spec
     * （引擎的 `ensureStorageAvailable` 与 `DownloadRepositoryImpl.enqueue` 都会拒绝），
     * 而引擎内部还会再探测一次——这里只用探测结果决定「能不能分块」，不把探测结论
     * 写进库里冒充真实状态（`rangeSupported` 仍由引擎探测后回写）。
     */
    private suspend fun downloadAudioWithEngine(
        urls: List<String>,
        target: File,
        bvid: String,
        partId: Long,
        onProgress: suspend (fraction: Float, label: String) -> Unit,
    ): AppResult<File> {
        if (urls.isEmpty()) {
            return AppResult.Failure(
                AppError(ErrorCode.NETWORK, "没有可用的音频地址，请稍后重试", retryable = true),
            )
        }

        val prefs = preferences.current()
        if (prefs.wifiOnlyDownload && !isOnWifi()) {
            // 下载前就拦下：下载页与转写共用同一个偏好，转写不该成为绕过「仅 Wi-Fi」的后门。
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NETWORK,
                    message = "已开启仅 Wi-Fi 下载，请连接 Wi-Fi 后重试",
                    detail = "wifi_only",
                    retryable = true,
                ),
            )
        }

        // 1. 逐个候选地址探测（baseUrl 在前、backupUrl 在后）。只有「总长 > 0」才够切块；
        //    总长未知（-1）时就算声明支持 Range 也无法分块，继续试下一个候选。
        var probedUrl: String? = null
        var totalBytes = -1L
        var rangeSupported = false
        for (url in urls) {
            val source = HttpRangeSource(
                client = downloadHttp,
                initialUrl = url,
                extraHeaders = AUDIO_HEADERS,
            )
            when (val probe = RangeProbe(source).probe()) {
                is AppResult.Success -> {
                    if (probe.data.totalBytes > 0L) {
                        probedUrl = url
                        totalBytes = probe.data.totalBytes
                        rangeSupported = probe.data.supported
                        break
                    }
                    // 探测成功但大小未知：不阻断，继续下一个候选。
                }
                is AppResult.Failure -> {
                    // 探测失败不直接报错：单流下载仍可能成功（且会依次尝试所有候选），
                    // 真失败时由单流路径给出原始错误。
                }
            }
        }

        val chosenUrl = probedUrl
        if (chosenUrl == null) {
            onProgress(0f, "服务器不支持分块，已切换普通流式")
            return downloadAudioFallback(urls, target, onProgress)
        }

        // 2. 组装 DownloadSpec。
        //    并发数按用户设置（1..32）；块大小不低于 ChunkPlanner.MIN_CHUNK_BYTES（1 MiB）：
        //    再小的话每个块 ~300B 的请求头开销占比过高，并发不升反降（与 ChunkPlanner 的约束一致）。
        val concurrency = prefs.downloadConcurrency.coerceIn(1, MAX_DOWNLOAD_CONCURRENCY)
        val chunkBytes = prefs.downloadChunkSizeBytes.coerceAtLeast(ChunkPlanner.MIN_CHUNK_BYTES)
        val chunkCount = ceilingDiv(totalBytes, chunkBytes).coerceAtLeast(1L).toInt()
        val taskId = audioTaskId(bvid, partId)
        val spec = DownloadSpec(
            taskId = taskId,
            url = chosenUrl,
            targetPath = target.absolutePath,
            totalBytes = totalBytes,
            chunkCount = chunkCount,
            concurrency = concurrency,
            bvid = bvid,
            // partId 就是播放页的 cid：resolveAudioUrl(bvid, partId) 用的也是它。
            cid = partId,
            title = "音频 $bvid",
            headers = AUDIO_HEADERS,
        )

        // 3. 处理同 taskId 的历史任务。下载页显示的就是真实任务状态：
        //    - 已完成且文件长度对得上：直接复用，不再重新下载；
        //    - 引擎里正在跑（另一个准备流程启动的同一任务）：只观察，不重复入队；
        //    - 其它情况（失败/暂停/已完成但文件没了）：先取消清理再按本次 spec 新建。
        //      为什么不直接对旧任务重入队续传：chunkCount 可能因用户改设置而变，
        //      旧块边界与新块边界不同会把 `.part` 写花；重下几 MB 音频换取结果正确更划算。
        val existing = downloadRepository.observeTask(taskId).first()
        val reusable = existing != null &&
            existing.state == DownloadState.COMPLETED &&
            target.isFile &&
            target.length() == totalBytes
        if (reusable) {
            onProgress(1f, "音频已缓存，跳过下载")
            return AppResult.Success(target)
        }

        val adopted = existing != null && downloadEngine.isActive(taskId)
        if (adopted) {
            onProgress(0f, "已有音频下载在进行，正在等待完成")
        } else {
            if (existing != null) {
                // 先取消旧任务：删除其任务行/块行；任务未在运行时引擎会按库里记的目标路径
                // 清掉 `.part` 与进度文件（正在跑时由任务协程退出时自清）。
                downloadEngine.cancel(taskId)
            }
            // 库里没有任务行（例如数据库被清过）时引擎拿不到 targetPath，半成品会残留；
            // 它们会让新任务按旧块边界续传，所以无论任务行是否存在都清一次。
            // `.part` / `.part.chunks` 是 ChunkedDownloader 的固定命名（模块内 internal，无法引用常量）。
            for (suffix in STALE_TEMP_SUFFIXES) {
                val stale = File(target.absolutePath + suffix)
                if (stale.exists() && !stale.delete()) {
                    AppLogger.w(TAG, "删除旧临时文件失败：${stale.name}")
                }
            }
            // 旧目标文件长度与本次 totalBytes 不符或来源不明，留着会在失败时被误当作可用缓存。
            if (target.exists() && !target.delete()) {
                AppLogger.w(TAG, "删除旧音频缓存失败：${target.name}")
            }
            when (val enqueued = downloadEngine.enqueue(spec)) {
                is AppResult.Failure -> return enqueued
                is AppResult.Success -> Unit
            }
        }
        if (!rangeSupported) {
            // 服务端明确不支持 Range（探测成功但 supported=false）：引擎会走单连接顺序路径，
            // 不伪造分块状态；先把降级结论告诉用户，避免停在「准备分块下载」。
            onProgress(0f, "服务器不支持分块，已切换普通流式")
        } else {
            onProgress(0f, "正在准备分块下载（$chunkCount 块 × $concurrency 并发）")
        }

        // 4. 观察任务直到终态。Room 的 Flow 会立即回放当前状态，因此即使任务在我们订阅前
        //    就已完成/失败，也能拿到终态而不会挂起。
        var terminal: DownloadTaskView? = null
        try {
            terminal = downloadRepository.observeTask(taskId)
                .onEach { view ->
                    if (view == null) return@onEach
                    when (view.state) {
                        DownloadState.WAITING -> onProgress(0f, "音频下载排队中…")
                        DownloadState.DOWNLOADING -> {
                            val percent = (view.progress * 100).toInt().coerceIn(0, 100)
                            // 用任务回写的 rangeSupported（引擎探测的真实结论）决定文案，
                            // 不用我们预探测的结果：两者不一致时以引擎为准。
                            val label = if (view.rangeSupported) {
                                "正在下载音频（${percent}%，${view.concurrency} 路并发）"
                            } else {
                                "正在下载音频（普通流式，${percent}%）"
                            }
                            onProgress(view.progress, label)
                        }
                        DownloadState.MERGING -> onProgress(1f, "正在合并音频…")
                        // 终态由 first 的停止条件统一处理，这里不重复上报。
                        DownloadState.COMPLETED,
                        DownloadState.FAILED,
                        DownloadState.PAUSED -> Unit
                    }
                }
                .first { view ->
                    view == null ||
                        view.state == DownloadState.COMPLETED ||
                        view.state == DownloadState.FAILED ||
                        view.state == DownloadState.PAUSED
                }
        } finally {
            // 需要清理的时机：流程被取消（协程取消）、下载失败、任务行被用户删除、
            // 或完成但文件大小对不上。只观察别人的任务时不替对方取消，避免误伤另一个准备流程。
            val finishedOk = terminal?.state == DownloadState.COMPLETED &&
                target.isFile &&
                target.length() == totalBytes
            if (!finishedOk && !adopted) {
                withContext(NonCancellable) {
                    // cancel 内部会删任务行/块行并清掉 `.part` 与进度文件；失败/取消都不留僵尸任务。
                    downloadEngine.cancel(taskId)
                    // 失败/取消时目标文件可能是半成品或长度不符的旧缓存，留着只会污染下次复用判断。
                    if (target.exists() && !target.delete()) {
                        AppLogger.w(TAG, "清理未完成的音频缓存失败：${target.name}")
                    }
                }
            }
        }

        val view = terminal
        if (view == null) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "音频下载任务已被取消，请重试",
                    detail = "taskId=$taskId deleted",
                    retryable = true,
                ),
            )
        }
        return when (view.state) {
            DownloadState.COMPLETED -> {
                if (target.isFile && target.length() == totalBytes) {
                    onProgress(1f, "音频下载完成")
                    AppResult.Success(target)
                } else {
                    AppResult.Failure(
                        AppError(
                            code = ErrorCode.DOWNLOAD_INCOMPLETE,
                            message = "音频下载完成但文件不完整，请重试",
                            detail = "taskId=$taskId actual=${target.length()} expect=$totalBytes",
                            retryable = true,
                        ),
                    )
                }
            }
            DownloadState.FAILED -> AppResult.Failure(mapDownloadFailure(taskId, view.errorText))
            // 用户在下载页暂停了同一个任务：如实告诉用户，不把它伪装成普通失败并反复重试。
            DownloadState.PAUSED -> AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "音频下载已暂停，请重新开始",
                    detail = "taskId=$taskId paused",
                    retryable = true,
                ),
            )
            else -> AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "音频下载未完成，请重试",
                    detail = "taskId=$taskId state=${view.state}",
                    retryable = true,
                ),
            )
        }
    }

    /** 音频下载任务 id：按 bvid + 分 P 固定，重复转写同一集时才能复用缓存/识别旧任务。 */
    private fun audioTaskId(bvid: String, partId: Long): String = "audio-$bvid-$partId"

    /**
     * 下载终态失败 → [AppError]。`DownloadTaskView` 只有 `errorText` 没有 errorCode，
     * 这里按下载层写出的固定中文文案归类；归不进任何一类的按「下载未完成」处理，
     * 同时保留原始文案给用户看，不吞掉真实原因。
     */
    private fun mapDownloadFailure(taskId: String, errorText: String?): AppError {
        val message = errorText?.takeIf { it.isNotBlank() } ?: "音频下载失败，请重试"
        val code = when {
            message.contains("空间不足") || message.contains("无法创建下载") -> ErrorCode.STORAGE_FULL
            message.contains("直链") || message.contains("无权") || message.contains("权限") -> ErrorCode.NO_PERMISSION
            message.contains("分块") || message.contains("中断") -> ErrorCode.CHUNK_FAILED
            else -> ErrorCode.DOWNLOAD_INCOMPLETE
        }
        return AppError(
            code = code,
            message = message,
            detail = "taskId=$taskId state=FAILED",
            // 失败后用户可以在准备页点重试：会重新解析直链并新建/清理任务，因此统一标可重试。
            retryable = true,
        )
    }

    /** 向上取整除法；用取模写法避免 `a + b - 1` 在超大 totalBytes 下溢出。 */
    private fun ceilingDiv(a: Long, b: Long): Long {
        if (b <= 0L) return 1L
        return (a / b) + if (a % b == 0L) 0L else 1L
    }

    /**
     * 按候选地址顺序下载音频到 [target]；先写 `.part` 再 rename，避免中断留下半个文件。
     *
     * 这是 Range 不可用时的降级路径：B 站音频 CDN 校验 `Referer`/UA，且直链有时效：
     * 失败换下一个候选，全失败再报错。
     */
    private suspend fun downloadAudio(
        urls: List<String>,
        target: File,
        onProgress: suspend (Float) -> Unit,
    ): AppResult<File> {
        if (urls.isEmpty()) {
            return AppResult.Failure(
                AppError(ErrorCode.NETWORK, "没有可用的音频地址，请稍后重试", retryable = true),
            )
        }
        var lastError: AppError? = null
        for (url in urls) {
            val request = Request.Builder()
                .url(url)
                .header("Referer", "https://www.bilibili.com/")
                .header("User-Agent", HttpClientFactory.DEFAULT_UA)
                .build()
            val result = withContext(dispatchers.io) {
                try {
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            val code = response.code
                            val error = if (code == 401 || code == 403) {
                                AppError(
                                    ErrorCode.NO_PERMISSION,
                                    "音频地址已失效或无访问权限，请稍后重试",
                                    detail = "http_status=$code",
                                    retryable = true,
                                )
                            } else {
                                AppError(
                                    ErrorCode.NETWORK,
                                    "音频下载失败（HTTP $code），请稍后重试",
                                    detail = "http_status=$code",
                                    retryable = true,
                                )
                            }
                            AppResult.Failure(error)
                        } else {
                            target.parentFile?.mkdirs()
                            val part = File(target.parentFile, target.name + ".part")
                            val total = response.body.contentLength()
                            var written = 0L
                            var lastPercent = -1
                            response.body.byteStream().use { input ->
                                FileOutputStream(part).use { out ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        out.write(buffer, 0, n)
                                        written += n
                                        if (total > 0) {
                                            val percent = ((written * 100) / total).toInt()
                                            if (percent != lastPercent) {
                                                lastPercent = percent
                                                onProgress(written.toFloat() / total.toFloat())
                                            }
                                        }
                                    }
                                }
                            }
                            if (total <= 0) {
                                // 无 Content-Length 时无法按字节算进度，收尾按 1f 报一次。
                                onProgress(1f)
                            }
                            if (!part.renameTo(target)) {
                                part.copyTo(target, overwrite = true)
                                part.delete()
                            }
                            AppResult.Success(target)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppResult.Failure(
                        AppError(
                            ErrorCode.NETWORK,
                            "音频下载失败，请检查网络后重试",
                            detail = e::class.java.simpleName,
                            retryable = true,
                            cause = e,
                        ),
                    )
                }
            }
            if (result is AppResult.Success) return result
            lastError = (result as AppResult.Failure).error
        }
        return AppResult.Failure(
            lastError ?: AppError(ErrorCode.NETWORK, "音频下载失败，请稍后重试", retryable = true),
        )
    }

    private companion object {
        const val TAG = "Transcribe"

        /** 与设置页 / DataStorePreferencesStore 的并发上限一致（1..32）：用户可调，不得突破 32。 */
        const val MAX_DOWNLOAD_CONCURRENCY = 32

        /** 直链视频 bvid 前缀（backend-data 约定）。 */
        const val DIRECT_BVID_PREFIX = "direct_"

        /** BiliParserImpl 直链缓存缺失时返回的 detail。 */
        const val DIRECT_LINK_NOT_CACHED = "direct_link_not_cached"

        /**
         * ChunkedDownloader 的临时文件后缀（`.part` 与 `.part.chunks`，模块内 internal 常量无法从 app 引用）。
         * 仅在库里已没有任务行、引擎拿不到 targetPath 时由协调器兜底清理用。
         */
        val STALE_TEMP_SUFFIXES: List<String> = listOf(".part", ".part.chunks")

        /**
         * B 站音频直链必须带 Referer，UA 要与接口请求一致，否则 CDN 直接 403。
         * 写进 `DownloadSpec.headers`：入库前会按下载层的白名单过滤，这两个字段都在白名单内；
         * 引擎内部 `HttpRangeSource` 也有同样的默认值，显式传入让下载任务记录可自查。
         */
        val AUDIO_HEADERS: Map<String, String> = mapOf(
            "Referer" to HttpRangeSource.BILIBILI_REFERER,
            "User-Agent" to HttpClientFactory.DEFAULT_UA,
        )
    }
}
