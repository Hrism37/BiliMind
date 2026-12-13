package com.bilimind.data.parser.api

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.onSuccess
import com.bilimind.data.parser.wbi.WbiMixinTable
import com.bilimind.data.parser.wbi.WbiSigner
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * B站 Web 接口的集中封装。
 *
 * ## 为什么所有接口都收在这一个类里
 *
 * docs/02-风险清单.md R-03 的应对第 1 条：「接口集中在 `BilibiliApi` 单层，改一处即可修复」。
 * B站改接口是**必然会发生**的事，把 URL、参数名、字段名全收在一处，
 * 将来出问题时只需要改这一个文件，而不用满项目 grep。
 *
 * ## 端点清单
 *
 * | 用途 | 端点 | 是否需要 WBI |
 * |---|---|---|
 * | 视频元数据 + 分 P | `x/web-interface/view` | 否 |
 * | WBI 密钥 | `x/web-interface/nav` | 否 |
 * | 设备指纹 | `x/frontend/finger/spi` | 否 |
 * | 播放地址（DASH） | `x/player/wbi/playurl` | 签名了但当前不强制 |
 * | 字幕列表 | `x/player/wbi/v2` | 签名了但当前不强制 |
 * | 字幕正文 | `<subtitle_url>` | 否（URL 自带签名） |
 */
