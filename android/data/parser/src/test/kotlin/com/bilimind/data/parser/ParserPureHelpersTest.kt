package com.bilimind.data.parser

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.VideoPart
import com.bilimind.data.parser.api.AnonymousCookieProvider
import com.bilimind.data.parser.api.BiliErrorCodes
import com.bilimind.data.parser.api.BiliHttp
import com.bilimind.data.parser.api.BilibiliApi
import com.bilimind.data.parser.api.DashAudio
import com.bilimind.data.parser.api.readIntOrNull
import com.bilimind.data.parser.api.readStringOrNull
import com.bilimind.data.parser.subtitle.SubtitleFetcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * parser 模块里其余纯函数的单测（不触发任何网络请求）：
 * - [normalizedParts]：分 P 排序 + 按 cid 去重；
 * - [readIntOrNull] / [readStringOrNull]：从 JsonElement 安全取值；
 * - [BiliErrorCodes.toError]：B站业务码 → 结构化 AppError；
 * - [SubtitleFetcher.pickBest]：字幕轨优先级（人工中文 > AI 中文 > 人工其它 > AI 其它）；
 * - [DashAudio] 的 camelCase / snake_case 兼容 getter。
 *
 * 构造 [SubtitleFetcher] 只为调用纯函数 pickBest，不会发起请求。
 */
class ParserPureHelpersTest {

    // -----------------------------------------------------------------------
    // normalizedParts
    // -----------------------------------------------------------------------

    private val part1 = VideoPart(cid = 100L, page = 1, title = "P1", durationMs = 1000L)
    private val part2 = VideoPart(cid = 200L, page = 2, title = "P2", durationMs = 2000L)

    @Test
    fun normalizedPartsSortsByPage() {
        assertEquals(
            listOf(part1, part2),
            listOf(part2, part1).normalizedParts(),
        )
    }

    @Test
    fun normalizedPartsDeduplicatesByCidKeepingEarliestPage() {
        // page 3 与 page 1 共用同一个 cid：排序后 distinctBy(cid) 保留 page=1 那条
        val dupCid = VideoPart(cid = 100L, page = 3, title = "P1-dup", durationMs = 3000L)
        val other = VideoPart(cid = 300L, page = 2, title = "P2", durationMs = 2000L)
        assertEquals(
            listOf(part1, other),
            listOf(dupCid, other, part1).normalizedParts(),
        )
    }

    @Test
    fun normalizedPartsKeepsEmptyListEmpty() {
        assertEquals(emptyList<VideoPart>(), emptyList<VideoPart>().normalizedParts())
    }

    // -----------------------------------------------------------------------
    // JsonElement 安全取值
    // -----------------------------------------------------------------------

    private val jsonObject = Json.parseToJsonElement(
        """{"code":-404,"message":"啥都木有","flag":true,"text":"x"}""",
    )

    @Test
    fun readIntOrNullReadsIntAndReturnsNullOtherwise() {
        assertEquals(-404, jsonObject.readIntOrNull("code"))
        // 字段是字符串 / 缺失 / 布尔时返回 null，不抛异常
        assertNull(jsonObject.readIntOrNull("message"))
        assertNull(jsonObject.readIntOrNull("missing"))
        assertNull(jsonObject.readIntOrNull("flag"))
        // 接收者为 null 或不是 JsonObject 时也返回 null
        val nullElement: JsonElement? = null
        assertNull(nullElement.readIntOrNull("code"))
        val arrayElement = Json.parseToJsonElement("""[1,2,3]""")
        assertNull(arrayElement.readIntOrNull("code"))
    }

    @Test
    fun readStringOrNullReadsStringAndReturnsNullOtherwise() {
        assertEquals("啥都木有", jsonObject.readStringOrNull("message"))
        assertNull(jsonObject.readStringOrNull("missing"))
        val nullElement: JsonElement? = null
        assertNull(nullElement.readStringOrNull("message"))
        val arrayElement = Json.parseToJsonElement("""[1,2,3]""")
        assertNull(arrayElement.readStringOrNull("message"))
    }

