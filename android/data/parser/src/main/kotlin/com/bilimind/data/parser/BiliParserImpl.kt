package com.bilimind.data.parser

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.data.parser.api.AnonymousCookieProvider
import com.bilimind.data.parser.api.BiliHttp
import com.bilimind.data.parser.api.BilibiliApi
import com.bilimind.data.parser.api.CookieProvider
import com.bilimind.data.parser.api.DashAudio
import com.bilimind.data.parser.api.PlayUrlData
import com.bilimind.data.parser.api.ViewData
import com.bilimind.data.parser.link.DirectMediaLink
import com.bilimind.data.parser.link.DirectMediaLinkParser
import com.bilimind.data.parser.link.LinkParseResult
import com.bilimind.data.parser.link.LinkParser
import com.bilimind.data.parser.link.LinkResolver
import com.bilimind.data.parser.subtitle.SubtitleFetcher
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

/** 进程内直链缓存上限：超过后整体清空，避免长时间运行占用内存。 */
private const val MAX_DIRECT_LINK_CACHE = 128

/**
 * [BiliParser] 的默认实现。
 *
 * ## 依赖全部从构造函数进来
 *
 * 没有单例、没有 `object`、没有 `by lazy { HttpClientFactory.bilibili }`。
 * 这样：
 * - 单测能塞假 client / 假 Cookie / 固定时钟；
 * - 组合根（`AppGraph`）能显式看到依赖关系；
 * - 将来要换 HTTP 栈（比如加缓存层）不用改这个类。
 *
 * 默认值只是**方便组合根**，不是隐藏依赖：`client = HttpClientFactory.bilibili`
 * 保证全应用共用同一个连接池（自己 `OkHttpClient()` 会多建一套线程池，
 * 且丢掉 UA/Referer 拦截器——B站接口没有 Referer 会被风控）。
 *
 * ## 并发
 *
 * 所有方法都是 `suspend` 且内部把阻塞 IO 切到 [AppDispatchers.io]。
 * 调用方可以在 `viewModelScope` 里直接调，不需要自己包 `withContext`。
 *
 * @param client 必须是 [HttpClientFactory.bilibili]（已带 UA + Referer + 脱敏日志）
 * @param dispatchers 调度器，默认 [DefaultAppDispatchers]
 * @param cookieProvider 用户 Cookie 来源，默认匿名（不内置任何 Cookie）
 * @param clock 时钟，默认系统时间；单测固定它来验证 `fetchedAt`
 */
