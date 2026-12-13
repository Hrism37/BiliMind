package com.bilimind.data.parser.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * B站 Web 接口的响应 DTO。
 *
 * ## 防御式设计原则（docs/02-风险清单.md R-03 要求）
 *
 * B站字段会**静默改名、静默变 null、静默消失**。所以这里：
 * - **每个字段都有默认值**，配合 `coerceInputValues = true`，null → 默认值，不崩；
 * - **不使用 `!!`**，取值一律走可空安全路径；
 * - 列表字段默认 `emptyList()`，缺字段等价于空列表，而不是 NPE；
 * - 只声明真正用到的字段，配合 `ignoreUnknownKeys = true`，B站加字段不会炸。
 *
 * ## 字段类型依据（已用真实响应核对，非猜测）
 *
 * - `id` / `aid` / `mid` 是 **Long**：字幕 `id` 实测 `42553898841407491` 已超 Int。
 * - `duration` 是**秒**（Int），转毫秒由上层负责，DTO 不做单位转换。
 * - `is_lock` / `allow_submit` 是 Boolean。
 *
 * ## 注意：这些类全部 `internal`
 *
 * 它们对应 B站的**线缆格式**，不是我们的领域模型。暴露到模块外会让上层
 * 直接依赖 B站字段名，将来改名时要改一圈。对外只暴露 `BiliParser` 的领域类型。
 */

// ---------------------------------------------------------------------------
// 通用外层信封
// ---------------------------------------------------------------------------

/**
 * 大部分 B站接口的外层信封。
 *
 * **关键坑**：业务错误码在 body 的 `code` 里，HTTP 状态码仍然是 200。
 * 实测 `view?bvid=BV1xx411c7mZ`（不存在）→ HTTP 200 + `{"code":-404,"message":"啥都木有"}`。
 * 所以**绝不能只看 `isSuccessful`**，必须读 `code`。
 */
@Serializable
internal data class ViewEnvelope(
    val code: Int = -1,
    val message: String = "",
    val ttl: Int? = null,
    val data: ViewData? = null,
)

@Serializable
internal data class PlayUrlEnvelope(
    val code: Int = -1,
    val message: String = "",
    val data: PlayUrlData? = null,
)

@Serializable
internal data class PlayerV2Envelope(
    val code: Int = -1,
    val message: String = "",
    val data: PlayerV2Data? = null,
)

@Serializable
internal data class NavEnvelope(
    val code: Int = -1,
    val message: String = "",
    val data: NavData? = null,
)

/**
 * `x/frontend/finger/spi` 的信封。
 *
 * 这个接口返回的 `b_3` / `b_4` 就是 `buvid3` / `buvid4`，可以匿名获取。
 * 实测匿名调用返回 `{"code":0,"data":{"b_3":"...infoc","b_4":"...=="},"message":"ok"}`。
 */
@Serializable
internal data class FingerSpiEnvelope(
    val code: Int = -1,
    val message: String = "",
    val data: FingerSpiData? = null,
)

@Serializable
internal data class FingerSpiData(
    @SerialName("b_3") val buvid3: String = "",
    @SerialName("b_4") val buvid4: String = "",
)

// ---------------------------------------------------------------------------
// view 接口
// ---------------------------------------------------------------------------

@Serializable
internal data class ViewData(
    val bvid: String = "",
    val aid: Long = 0L,
    val videos: Int = 0,
    val title: String = "",
    val desc: String = "",
    /** 秒。整条视频的总时长（多 P 时是所有 P 之和）。 */
    val duration: Int = 0,
    val pic: String = "",
    val owner: ViewOwner = ViewOwner(),
    val pages: List<ViewPage> = emptyList(),
    val subtitle: ViewSubtitle = ViewSubtitle(),
    val rights: ViewRights = ViewRights(),
)

@Serializable
internal data class ViewOwner(
    val mid: Long = 0L,
    val name: String = "",
    val face: String = "",
)

@Serializable
internal data class ViewPage(
    val cid: Long = 0L,
    val page: Int = 0,
    val part: String = "",
    /** 秒。 */
    val duration: Int = 0,
)

@Serializable
internal data class ViewSubtitle(
    @SerialName("allow_submit") val allowSubmit: Boolean = false,
    val list: List<ViewSubtitleItem> = emptyList(),
)