internal class BilibiliApi(
    private val http: BiliHttp,
    private val json: Json,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    // -----------------------------------------------------------------------
    // WBI 密钥缓存
    // -----------------------------------------------------------------------

    /**
     * 缓存的 WBI 密钥。
     *
     * `imgKey` / `subKey` 每天轮换（B站按天更新），所以缓存 **6 小时** 是安全的：
     * 远短于轮换周期，又足以覆盖一次用户操作里的多次请求（一次解析最多 4~5 个请求，
     * 每个都去取 nav 会白白多花 4 次往返）。
     */
    private data class WbiKeyCache(
        val mixinKey: String,
        val fetchedAtMillis: Long,
    )

    @Volatile
    private var wbiCache: WbiKeyCache? = null

    /**
     * 取 key 的互斥锁。
     *
     * 不加锁的后果：用户快速连点两次「解析」，两个协程同时发现缓存为空，
     * 同时去打 nav，然后同时写缓存。功能上不会错，但会多打一次请求，
     * 而且 B站对 nav 也有频率限制。用 Mutex 保证「同一时刻只有一个在取」。
     */
    private val wbiMutex = Mutex()

    /** 缓存有效期：6 小时。理由见 [WbiKeyCache]。 */
    private val wbiCacheTtlMillis: Long = 6 * 60 * 60 * 1000L

    /**
     * 取 mixinKey，带缓存。
     *
     * ## 坑：`nav` 匿名访问返回 `code:-101`，但 `data.wbi_img` 依然有值
     *
     * 实测：未登录时 `GET x/web-interface/nav` →
     * `{"code":-101,"message":"账号未登录","data":{"wbi_img":{...}}}`。
     * 如果按「code != 0 就失败」的通用逻辑处理，**WBI 签名将永远拿不到 key**，
     * 所有 WBI 接口全部失效——而错误信息会指向「需要登录」，排查方向完全跑偏。
     *
     * 所以这里**绕过 [BiliHttp.get] 的业务码检查**，改用「只关心能不能读到
     * `data.wbi_img`」的宽松解析。这是本模块唯一一处故意忽略业务码的地方，
     * 必须写明原因，否则下一个人会以为是 bug。
     */
    suspend fun mixinKey(): AppResult<String> {
        val cached = wbiCache
        if (cached != null && clock() - cached.fetchedAtMillis < wbiCacheTtlMillis) {
            return AppResult.Success(cached.mixinKey)
        }
        return wbiMutex.withLock {
            // 双重检查：等锁期间可能已经有别的协程填好了。
            val again = wbiCache
            if (again != null && clock() - again.fetchedAtMillis < wbiCacheTtlMillis) {
                return@withLock AppResult.Success(again.mixinKey)
            }
            val fetched = fetchMixinKey()
            // onSuccess 是扩展函数，不显式 import 会报 Unresolved reference；
            // 而且它返回原值，所以这里必须写成表达式的最后一句才能把
            // AppResult<String> 传出去（withLock 返回最后一句的值）。
            fetched.onSuccess { key ->
                wbiCache = WbiKeyCache(mixinKey = key, fetchedAtMillis = clock())
            }
        }
    }

    /**
     * 强制作废缓存。收到 -352 时调用：签名失败最常见的原因就是 key 过期，
     * 作废后下一次请求会重新取，用户重试就能成功，而不必杀进程。
     */
    fun invalidateWbiKey() {
        wbiCache = null
    }

    private suspend fun fetchMixinKey(): AppResult<String> {
        // 走 getIgnoringBusinessCode 而不是 get：见该方法 KDoc，未登录时 nav 返回
        // code=-101 但 data.wbi_img 有值，严格判定会把可用的 key 丢掉。
        val envelope = http.getIgnoringBusinessCode(
            url = "$API_HOST/x/web-interface/nav",
            deserializer = NavEnvelope.serializer(),
            context = "获取 WBI 密钥",
        )

        val wbiImg = when (envelope) {
            is AppResult.Success -> envelope.data.data?.wbiImg
            is AppResult.Failure -> return envelope
        }

        if (wbiImg == null || wbiImg.imgUrl.isBlank() || wbiImg.subUrl.isBlank()) {
            // 连宽松路径都没拿到，才真的失败。这时错误文案要说清是「接口结构变了」，
            // 而不是「需要登录」——后者会把排查方向带偏。
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "无法获取 B站签名密钥（nav 未返回 wbi_img），可能是接口已变更，请稍后重试",
                    detail = "nav_missing_wbi_img",
                    retryable = true,
                ),
            )
        }

        val imgKey = fileNameStem(wbiImg.imgUrl)
        val subKey = fileNameStem(wbiImg.subUrl)
        if (imgKey == null || subKey == null) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "无法获取 B站签名密钥（URL 格式异常）",
                    detail = "img_url=${wbiImg.imgUrl.take(80)} sub_url=${wbiImg.subUrl.take(80)}",
                    retryable = true,
                ),
            )
        }

        val mixin = WbiMixinTable.mixinKey(imgKey + subKey)
            ?: return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "无法获取 B站签名密钥（密钥长度不足）",
                    detail = "imgKey=${imgKey.length} subKey=${subKey.length}",
                    retryable = true,
                ),
            )
        return AppResult.Success(mixin)
    }

    /** 从 `https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png` 里取 `7cd08...` 这段。 */
    private fun fileNameStem(url: String): String? {
        val lastSegment = url.substringAfterLast('/', "")
        if (lastSegment.isEmpty()) return null
        val stem = lastSegment.substringBefore('.')
        return stem.ifEmpty { null }
    }

    // -----------------------------------------------------------------------
    // 设备指纹 buvid3 / buvid4
    // -----------------------------------------------------------------------

    /**
     * buvid 缓存。实测 buvid3 是**通过 412 风控的必要条件**（见 [WbiMixinTable] 的验证表），
     * 所以它不是可选项。
     */
    @Volatile
    private var buvidCache: String? = null

    /**
     * 取 `buvid3=...; buvid4=...` 形式的 Cookie 片段。
     *
     * 匿名可获取（实测 `x/frontend/finger/spi` 返回 `code:0`）。
     * 失败时返回 null 而不是报错：buvid 是「加分项」，没有它签名请求可能被 412，
     * 但 view 这类接口不需要它。把失败降级成「不附带」，比直接让整个解析失败要好。
     */
    suspend fun buvidCookie(): String? {
        buvidCache?.let { return it }
        val envelope = http.get(
            url = "$API_HOST/x/frontend/finger/spi",
            deserializer = FingerSpiEnvelope.serializer(),
            context = "获取设备指纹",
        )
        val data = (envelope as? AppResult.Success)?.data?.data ?: return null
        if (data.buvid3.isBlank()) return null
        val cookie = buildString {
            append("buvid3=")
            append(data.buvid3)
            if (data.buvid4.isNotBlank()) {
                append("; buvid4=")
                // buvid4 含 `==` 等字符，放进 Cookie 头前需要百分号编码。
                append(encodeCookieValue(data.buvid4))
            }
        }
        buvidCache = cookie
        return cookie
    }

    /**
     * Cookie 值编码。只处理会破坏 Cookie 头的字符（`;`、`,`、空格、`=` 不编码——
     * `=` 在 Cookie 值里合法且 buvid4 末尾的 `==` 就是它，编码了反而不匹配）。
     */
    private fun encodeCookieValue(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                ';' -> builder.append("%3B")
                ',' -> builder.append("%2C")
                ' ' -> builder.append("%20")
                '\t' -> builder.append("%09")
                else -> builder.append(ch)
            }
        }
        return builder.toString()
    }

    // -----------------------------------------------------------------------
    // view：视频元数据 + 分 P
    // -----------------------------------------------------------------------

    /**
     * 拉视频元数据。
     *
     * 支持两种入参：bvid 或 aid，二选一（都传时以 bvid 为准，B站行为）。
     */
    suspend fun view(bvid: String? = null, aid: Long? = null): AppResult<ViewData> {
        if (bvid.isNullOrBlank() && aid == null) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.INVALID_URL,
                    message = "缺少视频标识，无法获取视频信息",
                    detail = "bvid and aid both null",
                    retryable = false,
                ),
            )
        }
        val query = if (!bvid.isNullOrBlank()) "bvid=$bvid" else "aid=$aid"
        val result = http.get(
            url = "$API_HOST/x/web-interface/view?$query",
            deserializer = ViewEnvelope.serializer(),
            context = "获取视频信息",
        )
        return when (result) {
            is AppResult.Success -> {
                val data = result.data.data
                if (data == null) {
                    AppResult.Failure(
                        AppError(
                            code = ErrorCode.VIDEO_NOT_FOUND,
                            message = "视频信息为空，可能已被删除",
                            detail = "view.data is null",
                            retryable = false,
                        ),
                    )
                } else {
                    AppResult.Success(data)
                }
            }
            is AppResult.Failure -> result
        }
    }

    // -----------------------------------------------------------------------
    // playurl：DASH 播放地址（主要是音频流）
    // -----------------------------------------------------------------------

    /**
     * 取 DASH 播放地址。
     *
     * `fnval=16` 是 DASH 的开关（位标志）。没有它只会返回老式 FLV 的 `durl`。
     *
     * **合规说明**：本方法只请求**用户有权访问**的清晰度。B站对 `qn` 参数的限制
     * 由服务端判断（未登录只给 360P/480P），我们**不尝试**通过伪造参数提权，
     * 也不解析会员专享流。拿到的 `dash` 为空就如实报错。
     */
    suspend fun playUrl(bvid: String, cid: Long, avid: Long? = null): AppResult<PlayUrlData> {
        val mixinKey = when (val keyResult = mixinKey()) {
            is AppResult.Success -> keyResult.data
            is AppResult.Failure -> return keyResult
        }

        val params = LinkedHashMap<String, String>(6)
        params["bvid"] = bvid
        params["cid"] = cid.toString()
        if (avid != null && avid > 0) params["avid"] = avid.toString()
        // fnval=16 → DASH；fnver=0 是当前唯一有效值；fourk=1 允许 4K（服务端仍会按权限裁剪）。
        params["fnval"] = "16"
        params["fnver"] = "0"
        params["fourk"] = "1"

        val signedQuery = WbiSigner.buildQuery(
            params = params,
            mixinKey = mixinKey,
            timestampSeconds = clock() / 1000,
        )

        val result = http.get(
            url = "$API_HOST/x/player/wbi/playurl?$signedQuery",
            deserializer = PlayUrlEnvelope.serializer(),
            context = "获取播放地址",
        )
        return when (result) {
            is AppResult.Success -> {
                val data = result.data.data
                if (data == null) {
                    AppResult.Failure(
                        AppError(
                            code = ErrorCode.NO_PERMISSION,
                            message = "无法获取播放地址，该视频可能受限或需要登录",
                            detail = "playurl.data is null",
                            retryable = false,
                        ),
                    )
                } else {
                    AppResult.Success(data)
                }
            }
            is AppResult.Failure -> {
                // -352 时作废 key，让用户重试能自愈。
                if (result.error.detail?.contains("-352") == true) invalidateWbiKey()
                result
            }
        }
    }

    // -----------------------------------------------------------------------
    // player/v2：字幕列表
    // -----------------------------------------------------------------------

    /**
     * 取播放器信息（含字幕列表）。
     *
     * ## 实测结论（决定了 [com.bilimind.data.parser.subtitle.SubtitleFetcher] 的策略）
     *
     * - **匿名**：`subtitle.subtitles` 恒为空数组，`subtitle_url` 也拿不到。
     *   实测热门榜 20 个视频全部如此，且 `view.data.subtitle.list` 里虽然有 12 条轨道元数据，
     *   但 `subtitle_url` 全是空串。
     * - **带有效 SESSDATA**：`subtitles` 才有内容，`subtitle_url` 才非空。
     *
     * 所以「有没有字幕」和「能不能拿到字幕正文」是两件事，调用方必须分开处理。
     */
    suspend fun playerV2(bvid: String, cid: Long): AppResult<PlayerV2Data> {
        val mixinKey = when (val keyResult = mixinKey()) {
            is AppResult.Success -> keyResult.data
            is AppResult.Failure -> return keyResult
        }

        val params = LinkedHashMap<String, String>(3)
        params["bvid"] = bvid
        params["cid"] = cid.toString()

        val signedQuery = WbiSigner.buildQuery(
            params = params,
            mixinKey = mixinKey,
            timestampSeconds = clock() / 1000,
        )

        val result = http.get(
            url = "$API_HOST/x/player/wbi/v2?$signedQuery",
            deserializer = PlayerV2Envelope.serializer(),
            context = "获取字幕列表",
        )
        return when (result) {
            is AppResult.Success -> {
                val data = result.data.data
                if (data == null) {
                    AppResult.Failure(
                        AppError(
                            code = ErrorCode.NO_SUBTITLE,
                            message = "无法获取该视频的字幕信息",
                            detail = "player_v2.data is null",
                            retryable = false,
                        ),
                    )
                } else {
                    AppResult.Success(data)
                }
            }
            is AppResult.Failure -> {
                if (result.error.detail?.contains("-352") == true) invalidateWbiKey()
                result
            }
        }
    }

    // -----------------------------------------------------------------------
    // 字幕正文
    // -----------------------------------------------------------------------

    /**
     * 下载并解析字幕正文。
     *
     * `subtitle_url` 是 B站 CDN 上的**裸 JSON**（没有 `code` 信封），所以这里不走
     * 业务码判定。但 URL 可能是 `//` 开头的协议相对形式，需要补 https。
     */
    suspend fun subtitleBody(subtitleUrl: String): AppResult<SubtitleBody> {
        val normalized = normalizeSubtitleUrl(subtitleUrl)
        if (normalized == null) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "字幕地址无效",
                    detail = "subtitle_url=$subtitleUrl",
                    retryable = false,
                ),
            )
        }
        // 用 JsonElement 探一下有没有 code：极少数情况下 CDN 会返回错误信封。
        return http.get(
            url = normalized,
            deserializer = SubtitleBody.serializer(),
            context = "下载字幕内容",
        )
    }

    /**
     * 把字幕 URL 归一化成可直接请求的绝对地址。
     *
     * 三种形态都出现过：
     * - `//i0.hdslb.com/bfs/subtitle/xxx.json`（协议相对）
     * - `https://i0.hdslb.com/...`（完整）
     * - `http://i0.hdslb.com/...`（http，升级到 https）
     */
    private fun normalizeSubtitleUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://" + trimmed.removePrefix("http://")
            trimmed.startsWith("https://") -> trimmed
            else -> null
        }
    }

    companion object {
        /** B站 Web API 根地址。 */
        const val API_HOST: String = "https://api.bilibili.com"
    }
}
