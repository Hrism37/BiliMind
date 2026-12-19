package com.bilimind.data.parser.link

/**
 * 链接归一化的纯函数集合。**无 IO、无 Android 依赖**，可在 JVM 单测里完整覆盖。
 *
 * 支持的输入形态（与 docs/01-技术实施方案.md 2.1 的表一致）：
 *
 * | 输入 | 结果 |
 * |---|---|
 * | `BV1xx411c7mD` | bvid 直接可用 |
 * | `av123456` / `AV123456` / `123456`（纯数字，仅在显式 av 语境） | aid，需再走 view 换 bvid |
 * | `https://www.bilibili.com/video/BV1xx411c7mD` | bvid + 可选 p |
 * | `https://m.bilibili.com/video/av123456?p=2` | aid + p=2 |
 * | `https://b23.tv/xxxxx` | 短链，需网络跟跳转（本类只识别，不发请求） |
 * | 整段分享文案 | 提取其中首个可用引用 |
 *
 * 这里只做**识别**，不做网络请求。b23.tv 的跳转在 `LinkResolver`（有网络的那层）里做，
 * 因为纯函数才配得上无 mock 的单测。
 */
object LinkParser {

    /**
     * 标准 12 位 BV 号。
     *
     * 字符集排除 `0`/`I`/`O`/`l` 这些容易与其它字符混淆的位（B站编码规则如此），
     * 但**不排除** `1`——BV 号第三位固定是 `1`，历史上有过误把第三位当校验位的实现，
     * 导致合法链接被判非法。这里用宽松但锚定的写法：`BV1` + 9 位合法字符。
     */
    private val BV_REGEX = Regex("""BV1[1-9A-HJ-NP-Za-km-z]{9}""")

    /** av 号，必须带 av 前缀，避免把视频里出现的任意数字当成 aid。 */
    private val AV_REGEX = Regex("""(?i)\bav(\d{1,20})\b""")

    /**
     * URL 提取。刻意**不匹配中文**：B站分享文案常见
     * `【标题】 https://b23.tv/xxx`，标题里的中文和全角标点如果被吸进 URL，
     * 后续解析必然失败。
     */
    private val URL_REGEX = Regex("""https?://[^\s\u4e00-\u9fa5\u3000-\u303F\uFF00-\uFFEF"']+""")

    /** 纯数字 aid（仅在明确要求按 aid 解析时使用）。 */
    private val PURE_DIGITS = Regex("""^\d{1,20}$""")

    /** 页面 URL 里的 p 参数（分 P 序号，从 1 开始）。 */
    private val PAGE_PARAM = Regex("""[?&]p=(\d+)""")

    /** b23.tv 短链域名。`b23.tv` 与 `www.b23.tv` 都可能出现。 */
    private const val SHORT_HOST = "b23.tv"

    /**
     * 从任意用户输入里提取一个引用。
     *
     * 返回 null 表示「这输入里根本找不到 B站视频引用」，调用方应当报
     * `ErrorCode.INVALID_URL`，**不要**把 null 当成网络错误。
     */
    fun parse(raw: String): LinkParseResult {
        val input = raw.trim()
        if (input.isEmpty()) return LinkParseResult.Nothing

        // 顺序很重要：先找 URL（URL 里可能同时含 bvid 和 p 参数），
        // 再退回裸 BV / 裸 av。反过来会把 "https://.../video/BV1xx" 里的 BV 单独拎出来，
        // 丢掉 ?p=2 这种关键信息。
        val url = URL_REGEX.find(input)?.value
        if (url != null) {
            val fromUrl = parseUrl(url)
            if (fromUrl != null) return fromUrl
        }

        BV_REGEX.find(input)?.let { match ->
            return LinkParseResult.Bvid(match.value, page = findPage(input))
        }

        AV_REGEX.find(input)?.let { match ->
            val aid = match.groupValues[1].toLongOrNull()
            if (aid != null) return LinkParseResult.Aid(aid, page = findPage(input))
        }

        // 纯数字：只有整段输入就是一个数字时才当 aid，避免把 "123" 这种噪声当视频号。
        if (PURE_DIGITS.matches(input)) {
            input.toLongOrNull()?.let { return LinkParseResult.Aid(it, page = null) }
        }

        return LinkParseResult.Nothing
    }