/**
 * `view.data.subtitle.list[]` 里的一条字幕轨。
 *
 * ## 实测结论（重要）
 *
 * **匿名访问 `view` 就能拿到字幕轨元数据**（实测某个视频返回 12 条：
 * zh-CN / zh-Hans / zh-Hant / zh-HK / en-US / ja / ko / de-DE / ru / iw / ca / ase），
 * 但 **`subtitle_url` 全部是空字符串**。
 *
 * 也就是说：**「有没有字幕」匿名可知，「字幕正文在哪」必须登录。**
 * 这跟 `player/wbi/v2` 的 `subtitles` 恒空是两件不同的事，不要混淆。
 */
@Serializable
internal data class ViewSubtitleItem(
    val id: Long = 0L,
    val lan: String = "",
    @SerialName("lan_doc") val lanDoc: String = "",
    /** 实测匿名下为空串；带有效 SESSDATA 时才有值。 */
    @SerialName("subtitle_url") val subtitleUrl: String = "",
    @SerialName("is_lock") val isLock: Boolean = false,
    /**
     * 0 = 非 AI，其它值 = AI 相关状态。
     *
     * 判 AI 字幕**不能只看这个字段**：实测人工字幕也是 0，而 AI 字幕的 `lan`
     * 通常以 `ai-` 开头（如 `ai-zh`）。上层用 `lan` 前缀 + `aiType` 联合判断。
     */
    @SerialName("ai_type") val aiType: Int = 0,
)

/**
 * `rights` 里的付费/受限标志。
 *
 * **合规红线**：这些字段只用于**告知用户"该视频需要付费/大会员"**，
 * 绝不用于绕过。看到 `pay != 0` 之类的标志，正确做法是提示用户，
 * 而不是去猜播放地址。
 */
@Serializable
internal data class ViewRights(
    /** 1 = 付费（大会员/充电等）。 */
    val pay: Int = 0,
    /** 1 = 承包/付费观看。 */
    @SerialName("arc_pay") val arcPay: Int = 0,
    /** 1 = 大会员专享。 */
    val bp: Int = 0,
    /** 1 = 允许下载。 */
    val download: Int = 0,
    /** 1 = 电影/影视。 */
    val movie: Int = 0,
)

// ---------------------------------------------------------------------------
// playurl 接口（DASH）
// ---------------------------------------------------------------------------

@Serializable
internal data class PlayUrlData(
    val quality: Int = 0,
    val dash: DashData? = null,
    /** 老接口的 durl（非 DASH）。我们优先 DASH，但保留字段以便降级。 */
    val durl: List<DurlItem> = emptyList(),
    /** 秒。 */
    val timelength: Long = 0L,
)

@Serializable
internal data class DashData(
    val duration: Int = 0,
    val video: List<DashVideo> = emptyList(),
    val audio: List<DashAudio> = emptyList(),
    val dolby: DashDolby? = null,
    val flac: DashFlac? = null,
)

@Serializable
internal data class DashAudio(
    /** 音频码率档：30216(64K) / 30232(132K) / 30280(192K) / 30250(杜比) / 30251(Hi-Res)。 */
    val id: Int = 0,
    @SerialName("baseUrl") val baseUrlA: String = "",
    @SerialName("base_url") val baseUrlB: String = "",
    @SerialName("backupUrl") val backupUrlA: List<String> = emptyList(),
    @SerialName("backup_url") val backupUrlB: List<String> = emptyList(),
    val bandwidth: Long = 0L,
    val codecid: Int = 0,
    val codecs: String = "",
    @SerialName("mimeType") val mimeTypeA: String = "",
    @SerialName("mime_type") val mimeTypeB: String = "",
    val width: Int = 0,
    val height: Int = 0,
) {
    /**
     * 实测 B站**同时**下发 `baseUrl` 和 `base_url`（camelCase 与 snake_case 并存）。
     * 这里做兼容取值，避免哪天只留一个就全空。
     */
    val baseUrl: String get() = baseUrlA.ifEmpty { baseUrlB }

    val backupUrls: List<String> get() = backupUrlA.ifEmpty { backupUrlB }

    val mimeType: String get() = mimeTypeA.ifEmpty { mimeTypeB }
}

