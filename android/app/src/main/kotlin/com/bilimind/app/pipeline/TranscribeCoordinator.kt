package com.bilimind.app.pipeline

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.data.parser.BiliParser
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
 */
class TranscribeCoordinator(
    private val parser: BiliParser,
    private val pipeline: TranscribePipeline,
    private val transcriptRepository: TranscriptRepository,
    private val preferences: PreferencesStore,
    private val dispatchers: AppDispatchers,
    private val cacheDir: File,
    /** 音频下载重定向与连接池复用全局下载客户端（不带 B 站 Referer）。 */
    private val http: OkHttpClient = HttpClientFactory.download,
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
        val audio = when (val r = parser.resolveAudioUrl(bvid, partId)) {
            is AppResult.Failure -> {
                emit(PrepareEvent.Failed(r.error))
                return@flow
            }
            is AppResult.Success -> r.data
        }

        val audioFile = File(cacheDir, "audio-$bvid-$partId.m4a")
        val downloaded = downloadAudio(audio.urls, audioFile) { fraction ->
            emit(
                PrepareEvent.Stage(
                    PrepareStage.DOWNLOADING_AUDIO,
                    0.10f + 0.25f * fraction.coerceIn(0f, 1f),
                    "正在下载音频（${(fraction * 100).toInt()}%）",
                ),
            )
        }
        if (downloaded is AppResult.Failure) {
            emit(PrepareEvent.Failed(downloaded.error))
            return@flow
        }

        // --- 3. 按用户设置跑转写管线 ----------------------------------------------
        val current = preferences.current()
        val asrProviderId = current.defaultAsrProviderId
        // 本地 SenseVoice 单块 30s 上限（显存/内存）；云端 DeepSeek 上限 120s 且带 2s 重叠更稳。
        val isCloud = asrProviderId == TranscribePipeline.PROVIDER_ID_DEEPSEEK
        val outDir = File(cacheDir, "asr-$bvid-$partId").apply { mkdirs() }

        emit(
            PrepareEvent.Stage(
                PrepareStage.TRANSCRIBING,
                0.35f,
                if (isCloud) "正在云端识别语音" else "正在本地识别语音",
            ),
        )

        var done = false
        try {
            pipeline.transcribe(
                TranscribeRequest(
                    bvid = bvid,
                    partId = partId,
                    videoPath = audioFile.absolutePath,
                    outDir = outDir.absolutePath,
                    asrProviderId = asrProviderId,
                    chunkTargetMs = if (isCloud) 110_000L else 30_000L,
                    overlapMs = if (isCloud) 2_000L else 0L,
                ),
            ).collect { event ->
                when (event) {
                    is TranscribeEvent.Stage -> emit(
                        PrepareEvent.Stage(
                            PrepareStage.TRANSCRIBING,
                            0.35f + 0.65f * event.fraction.coerceIn(0f, 1f),
                            transcribeStageLabel(event.stage),
                        ),
                    )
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
                    is TranscribeEvent.Failed -> emit(PrepareEvent.Failed(event.error))
                }
            }
        } finally {
            if (!done) {
                // 失败/取消时清掉半成品音频（保留目录本身交给系统缓存回收）。
                audioFile.delete()
            } else if (!preferences.current().keepTempFiles) {
                // 用户没开「保留临时文件」：转写稿才是产物，原始音频删掉省空间。
                audioFile.delete()
            }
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
     * 按候选地址顺序下载音频到 [target]；先写 `.part` 再 rename，避免中断留下半个文件。
     *
     * B 站音频 CDN 校验 `Referer`/UA，且直链有时效：失败换下一个候选，全失败再报错。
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
}