    // -----------------------------------------------------------------------
    // BiliErrorCodes.toError
    // -----------------------------------------------------------------------

    @Test
    fun notFoundCodesMapToVideoNotFoundAndNotRetryable() {
        val notFound = BiliErrorCodes.toError(-404, "啥都木有", "获取视频信息")
        assertEquals(ErrorCode.VIDEO_NOT_FOUND, notFound.code)
        assertFalse(notFound.retryable)
        assertEquals("bili_code=-404 msg=啥都木有", notFound.detail)

        val alt = BiliErrorCodes.toError(62002, "稿件不可见", "获取视频信息")
        assertEquals(ErrorCode.VIDEO_NOT_FOUND, alt.code)
        assertFalse(alt.retryable)
        assertEquals("bili_code=62002 msg=稿件不可见", alt.detail)
    }

    @Test
    fun riskControlMapsToUnknownRetryable() {
        val error = BiliErrorCodes.toError(-352, "风控校验失败", "获取视频信息")
        assertEquals(ErrorCode.UNKNOWN, error.code)
        assertTrue(error.retryable)
        assertEquals("bili_code=-352 msg=风控校验失败", error.detail)
    }

    @Test
    fun loginAndPermissionCodesMapToNoPermissionNotRetryable() {
        val notLoggedIn = BiliErrorCodes.toError(-101, "账号未登录", "获取字幕")
        assertEquals(ErrorCode.NO_PERMISSION, notLoggedIn.code)
        assertFalse(notLoggedIn.retryable)

        val forbidden = BiliErrorCodes.toError(-403, "访问权限不足", "获取播放地址")
        assertEquals(ErrorCode.NO_PERMISSION, forbidden.code)
        assertFalse(forbidden.retryable)
    }

    @Test
    fun rateLimitAndBadRequestMapToDedicatedCodes() {
        val rateLimit = BiliErrorCodes.toError(-509, "请求过于频繁", "获取视频信息")
        assertEquals(ErrorCode.RATE_LIMITED, rateLimit.code)
        assertTrue(rateLimit.retryable)

        val badRequest = BiliErrorCodes.toError(-400, "请求错误", "获取字幕")
        assertEquals(ErrorCode.INVALID_URL, badRequest.code)
        assertFalse(badRequest.retryable)
        assertTrue(badRequest.message.contains("获取字幕"))
    }

    @Test
    fun unknownCodesDependOnMinusOneForRetryable() {
        val minusOne = BiliErrorCodes.toError(-1, "参数错误", "获取视频信息")
        assertEquals(ErrorCode.UNKNOWN, minusOne.code)
        assertFalse(minusOne.retryable)
        assertEquals("获取视频信息 失败（B站返回 code=-1）", minusOne.message)

        val other = BiliErrorCodes.toError(999, "未知错误", "获取视频信息")
        assertEquals(ErrorCode.UNKNOWN, other.code)
        assertTrue(other.retryable)
        assertEquals("获取视频信息 失败（B站返回 code=999）", other.message)
    }

    // -----------------------------------------------------------------------
    // SubtitleFetcher.pickBest
    // -----------------------------------------------------------------------

    private val fetcher: SubtitleFetcher by lazy {
        val json = Json { ignoreUnknownKeys = true }
        SubtitleFetcher(
            api = BilibiliApi(
                http = BiliHttp(
                    client = OkHttpClient(),
                    json = json,
                    cookieProvider = AnonymousCookieProvider,
                ),
                json = json,
            ),
            cookieProvider = AnonymousCookieProvider,
        )
    }

    private fun track(
        lan: String,
        lanDoc: String = "",
        isAi: Boolean = false,
    ): SubtitleTrack = SubtitleTrack(
        lan = lan,
        lanDoc = lanDoc,
        url = "https://example.invalid/subtitle.json",
        isAiGenerated = isAi,
    )

    @Test
    fun pickBestReturnsNullForEmptyList() {
        assertNull(fetcher.pickBest(emptyList()))
    }

