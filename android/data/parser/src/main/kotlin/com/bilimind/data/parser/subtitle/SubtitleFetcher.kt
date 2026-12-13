package com.bilimind.data.parser.subtitle

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.parser.api.BilibiliApi
import com.bilimind.data.parser.api.CookieProvider
import com.bilimind.data.parser.api.PlayerV2SubtitleItem
import com.bilimind.data.parser.api.ViewSubtitleItem

/**
 * 字幕获取与转换。
 *
 * ## 这个类存在的唯一理由：把「字幕」这件事的三种失败讲清楚
 *
 * 实测（详见 [BilibiliApi.playerV2] 的 KDoc）：
 * - **匿名**：`player/v2` 的 `subtitle.subtitles` 恒为空数组；
 * - **匿名**：`view` 的 `subtitle.list` **有**轨元数据，但 `subtitle_url` 全是空串；
 * - **带有效 SESSDATA**：`subtitles` 才有内容、`subtitle_url` 才非空。
 *
 * 于是「取不到字幕」至少有三种完全不同的原因，**必须分开报**：
 *
 * | 原因 | 用户该做什么 | 本类的 detail |
 * |---|---|---|
 * | 没配 Cookie | 去设置里配 Cookie | `subtitle_requires_login` |
 * | 配了 Cookie 但这视频真没字幕 | 去跑 ASR | （返回空列表，不是错误） |
 * | 网络/风控/接口变更 | 重试 | 透传底层错误 |
 *
 * 如果把第一种报成第二种，用户会以为这视频没字幕，去跑几分钟的 ASR，
 * 最后拿到一份比官方字幕差得多的结果——这是**用户体验上最坏的误导**。
 * 所以 [fetchTracks] 在无 Cookie 时**绝不返回空列表**。
 */