    /**
     * 解析单个 URL。非 B站域名的 URL 返回 null，由调用方继续尝试其它形态
     * （例如分享文案里混了一个无关链接但后面跟了 BV 号）。
     */
    private fun parseUrl(url: String): LinkParseResult? {
        val host = hostOf(url) ?: return null

        if (host == SHORT_HOST || host.endsWith(".$SHORT_HOST")) {
            // 短链本身不含任何信息，必须联网跟跳转。这里只把短链交出去。
            val code = url.substringAfter("$SHORT_HOST/", "").substringBefore('?').trim('/')
            return if (code.isEmpty()) null else LinkParseResult.ShortLink(url, code)
        }

        if (!isBilibiliHost(host)) return null

        // 先看路径里有没有 BV，再看 av，最后看 query 里的 bvid/aid
        // （部分分享链接是 /video?bvid=BVxxx 这种形态）。
        BV_REGEX.find(url)?.let { match ->
            return LinkParseResult.Bvid(match.value, page = findPage(url))
        }
        AV_REGEX.find(url)?.let { match ->
            match.groupValues[1].toLongOrNull()?.let { aid ->
                return LinkParseResult.Aid(aid, page = findPage(url))
            }
        }
        queryParam(url, "bvid")?.let { bvid ->
            if (BV_REGEX.matches(bvid)) return LinkParseResult.Bvid(bvid, page = findPage(url))
        }
        queryParam(url, "aid")?.toLongOrNull()?.let { aid ->
            return LinkParseResult.Aid(aid, page = findPage(url))
        }
        return null
    }

    /** 提取 host（小写、去端口）。用字符串处理而不是 `java.net.URI`：后者对非法 URL 会抛异常。 */
    fun hostOf(url: String): String? {
        val withoutScheme = url.substringAfter("://", "")
        if (withoutScheme.isEmpty()) return null
        val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        // 跳过 userinfo（user:pass@host），再取端口前的 host。
        val host = authority.substringAfterLast('@').substringBefore(':').lowercase()
        return host.ifEmpty { null }
    }

    /**
     * 判断是否 B站主站域名。
     *
     * 显式列出，不用 `endsWith("bilibili.com")`——那会把 `evilbilibili.com` 也放进来。
     */
    fun isBilibiliHost(host: String): Boolean {
        val normalized = host.lowercase()
        if (normalized == "bilibili.com") return true
        if (!normalized.endsWith(".bilibili.com")) return false
        val sub = normalized.removeSuffix(".bilibili.com")
        // 只认已知子域，且不含点（排除 a.b.bilibili.com 这类）。
        return sub in KNOWN_SUBDOMAINS
    }

    private val KNOWN_SUBDOMAINS = setOf(
        "www", "m", "space", "search", "bangumi", "live", "t", "api", "passport", "account",
    )

    private fun findPage(text: String): Int? {
        val raw = PAGE_PARAM.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        return if (raw >= 1) raw else null
    }

    /**
     * 从 URL 的 query 里取参数（不依赖 okhttp，保持纯函数可单测）。
     *
     * 只做百分号解码的常见情形；B站 query 里的 bvid/aid 都是 ASCII 安全字符，
     * 不会出现需要完整解码的场景。
     */
    fun queryParam(url: String, name: String): String? {
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=')
            if (key == name) {
                val value = pair.substringAfter('=', "")
                return value.ifEmpty { null }
            }
        }
        return null
    }

    /** 从一段 URL 里取 p 参数，供上层在跳转后复用。 */
    fun pageOf(url: String): Int? = findPage(url)
}

/** 识别结果。 */
sealed interface LinkParseResult {
    /** 直接拿到 bvid。[page] 是分 P 序号（1 起），可为空。 */
    data class Bvid(val bvid: String, val page: Int?) : LinkParseResult

    /** 只有 aid，需要走 view 接口换 bvid。 */
    data class Aid(val aid: Long, val page: Int?) : LinkParseResult

    /**
     * b23.tv 短链，必须联网跟跳转。
     *
     * [code] 是短链后面的那一段，仅用于日志与错误文案，不用于请求。
     */
    data class ShortLink(val url: String, val code: String) : LinkParseResult

    /** 输入里找不到任何 B站视频引用。 */
    data object Nothing : LinkParseResult
}