    @Test
    fun pickBestPrefersManualChineseOverAiChineseAndOthers() {
        val manualZh = track("zh-CN", "中文（简体）")
        val aiZh = track("ai-zh", "中文（自动生成）", isAi = true)
        val manualEn = track("en-US", "英语")
        val aiEn = track("ai-en", "English", isAi = true)

        assertEquals(
            manualZh,
            fetcher.pickBest(listOf(aiEn, aiZh, manualEn, manualZh)),
        )
        // 输入顺序不影响结果
        assertEquals(
            manualZh,
            fetcher.pickBest(listOf(manualZh, aiEn, manualEn, aiZh)),
        )
    }

    @Test
    fun pickBestRanksAiChineseAboveManualNonChinese() {
        val aiZh = track("ai-zh", "中文（自动生成）", isAi = true)
        val manualEn = track("en-US", "英语")
        val manualJa = track("ja", "日语")
        assertEquals(aiZh, fetcher.pickBest(listOf(manualEn, manualJa, aiZh)))
    }

    @Test
    fun pickBestRanksManualNonChineseAboveAiNonChinese() {
        val aiEn = track("ai-en", "English", isAi = true)
        val manualJa = track("ja", "日语")
        assertEquals(manualJa, fetcher.pickBest(listOf(aiEn, manualJa)))
    }

    @Test
    fun pickBestTreatsNonZhLanDocContainingChineseAsChinese() {
        // isChinese 也看 lanDoc.contains("中文")
        val chineseDoc = track("en-US", "中文（机器翻译）")
        val english = track("en-US", "English")
        assertEquals(chineseDoc, fetcher.pickBest(listOf(english, chineseDoc)))
    }

    @Test
    fun pickBestTreatsAiFlagOnZhTrackAsAiChinese() {
        // isAiGenerated=true 会把 zh-CN 轨降到「AI 中文」（rank 1）
        val flaggedZh = track("zh-CN", "中文（简体）", isAi = true)
        val plainEn = track("en-US", "英语")
        assertEquals(flaggedZh, fetcher.pickBest(listOf(plainEn, flaggedZh)))
        // 且仍输给真正的人工中文
        val manualZh = track("zh-CN", "中文（简体）")
        assertEquals(manualZh, fetcher.pickBest(listOf(flaggedZh, manualZh)))
    }

    @Test
    fun pickBestKeepsFirstTrackOnTie() {
        val zhCn = track("zh-CN", "中文（简体）")
        val zhTw = track("zh-TW", "中文（繁體）")
        assertSame(zhCn, fetcher.pickBest(listOf(zhCn, zhTw)))
        assertSame(zhTw, fetcher.pickBest(listOf(zhTw, zhCn)))
    }

    // -----------------------------------------------------------------------
    // DashAudio 的 camelCase / snake_case 兼容 getter
    // -----------------------------------------------------------------------

    @Test
    fun dashAudioFallsBackToSnakeCaseFields() {
        val audio = DashAudio(
            baseUrlB = "https://cdn.example/snake.m4s",
            backupUrlB = listOf("https://cdn.example/backup-snake.m4s"),
            mimeTypeB = "audio/mp4",
        )
        assertEquals("https://cdn.example/snake.m4s", audio.baseUrl)
        assertEquals(listOf("https://cdn.example/backup-snake.m4s"), audio.backupUrls)
        assertEquals("audio/mp4", audio.mimeType)
    }

    @Test
    fun dashAudioPrefersCamelCaseFieldsWhenPresent() {
        val audio = DashAudio(
            baseUrlA = "https://cdn.example/camel.m4s",
            baseUrlB = "https://cdn.example/snake.m4s",
            backupUrlA = listOf("https://cdn.example/backup-camel.m4s"),
            backupUrlB = listOf("https://cdn.example/backup-snake.m4s"),
            mimeTypeA = "audio/webm",
            mimeTypeB = "audio/mp4",
        )
        assertEquals("https://cdn.example/camel.m4s", audio.baseUrl)
        assertEquals(listOf("https://cdn.example/backup-camel.m4s"), audio.backupUrls)
        assertEquals("audio/webm", audio.mimeType)
    }
}
