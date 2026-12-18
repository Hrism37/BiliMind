package com.bilimind.data.parser.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LinkParser] 的纯 JVM 单测（无网络、无 Android 依赖）。
 *
 * 断言全部以源码 `LinkParser.kt` 的真实行为为准：
 * - 返回类型是 [LinkParseResult] 的四个子类型（Bvid / Aid / ShortLink / Nothing）；
 * - [LinkParser.parse] 先抽 URL，非 B 站 URL 或解析不出的 URL 会**继续回退**到
 *   全文扫 BV / av，因此个别 "非 B 站 URL + 合法 BV" 会返回 Bvid；
 * - b23.tv 短链只识别不请求。
 */
class LinkParserTest {

    // -----------------------------------------------------------------------
    // 裸 BV 号
    // -----------------------------------------------------------------------

    @Test
    fun bareBvidWithMixedCase() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("BV1xx411c7mD"),
        )
        // 大小写混合、字符集含大写字母与数字
        assertEquals(
            LinkParseResult.Bvid("BV1Ab1Cd2Ef3", page = null),
            LinkParser.parse("BV1Ab1Cd2Ef3"),
        )
    }

    @Test
    fun bareBvidIsPrefixedByCjkTitleText() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("【标题】BV1xx411c7mD"),
        )
    }

    @Test
    fun bareBvidPrefixIsCaseSensitive() {
        // BV 前缀必须大写；bv1... 不应被识别
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("bv1xx411c7mD"))
    }

    @Test
    fun bvidRejectsCharactersExcludedByEncoding() {
        // 编码规则排除 0 / I / O / l；第 12 位放 0 或 l 都不是合法 BV 号
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("BV1xx411c7m0"))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("BV1xx411c7ml"))
        // 长度不足 12 位
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("BV1xx411c7m"))
    }

    @Test
    fun bareBvidWithPageSuffixInText() {
        // 无 URL 时 page 从整段文本里找 ?p= / &p=
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 2),
            LinkParser.parse("BV1xx411c7mD?p=2"),
        )
    }

    // -----------------------------------------------------------------------
    // 裸 av 号 / 纯数字
    // -----------------------------------------------------------------------

    @Test
    fun bareAvNumberLowercaseAndUppercase() {
        assertEquals(LinkParseResult.Aid(12345L, page = null), LinkParser.parse("av12345"))
        assertEquals(LinkParseResult.Aid(12345L, page = null), LinkParser.parse("AV12345"))
    }

    @Test
    fun bareAvNumberWithLeadingZeros() {
        // av00123 仍按数值 123 处理
        assertEquals(LinkParseResult.Aid(123L, page = null), LinkParser.parse("av00123"))
    }

    @Test
    fun bareAvNumberWithPageSuffix() {
        assertEquals(LinkParseResult.Aid(12345L, page = 3), LinkParser.parse("av12345?p=3"))
    }

    @Test
    fun pureDigitsTreatedAsAid() {
        assertEquals(LinkParseResult.Aid(12345L, page = null), LinkParser.parse("12345"))
        assertEquals(LinkParseResult.Aid(123L, page = null), LinkParser.parse("00123"))
        // 中间有空格就不是「整段纯数字」
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("123 456"))
    }

    @Test
    fun avRequiresDigitsAfterPrefix() {
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("av"))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("avabc"))
    }

    // -----------------------------------------------------------------------
    // 完整 URL
    // -----------------------------------------------------------------------

    @Test
    fun fullVideoUrlWithPageParam() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 2),
            LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD?p=2"),
        )
    }

    @Test
    fun fullVideoUrlWithoutPageParam() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD"),
        )
    }

    @Test
    fun mobileUrlWithPageAndSpmQuery() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 2),
            LinkParser.parse(
                "https://m.bilibili.com/video/BV1xx411c7mD?p=2&spm_id_from=333.788",
            ),
        )
    }

    @Test
    fun urlWithTrailingSlashAndSpmQuery() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 2),
            LinkParser.parse(
                "https://www.bilibili.com/video/BV1xx411c7mD/?p=2&spm_id_from=333.788.videopod.sections",
            ),
        )
    }

    @Test
    fun urlAvFallbackWithQueryAndPage() {
        assertEquals(
            LinkParseResult.Aid(12345L, page = 2),
            LinkParser.parse("https://www.bilibili.com/video/av12345?spm_id_from=333.999&p=2"),
        )
        assertEquals(
            LinkParseResult.Aid(12345L, page = 2),
            LinkParser.parse("https://www.bilibili.com/video/AV12345?p=2"),
        )
        assertEquals(
            LinkParseResult.Aid(123L, page = null),
            LinkParser.parse("https://www.bilibili.com/video/av00123"),
        )
    }

    @Test
    fun rootBilibiliHostIsAccepted() {
        assertEquals(
            LinkParseResult.Bvid("BV1Ab1Cd2Ef3", page = null),
            LinkParser.parse("https://bilibili.com/video/BV1Ab1Cd2Ef3"),
        )
    }

    @Test
    fun pageParamMustBePositiveInteger() {
        // p=0 不合法 → page=null；非数字同样 null
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD?p=0"),
        )
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD?p=abc"),
        )
    }

    @Test
    fun urlQueryBvidAndAidForm() {
        // /video?bvid=BV... 形态
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 3),
            LinkParser.parse("https://www.bilibili.com/video?bvid=BV1xx411c7mD&p=3"),
        )
        // /video?aid=... 形态
        assertEquals(
            LinkParseResult.Aid(12345L, page = 2),
            LinkParser.parse("https://www.bilibili.com/video?aid=12345&p=2"),
        )
    }

    @Test
    fun urlWithFragmentStillFindsPage() {
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = 2),
            LinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD?p=2#reply"),
        )
    }

    @Test
    fun unsupportedBilibiliPagesReturnNothing() {
        // 番剧、专栏、空间主页都不含 BV / av / bvid / aid
        assertEquals(
            LinkParseResult.Nothing,
            LinkParser.parse("https://www.bilibili.com/bangumi/play/ep123456"),
        )
        assertEquals(
            LinkParseResult.Nothing,
            LinkParser.parse("https://www.bilibili.com/read/cv12345"),
        )
        assertEquals(
            LinkParseResult.Nothing,
            LinkParser.parse("https://space.bilibili.com/12345"),
        )
        assertEquals(
            LinkParseResult.Nothing,
            LinkParser.parse("https://www.bilibili.com/"),
        )
    }

    @Test
    fun nonBilibiliUrlReturnsNothing() {
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("https://example.com"))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("https://evilbilibili.com"))
    }

    @Test
    fun nonBilibiliUrlStillFallsBackToBareBvScan() {
        // 源码行为：URL 解析失败（非 B 站域名）后继续在全文里扫 BV / av。
        // 所以“无关链接 + 合法 BV”会识别出 BV；这是 parse() 的既有回退顺序。
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("看这个 https://example.com/x 视频 BV1xx411c7mD"),
        )
        assertEquals(
            LinkParseResult.Bvid("BV1xx411c7mD", page = null),
            LinkParser.parse("https://evilbilibili.com/video/BV1xx411c7mD"),
        )
    }

    // -----------------------------------------------------------------------
    // 短链与分享文案
    // -----------------------------------------------------------------------

    @Test
    fun shareTextWithShortLink() {
        assertEquals(
            LinkParseResult.ShortLink(url = "https://b23.tv/xxxxx", code = "xxxxx"),
            LinkParser.parse("【标题】 https://b23.tv/xxxxx"),
        )
    }

    @Test
    fun shortLinkStopsAtFullWidthPunctuationAndCjk() {
        val expected = LinkParseResult.ShortLink(url = "https://b23.tv/xxxxx", code = "xxxxx")
        assertEquals(expected, LinkParser.parse("【标题】 https://b23.tv/xxxxx，快来看"))
        assertEquals(expected, LinkParser.parse("https://b23.tv/xxxxx快看"))
    }

    @Test
    fun shortLinkWithQueryKeepsFullUrlButCleanCode() {
        assertEquals(
            LinkParseResult.ShortLink(
                url = "https://b23.tv/xxxxx?share_source=copy_web",
                code = "xxxxx",
            ),
            LinkParser.parse("https://b23.tv/xxxxx?share_source=copy_web"),
        )
    }

    @Test
    fun wwwSubdomainShortLink() {
        assertEquals(
            LinkParseResult.ShortLink(url = "https://www.b23.tv/abc123", code = "abc123"),
            LinkParser.parse("https://www.b23.tv/abc123"),
        )
    }

    @Test
    fun shortLinkWithoutCodeReturnsNothing() {
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("https://b23.tv/"))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("https://b23.tv"))
        // 无协议前缀的 b23.tv/xxxx 不是 URL 形态
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("b23.tv/xxxx"))
    }

    // -----------------------------------------------------------------------
    // 空白与噪声输入
    // -----------------------------------------------------------------------

    @Test
    fun emptyAndBlankInputsReturnNothing() {
        assertEquals(LinkParseResult.Nothing, LinkParser.parse(""))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("   "))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("\n\t "))
    }

    @Test
    fun plainNoiseTextReturnsNothing() {
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("hello world"))
        assertEquals(LinkParseResult.Nothing, LinkParser.parse("这是一个没有链接的标题"))
    }

    // -----------------------------------------------------------------------
    // 辅助纯函数：hostOf / isBilibiliHost / queryParam / pageOf
    // -----------------------------------------------------------------------

    @Test
    fun hostOfExtractsLowercaseHostWithoutPort() {
        assertEquals(
            "www.bilibili.com",
            LinkParser.hostOf("https://www.bilibili.com/video/BV1xx411c7mD"),
        )
        assertEquals(
            "www.bilibili.com",
            LinkParser.hostOf("https://www.bilibili.com:443/video/BV1xx411c7mD"),
        )
        assertEquals(
            "www.bilibili.com",
            LinkParser.hostOf("HTTPS://WWW.BILIBILI.COM/video/BV1xx411c7mD"),
        )
        assertNull(LinkParser.hostOf("www.bilibili.com/video/BV1xx411c7mD"))
        assertNull(LinkParser.hostOf(""))
    }

    @Test
    fun isBilibiliHostOnlyAcceptsKnownSubdomains() {
        assertTrue(LinkParser.isBilibiliHost("bilibili.com"))
        assertTrue(LinkParser.isBilibiliHost("www.bilibili.com"))
        assertTrue(LinkParser.isBilibiliHost("m.bilibili.com"))
        assertTrue(LinkParser.isBilibiliHost("live.bilibili.com"))
        assertTrue(LinkParser.isBilibiliHost("WWW.BILIBILI.COM"))

        assertFalse(LinkParser.isBilibiliHost("evilbilibili.com"))
        assertFalse(LinkParser.isBilibiliHost("bilibili.com.evil.com"))
        assertFalse(LinkParser.isBilibiliHost("www.bilibili.com.cn"))
        // 多级子域不在白名单里
        assertFalse(LinkParser.isBilibiliHost("a.www.bilibili.com"))
        // 短链域名由 parseUrl 单独处理，不算主站域名
        assertFalse(LinkParser.isBilibiliHost("b23.tv"))
    }

    @Test
    fun queryParamReadsFirstMatchingKey() {
        val url = "https://www.bilibili.com/video?bvid=BV1xx411c7mD&p=2&spm_id_from=333.788"
        assertEquals("BV1xx411c7mD", LinkParser.queryParam(url, "bvid"))
        assertEquals("2", LinkParser.queryParam(url, "p"))
        assertEquals("333.788", LinkParser.queryParam(url, "spm_id_from"))
        assertNull(LinkParser.queryParam(url, "aid"))
        assertNull(LinkParser.queryParam("https://www.bilibili.com/video/BV1xx411c7mD", "p"))
    }

    @Test
    fun queryParamHandlesEmptyValueFragmentAndEqualsInValue() {
        // 空值返回 null（不是空串）
        assertNull(LinkParser.queryParam("https://x.test/v?foo=&p=1", "foo"))
        assertEquals("1", LinkParser.queryParam("https://x.test/v?foo=&p=1", "p"))
        // 值里含 '=' 时保留等号之后的部分
        assertEquals("a=b", LinkParser.queryParam("https://x.test/v?url=a=b&p=1", "url"))
        // '#' 之后的内容不是 query
        assertEquals("2", LinkParser.queryParam("https://x.test/v?p=2#frag", "p"))
        // 实现细节：substringAfter('?') 在去 '#' 之前执行，所以 "#frag?p=2"
        // 这种把 '?' 写在 fragment 里的畸形 URL 仍会被读到 "2"。真实 B站链接
        // 不会这样，这里锁住既有行为，避免改动时误以为有额外处理。
        assertEquals("2", LinkParser.queryParam("https://x.test/v#frag?p=2", "p"))
    }

    @Test
    fun pageOfOnlyReturnsPositivePage() {
        assertEquals(3, LinkParser.pageOf("https://www.bilibili.com/video/BV1xx411c7mD?p=3"))
        assertNull(LinkParser.pageOf("https://www.bilibili.com/video/BV1xx411c7mD?p=0"))
        assertNull(LinkParser.pageOf("https://www.bilibili.com/video/BV1xx411c7mD"))
    }
}