@Serializable
internal data class DashVideo(
    val id: Int = 0,
    @SerialName("baseUrl") val baseUrlA: String = "",
    @SerialName("base_url") val baseUrlB: String = "",
    @SerialName("backupUrl") val backupUrlA: List<String> = emptyList(),
    @SerialName("backup_url") val backupUrlB: List<String> = emptyList(),
    val bandwidth: Long = 0L,
    val codecid: Int = 0,
    val codecs: String = "",
    @SerialName("mimeType") val mimeTypeA: String = "",
    @SerialName("mime_type") val mimeTypeB: String = "",
    val width: Int = 0,
    val height: Int = 0,
    @SerialName("frameRate") val frameRateA: String = "",
    @SerialName("frame_rate") val frameRateB: String = "",
) {
    val baseUrl: String get() = baseUrlA.ifEmpty { baseUrlB }

    val backupUrls: List<String> get() = backupUrlA.ifEmpty { backupUrlB }

    val mimeType: String get() = mimeTypeA.ifEmpty { mimeTypeB }

    val frameRate: String get() = frameRateA.ifEmpty { frameRateB }
}

@Serializable
internal data class DashDolby(
    val type: Int = 0,
    val audio: List<DashAudio>? = null,
)

@Serializable
internal data class DashFlac(
    val display: Boolean = false,
    val audio: DashAudio? = null,
)

@Serializable
internal data class DurlItem(
    val order: Int = 0,
    val length: Long = 0L,
    val size: Long = 0L,
    val url: String = "",
    @SerialName("backup_url") val backupUrl: List<String> = emptyList(),
)

// ---------------------------------------------------------------------------
// player/v2 接口（字幕）
// ---------------------------------------------------------------------------

@Serializable
internal data class PlayerV2Data(
    val aid: Long = 0L,
    val bvid: String = "",
    val cid: Long = 0L,
    val subtitle: PlayerV2Subtitle = PlayerV2Subtitle(),
)

@Serializable
internal data class PlayerV2Subtitle(
    @SerialName("allow_submit") val allowSubmit: Boolean = false,
    val lan: String = "",
    @SerialName("lan_doc") val lanDoc: String = "",
    val subtitles: List<PlayerV2SubtitleItem> = emptyList(),
)

@Serializable
internal data class PlayerV2SubtitleItem(
    val id: Long = 0L,
    val lan: String = "",
    @SerialName("lan_doc") val lanDoc: String = "",
    /** 字幕 JSON 的地址。**匿名下为空**，需要有效 SESSDATA。 */
    @SerialName("subtitle_url") val subtitleUrl: String = "",
    @SerialName("is_lock") val isLock: Boolean = false,
    @SerialName("ai_type") val aiType: Int = 0,
    @SerialName("ai_status") val aiStatus: Int = 0,
)

// ---------------------------------------------------------------------------
// nav 接口（WBI key）
// ---------------------------------------------------------------------------

@Serializable
internal data class NavData(
    @SerialName("isLogin") val isLogin: Boolean = false,
    @SerialName("wbi_img") val wbiImg: WbiImg? = null,
)

@Serializable
internal data class WbiImg(
    @SerialName("img_url") val imgUrl: String = "",
    @SerialName("sub_url") val subUrl: String = "",
)

// ---------------------------------------------------------------------------
// 字幕正文 JSON
// ---------------------------------------------------------------------------

/**
 * 字幕正文。`GET <subtitle_url>` 返回的裸 JSON（**没有外层 code 信封**）。
 *
 * ⚠️ **未真机验证**：匿名访问拿不到 `subtitle_url`（实测为空串），
 * 所以这个结构是按公开资料写的，没有抓到真实样本核对。字段名按常见实现：
 * `body[].from` / `to`（秒，浮点）/ `content`（文本）。
 *
 * 防御措施：`from`/`to` 用 `Double` 且可空，`content` 为空的行会被上层过滤，
 * 所以即使字段名有偏差，最坏结果是"解析出 0 条"并给出明确错误，而不是崩溃。
 */
@Serializable
internal data class SubtitleBody(
    @SerialName("font_size") val fontSize: Double = 0.0,
    val body: List<SubtitleLine> = emptyList(),
)

@Serializable
internal data class SubtitleLine(
    /** 起始秒（浮点）。 */
    val from: Double = 0.0,
    /** 结束秒（浮点）。 */
    val to: Double = 0.0,
    val location: Int = 0,
    val content: String = "",
)
