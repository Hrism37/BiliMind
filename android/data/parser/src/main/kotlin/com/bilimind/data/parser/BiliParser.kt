package com.bilimind.data.parser

import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.common.result.AppResult

/**
 * B站解析服务的公开契约。
 *
 * ## 为什么这个接口定义在 data:parser 而不是 core:common
 *
 * `core:common` 的 `Services.kt` 里定义了 `AiProvider` / `AsrProvider` /
 * `VideoSummarizer` 等跨模块契约，但**没有**解析服务的接口——因为解析是
 * `data:parser` 的独占职责，`:app` 只需要消费它，不需要让 `core:common`
 * 反向知道 B站解析的存在。
 *
 * 按 lead 定下的方案 A：接口留在本模块，`:app` 依赖 `data:parser` 时直接拿到。
 * `data:parser` 用 `api(project(":core:common"))`，所以本接口签名里出现的
 * `VideoInfo` / `Transcript` / `AppResult` 在 `:app` 侧也能解析。
 *
 * ## 调用方只需关心 4 件事
 *
 * 1. [resolve] —— 用户粘一段分享文案，拿到视频元数据（含全部分 P）
 * 2. [fetchSubtitleTracks] —— 问「这个视频有哪些字幕」
 * 3. [fetchSubtitleContent] —— 下载并转换某一条字幕
 * 4. [resolveAudioUrl] —— 没有字幕时，拿音频地址去走 ASR
 *
 * 所有方法都返回 [AppResult]，**不抛裸异常**。错误码的语义见各方法 KDoc。
 */
interface BiliParser {

    /**
     * 把任意用户输入解析成完整的 [VideoInfo]。
     *
     * 支持的输入形态见 [com.bilimind.data.parser.link.LinkParser]：
     * BV 号、av 号、纯 aid、完整 URL（含 `?p=`）、`b23.tv` 短链、整段分享文案。
     *
     * ## 可能的错误码
     *
     * - [com.bilimind.core.common.error.ErrorCode.INVALID_URL] —— 输入里根本没有 B站视频引用。
     *   **注意**：这不是「网络错误」，用户应该改输入而不是重试。
     * - [com.bilimind.core.common.error.ErrorCode.SHORT_URL_FAILED] —— 短链跟跳转失败
     *   （超次数、短链服务 5xx、跳转地址无法识别）。可以重试。
     * - [com.bilimind.core.common.error.ErrorCode.VIDEO_NOT_FOUND] —— BV 号不存在/视频已删。
     * - [com.bilimind.core.common.error.ErrorCode.NO_PERMISSION] —— 需要登录 / 大会员。
     *   按合规要求**只提示，不绕过**。
     *
     * @param rawInput 用户原始输入，**不需要**预先 trim 或清洗
     */
    suspend fun resolve(rawInput: String): AppResult<VideoInfo>

    /**
     * 列出某个分 P 的字幕轨。
     *
     * ## 关键语义（实测结论，直接影响 UI 文案）
     *
     * 匿名访问时 B站**会**返回字幕轨的元数据（`view.data.subtitle.list`），
     * 但每条轨的 `subtitle_url` 是**空字符串**；`x/player/wbi/v2` 的
     * `subtitle.subtitles` 则恒为空数组。
     *
     * 所以本方法在**未配置 Cookie**时返回的失败有明确区分：
     * - `detail = "subtitle_requires_login"` → 需要登录才能取字幕，
     *   `message` 会引导用户去设置里配 Cookie；
     * - `detail = "subtitle_list_empty_without_sessdata"` → 确实没取到字幕列表。
     *
     * 两种情况都是 `retryable = false`——缺 Cookie 不是重试能解决的。
     *
     * @return 成功时是**可能为空**的列表（确实没有字幕的视频，登录后也是空列表，
     *   这时空列表是正确结果，不是错误）
     */
    suspend fun fetchSubtitleTracks(bvid: String, cid: Long): AppResult<List<SubtitleTrack>>

    /**
     * 下载并转换指定字幕轨。
     *
     * 返回的 [Transcript] 满足：
     * - `source = BILIBILI_SUBTITLE`
     * - 每个 segment 的 `timestampType = SENTENCE_LEVEL`（B站字幕是真实句级时间戳）
     * - `startTime` / `endTime` 是**毫秒**（B站原始数据是秒的浮点，已转换）
     *
     * @param track 必须来自 [fetchSubtitleTracks] 的返回；`url` 为空时直接报错，
     *   不去猜地址
     */
    suspend fun fetchSubtitleContent(
        bvid: String,
        cid: Long,
        track: SubtitleTrack,
    ): AppResult<Transcript>

    /**
     * 取某个分 P 的音频流地址，供无字幕时走 ASR。
     *
     * 返回的 [AudioStream] 里 `urls` 按优先级排列（baseUrl 在前，backupUrl 在后），
     * 上层下载失败时可以依次尝试。
     *
     * ## 合规
     *
     * 只请求**用户有权访问**的清晰度。B站服务端按账号权限裁剪，
     * 我们**不**通过任何参数伪装来提权。拿不到 DASH 音频就如实报错。
     */
    suspend fun resolveAudioUrl(bvid: String, cid: Long): AppResult<AudioStream>
}

/**
 * 音频流信息。
 *
 * 只保留下载所需的最小集合。`mimeType` / `codecs` 交给上层判断能否解码
 * （`mp4a.40.5` 是 HE-AAC，Android `MediaCodec` 支持；但上层仍应做格式检查）。
 */
data class AudioStream(
    /** 按优先级排列的候选地址：baseUrl 在前，backupUrl 依次在后。 */
    val urls: List<String>,
    /** 字节/秒，用于估算下载耗时与体积。 */
    val bandwidth: Long,
    /** 例如 `audio/mp4`。 */
    val mimeType: String,
    /** 例如 `mp4a.40.5`。 */
    val codecs: String,
    /** B站音频码率档 id，例如 30216 / 30232 / 30280。 */
    val qualityId: Int,
    /** 该分 P 的时长（毫秒），来自 DASH 的 `duration`。 */
    val durationMs: Long,
)

/**
 * [BiliParser] 需要的 Cookie 能力。
 *
 * 直接复用 [com.bilimind.data.parser.api.CookieProvider]：再包一层类型别名只会
 * 让 `:app` 多一次跳转，没有收益。
 *
 * 实现方**只能**返回用户自己配置的 Cookie。
 */
typealias ParserCookieProvider = com.bilimind.data.parser.api.CookieProvider

/** 未配置 Cookie 的默认实现，`:app` 在设置里没配 Cookie 时用它。 */
val anonymousCookieProvider: ParserCookieProvider
    get() = com.bilimind.data.parser.api.AnonymousCookieProvider

/**
 * 把 [VideoPart] 列表按页码排序并去重。
 *
 * 放在接口文件里是因为它是纯函数且与契约相关：B站的 `pages[]` 偶尔会
 * 出现乱序（实测少见但存在），而上层 UI 依赖「第 1 P 在最前」。
 */
internal fun List<VideoPart>.normalizedParts(): List<VideoPart> =
    sortedBy { it.page }.distinctBy { it.cid }