internal class SubtitleFetcher(
    private val api: BilibiliApi,
    private val cookieProvider: CookieProvider,
) {

    /**
     * 取字幕轨列表。
     *
     * 策略：先问 `player/wbi/v2`（登录后这里才有正文 URL），拿不到再退回
     * `view.data.subtitle.list`（匿名下能拿到轨元数据，但没有 URL）。
     *
     * 两条路都空时，按「有没有 Cookie」给出不同结论——见类注释的表格。
     */
    suspend fun fetchTracks(bvid: String, cid: Long): AppResult<List<SubtitleTrack>> {
        val hasCookie = cookieProvider.hasCookie()

        val fromPlayer = api.playerV2(bvid, cid)
        val playerTracks: List<PlayerV2SubtitleItem> = when (fromPlayer) {
            is AppResult.Success -> fromPlayer.data.subtitle.subtitles
            is AppResult.Failure -> {
                // player/v2 本身失败（网络/风控）。此时不要急着报错：
                // view 的轨元数据可能仍然可用，能告诉用户「有字幕但要登录」。
                emptyList()
            }
        }

        if (playerTracks.isNotEmpty()) {
            val usable = playerTracks.filter { it.subtitleUrl.isNotBlank() }
            if (usable.isNotEmpty()) {
                return AppResult.Success(usable.map { it.toTrack() })
            }
            // 有轨但全都没 URL —— 这正是匿名的典型形态。
            if (!hasCookie) return AppResult.Failure(requiresLogin())
            // 配了 Cookie 却还是没有 URL：可能是该视频字幕被锁或接口变更。
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "该视频有字幕轨，但 B站未提供可下载地址（可能是字幕被锁定）",
                    detail = "player_v2_tracks_without_url count=${playerTracks.size}",
                    retryable = false,
                ),
            )
        }

        // player/v2 没给轨，退回 view。view 在匿名下**能**给出轨元数据，
        // 但没有 URL —— 这正是「有没有字幕」匿名可知的证据来源。
        val fromView = api.view(bvid = bvid)
        val viewTracks: List<ViewSubtitleItem> = when (fromView) {
            is AppResult.Success -> fromView.data.subtitle.list
            is AppResult.Failure -> return fromView
        }

        if (viewTracks.isEmpty()) {
            // 两条路都空。分两种情况：
            if (!hasCookie) {
                // 没 Cookie 时「空」不可信 —— 我们无法区分「真没有」和「要登录」。
                return AppResult.Failure(requiresLogin())
            }
            // 有 Cookie 且两条路都空 → 这个视频确实没有字幕。空列表是正确结果。
            return AppResult.Success(emptyList())
        }

        // view 有轨但匿名的 URL 为空：明确告诉用户需要登录。
        val withUrl = viewTracks.filter { it.subtitleUrl.isNotBlank() }
        if (withUrl.isNotEmpty()) return AppResult.Success(withUrl.map { it.toTrack() })

        return AppResult.Failure(requiresLogin())
    }

    /**
     * 下载并转换成 [Transcript]。
     *
     * 时间戳处理：B站字幕的 `from` / `to` 是**秒的浮点**，本项目统一用**毫秒**，
     * 所以这里 ×1000 并四舍五入。这是真实句级时间戳，标记
     * [TimestampType.SENTENCE_LEVEL]——**不要**因为「ASR 是 CHUNK_LEVEL」
     * 就顺手把字幕也降级，那会让 UI 白白丢掉句级跳转能力。
     */
    suspend fun fetchTranscript(
        bvid: String,
        cid: Long,
        track: SubtitleTrack,
    ): AppResult<Transcript> {
        if (track.url.isBlank()) {
            // 不猜地址。宁可报错，也不要拼一个可能 404 的 URL 去浪费用户流量。
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "该字幕没有下载地址，可能需要登录后才能获取",
                    detail = "track.url blank lan=${track.lan}",
                    retryable = false,
                ),
            )
        }

        val body = when (val result = api.subtitleBody(track.url)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> return result
        }

        if (body.body.isEmpty()) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "字幕文件内容为空",
                    detail = "subtitle_body_empty lan=${track.lan} url_len=${track.url.length}",
                    retryable = false,
                ),
            )
        }

        val segments = ArrayList<TranscriptSegment>(body.body.size)
        var order = 0
        for (line in body.body) {
            val text = line.content.trim()
            // 空行在 B站字幕里常见（纯音效标记），丢掉它们——保留会在 UI 里
            // 出现空行，也会让 `plainText()` 多出空行影响 LLM 上下文密度。
            if (text.isEmpty()) continue

            val startMs = secondsToMillis(line.from)
            val endMs = secondsToMillis(line.to)
            // 防御：`to` 小于 `from` 时以 `from` 为准，避免 UI 出现负时长。
            val safeEnd = if (endMs >= startMs) endMs else startMs

            segments.add(
                TranscriptSegment(
                    segmentId = "$bvid-$cid-$order",
                    videoId = bvid,
                    partId = cid,
                    orderIndex = order,
                    startTime = startMs,
                    endTime = safeEnd,
                    text = text,
                    provider = PROVIDER,
                    model = MODEL,
                    timestampType = TimestampType.SENTENCE_LEVEL,
                ),
            )
            order += 1
        }

        if (segments.isEmpty()) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.NO_SUBTITLE,
                    message = "字幕文件里没有任何文本内容",
                    detail = "subtitle_all_lines_blank lan=${track.lan}",
                    retryable = false,
                ),
            )
        }

        return AppResult.Success(
            Transcript(
                videoId = bvid,
                partId = cid,
                source = TranscriptSource.BILIBILI_SUBTITLE,
                segments = segments,
                language = track.lan,
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * 在候选轨里挑一条最合适的：**人工中文 > AI 中文 > 人工其它 > AI 其它**。
     *
     * 与 docs/01-技术实施方案.md 2.5 的优先级一致。单独抽成纯函数是为了能单测
     * ——这个排序错了用户不会报错，只会「莫名其妙字幕是英文的」，很难发现。
     */
    fun pickBest(tracks: List<SubtitleTrack>): SubtitleTrack? {
        if (tracks.isEmpty()) return null
        return tracks.minByOrNull { it.rank() }
    }

    private fun SubtitleTrack.rank(): Int {
        val isChinese = lan.startsWith("zh") || lan.startsWith("ai-zh") ||
            lanDoc.contains("中文")
        val isAi = isAiGenerated || lan.startsWith("ai-")
        return when {
            isChinese && !isAi -> 0
            isChinese && isAi -> 1
            !isAi -> 2
            else -> 3
        }
    }

    private fun PlayerV2SubtitleItem.toTrack(): SubtitleTrack = SubtitleTrack(
        lan = lan,
        lanDoc = lanDoc,
        url = subtitleUrl,
        // AI 判定：`lan` 前缀 `ai-` 是实测可靠的特征；`ai_type != 0` 作为补充。
        // 不用 `is_lock` 判断——那是「是否锁定」，与是否 AI 无关。
        isAiGenerated = lan.startsWith("ai-") || aiType != 0,
    )

    private fun ViewSubtitleItem.toTrack(): SubtitleTrack = SubtitleTrack(
        lan = lan,
        lanDoc = lanDoc,
        url = subtitleUrl,
        isAiGenerated = lan.startsWith("ai-") || aiType != 0,
    )

    private fun secondsToMillis(seconds: Double): Long {
        if (seconds.isNaN() || seconds < 0.0) return 0L
        return (seconds * 1000.0).toLong()
    }

    /** 无 Cookie 时的统一错误。文案必须与「确实没有字幕」区分开。 */
    private fun requiresLogin(): AppError = AppError(
        code = ErrorCode.NO_SUBTITLE,
        // 关键：文案说「无法获取」，不说「该视频没有字幕」。
        message = "未配置 B站 Cookie，无法获取该视频的字幕。请在设置中配置你自己的 Cookie 后重试",
        detail = "subtitle_requires_login",
        // 缺 Cookie 重试一万次也还是缺 —— 必须 false，否则 UI 会反复弹「重试」。
        retryable = false,
    )

    private companion object {
        const val PROVIDER = "bilibili"
        const val MODEL = "official_subtitle"
    }
}