class BiliParserImpl(
    client: OkHttpClient = HttpClientFactory.bilibili,
    dispatchers: AppDispatchers = DefaultAppDispatchers,
    cookieProvider: CookieProvider = AnonymousCookieProvider,
    private val clock: () -> Long = System::currentTimeMillis,
) : BiliParser {

    /**
     * JSON 配置。
     *
     * - `ignoreUnknownKeys`：B站随时加字段，不加这个每次加字段都会崩；
     * - `coerceInputValues`：字段是 `null` 时用默认值（B站会把本该是数组的字段
     *   下发成 `null`，实测出现过）；
     * - `explicitNulls = false`：解析时把缺省当默认值，不要求字段必须出现。
     *
     * 与 `data:llm` 里 `WorkBuddyEnvelope` 的配置保持一致，避免两个模块
     * 对同一份 JSON 有两种理解。
     */
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val http: BiliHttp = BiliHttp(
        client = client,
        json = json,
        cookieProvider = cookieProvider,
        ioDispatcher = dispatchers.io,
    )

    private val api: BilibiliApi = BilibiliApi(
        http = http,
        json = json,
        clock = clock,
    )

    private val linkResolver: LinkResolver = LinkResolver(
        client = client,
        clock = clock,
    )

    private val subtitleFetcher: SubtitleFetcher = SubtitleFetcher(
        api = api,
        cookieProvider = cookieProvider,
    )

    private val io = dispatchers.io

    /**
     * 直链解析结果缓存：`VideoInfo` 没有 url 字段，直链地址暂存在 `desc` 里；
     * 转写时 `resolveAudioUrl` 需要拿到原始 URL，所以同一进程内按 bvid 记住最近解析的直链。
     * 进程重启后缓存失效，调用方需用 `desc` 重新调用 [resolve] 填充。
     */
    private val directLinks = ConcurrentHashMap<String, DirectMediaLink>()

    // -----------------------------------------------------------------------
    // resolve
    // -----------------------------------------------------------------------

    override suspend fun resolve(rawInput: String): AppResult<VideoInfo> = withContext(io) {
        // 先判断非 B站 http/https 直链：避免直链路径里恰好出现 av123/BVxxx 时被后面的
        // 裸 BV/av 正则误当 B站引用；B站主站与 b23.tv 会被 DirectMediaLinkParser 拒绝。
        val direct = DirectMediaLinkParser.parse(rawInput)
        if (direct != null) {
            rememberDirectLink(direct)
            return@withContext AppResult.Success(direct.toVideoInfo(clock()))
        }
        when (val parsed = LinkParser.parse(rawInput)) {
            is LinkParseResult.Nothing -> {
                AppResult.Failure(
                    AppError(
                        code = ErrorCode.INVALID_URL,
                        message = "没有识别到 B站或直链音视频地址，请粘贴视频地址、BV 号或 av 号",
                        detail = "no_bv_no_av_no_direct_url input_len=${rawInput.length}",
                        retryable = false,
                    ),
                )
            }

            is LinkParseResult.Bvid -> resolveByBvid(parsed.bvid)

            is LinkParseResult.Aid -> resolveByAid(parsed.aid)

            is LinkParseResult.ShortLink -> {
                when (val followed = linkResolver.resolveShortLink(parsed.url)) {
                    is AppResult.Failure -> followed
                    is AppResult.Success -> {
                        // 跳转落地后再走一遍 LinkParser。落地 URL 可能仍带 ?p=，
                        // 但 resolve 返回的是整条视频信息，分 P 由上层用 page 参数选，
                        // 所以这里忽略 page（VideoInfo 里本来就含全部 parts）。
                        when (val again = LinkParser.parse(followed.data)) {
                            is LinkParseResult.Bvid -> resolveByBvid(again.bvid)
                            is LinkParseResult.Aid -> resolveByAid(again.aid)
                            is LinkParseResult.ShortLink -> AppResult.Failure(
                                AppError(
                                    code = ErrorCode.SHORT_URL_FAILED,
                                    message = "短链跳转后仍是短链，可能已失效",
                                    detail = "short_link_loop code=${again.code}",
                                    retryable = false,
                                ),
                            )
                            is LinkParseResult.Nothing -> AppResult.Failure(
                                AppError(
                                    code = ErrorCode.INVALID_URL,
                                    message = "短链跳转后的地址不是 B站视频页",
                                    detail = "resolved_to_non_video host=${LinkParser.hostOf(followed.data)}",
                                    retryable = false,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun resolveByBvid(bvid: String): AppResult<VideoInfo> =
        when (val view = api.view(bvid = bvid)) {
            is AppResult.Success -> AppResult.Success(view.data.toVideoInfo(clock()))
            is AppResult.Failure -> view
        }

    /**
     * 用 aid 解析。
     *
     * `view` 接口本身就接受 `aid` 参数，所以**不需要**先做「aid → bvid」的额外
     * 跳转（那会多一次往返）。响应里会带回 bvid，填进 [VideoInfo] 即可。
     */
    private suspend fun resolveByAid(aid: Long): AppResult<VideoInfo> =
        when (val view = api.view(aid = aid)) {
            is AppResult.Success -> AppResult.Success(view.data.toVideoInfo(clock()))
            is AppResult.Failure -> view
        }

    // -----------------------------------------------------------------------
    // 字幕
    // -----------------------------------------------------------------------

    override suspend fun fetchSubtitleTracks(
        bvid: String,
        cid: Long,
    ): AppResult<List<SubtitleTrack>> = withContext(io) {
        if (cid <= 0L) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "缺少分 P 标识，无法查询字幕",
                    detail = "cid=$cid",
                    retryable = false,
                ),
            )
        }
        if (DirectMediaLinkParser.isDirectVideoId(bvid)) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "直链音视频没有字幕轨",
                    detail = "direct_link_no_subtitle",
                    retryable = false,
                ),
            )
        }
        subtitleFetcher.fetchTracks(bvid, cid)
    }

    override suspend fun fetchSubtitleContent(
        bvid: String,
        cid: Long,
        track: SubtitleTrack,
    ): AppResult<Transcript> = withContext(io) {
        subtitleFetcher.fetchTranscript(bvid, cid, track)
    }

    // -----------------------------------------------------------------------
    // 音频（ASR 兜底）
    // -----------------------------------------------------------------------

    override suspend fun resolveAudioUrl(
        bvid: String,
        cid: Long,
    ): AppResult<AudioStream> = withContext(io) {
        if (cid <= 0L) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "缺少分 P 标识，无法获取音频地址",
                    detail = "cid=$cid",
                    retryable = false,
                ),
            )
        }
        if (DirectMediaLinkParser.isDirectVideoId(bvid)) {
            val direct = directLinks[bvid]
                ?: return@withContext AppResult.Failure(
                    AppError(
                        code = ErrorCode.AUDIO_EXTRACT_FAILED,
                        message = "直链地址已失效或应用已重启，请重新解析该直链",
                        detail = "direct_link_not_cached",
                        retryable = true,
                    ),
                )
            return@withContext AppResult.Success(
                AudioStream(
                    urls = listOf(direct.url),
                    bandwidth = 0L,
                    mimeType = direct.mimeType,
                    codecs = "",
                    qualityId = 0,
                    durationMs = 0L,
                ),
            )
        }

        val playUrl = when (val result = api.playUrl(bvid = bvid, cid = cid)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> return@withContext result
        }

        val dash = playUrl.dash
        if (dash == null || dash.audio.isEmpty()) {
            // 没有 DASH 音频有两种可能：视频本身无音轨，或权限不足。
            // 用 rights 之外的信号判断：durl 非空说明是老接口回退，也救不了 ASR。
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "该视频没有可用的音频流（可能无音轨或需要更高权限）",
                    detail = "dash=${dash != null} audio_count=${dash?.audio?.size ?: 0} " +
                        "durl_count=${playUrl.durl.size} quality=${playUrl.quality}",
                    retryable = false,
                ),
            )
        }

        // 选码率最高的一条：ASR 对音频质量敏感，而且 30280(192K) 的体积
        // 对手机下载来说完全可接受。这里**不**优先选最低码率——省下的流量
        // 换来的识别率下降不划算。
        val best = dash.audio.maxByOrNull { it.bandwidth } ?: dash.audio.first()
        val stream = best.toAudioStream(fallbackDurationMs = playUrl.fallbackDurationMs())
        AppResult.Success(stream)
    }

    private fun rememberDirectLink(link: DirectMediaLink) {
        synchronized(directLinks) {
            if (directLinks.size >= MAX_DIRECT_LINK_CACHE && !directLinks.containsKey(link.videoId)) {
                directLinks.clear()
            }
            directLinks[link.videoId] = link
        }
    }

    // -----------------------------------------------------------------------
    // 映射
    // -----------------------------------------------------------------------

    /**
     * `view` 响应 → 领域模型。
     *
     * 单位转换只在这一处发生：B站的 `duration` 是**秒**，本项目统一用**毫秒**。
     * 散落在多处转换是单位 bug 的经典来源。
     */
    private fun ViewData.toVideoInfo(now: Long): VideoInfo {
        val mappedParts: List<VideoPart> = pages.map { page ->
            VideoPart(
                cid = page.cid,
                page = page.page,
                title = page.part,
                durationMs = page.duration.coerceAtLeast(0) * 1000L,
            )
        }.normalizedParts()

        // 多 P 视频的 pages 不会为空；单 P 视频理论上 pages 也有一条，但万一
        // 接口裁剪掉了，用整条视频的 duration 造一个占位 P，避免上层拿到空列表
        // 后无从下手（没有任何 cid 就既不能取字幕也不能取音频）。
        val effectiveParts = if (mappedParts.isEmpty()) {
            listOf(
                VideoPart(
                    cid = 0L,
                    page = 1,
                    title = title,
                    durationMs = duration.coerceAtLeast(0) * 1000L,
                ),
            )
        } else {
            mappedParts
        }

        return VideoInfo(
            bvid = bvid,
            aid = aid,
            title = title,
            ownerName = owner.name,
            // 封面 URL 实测是 `http://`，统一升级到 https 避免 Android 9+ 的
            // cleartext 限制导致图片加载失败。
            coverUrl = pic.takeIf { it.isNotBlank() }?.upgradeToHttps(),
            desc = desc,
            durationMs = duration.coerceAtLeast(0) * 1000L,
            parts = effectiveParts,
            // 字幕轨在这里**故意留空**：匿名下 view 的 subtitle_url 全是空串，
            // 放进去会让上层以为「有字幕可用」。真正的轨道由 fetchSubtitleTracks
            // 在判断过 Cookie 之后给出。
            subtitleTracks = emptyList(),
            fetchedAt = now,
            sourceNote = "Bilibili Web API",
        )
    }

    private fun String.upgradeToHttps(): String =
        if (startsWith("http://")) "https://" + removePrefix("http://") else this

    private fun PlayUrlData.fallbackDurationMs(): Long {
        if (timelength > 0L) return timelength
        val dashDuration = dash?.duration ?: 0
        return dashDuration.coerceAtLeast(0) * 1000L
    }

    private fun DashAudio.toAudioStream(fallbackDurationMs: Long): AudioStream {
        val candidates = ArrayList<String>(1 + backupUrls.size)
        if (baseUrl.isNotBlank()) candidates.add(baseUrl)
        for (url in backupUrls) {
            if (url.isNotBlank()) candidates.add(url)
        }
        return AudioStream(
            urls = candidates,
            bandwidth = bandwidth,
            mimeType = mimeType,
            codecs = codecs,
            qualityId = id,
            durationMs = fallbackDurationMs,
        )
    }
}
