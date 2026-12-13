package com.bilimind.data.parser.wbi

import java.security.MessageDigest

/**
 * WBI 签名。**纯函数，无 IO、无日志、无 Android 依赖**，可直接在 JVM 单测里跑。
 *
 * 算法（每一步都经真实请求验证，见 [WbiMixinTable] 的说明）：
 * 1. `wts` = 当前 epoch **秒**（不是毫秒），覆盖进参数表；
 * 2. 所有 value 转字符串，过滤掉 `!` `'` `(` `)` `*` 这五个字符；
 * 3. 参数按 key **升序**排列，拼成 `k=v&k=v...`；
 * 4. 末尾直接拼接 `mixinKey`（**不加分隔符、不加 `&`**）；
 * 5. 对整个字符串做 MD5，取**小写** hex 作为 `w_rid`；
 * 6. 最终 query = `k=v&...&w_rid=<hex>`，其中 `wts` 作为普通参数留在 query 里，
 *    `w_rid` **永远排在最后**。
 *
 * 实测过的失败形态（用来区分"实现错了"和"环境不对"）：
 * - 少了 `wts` → HTTP 412 + HTML 风控页（不是 JSON！）
 * - `w_rid` 算错 → `{"code":-352,"message":"风控校验失败"}`
 * - 完全没签 → `-352`
 *
 * 注意：本类只负责**算签名**。`imgKey/subKey` 的获取（需要网络）在 `BilibiliApi` 里，
 * 缓存与过期策略也在那边——保持本类纯粹，才能在没有网络的单测里验证算法。
 */
object WbiSigner {

    /** 签名时需要从 value 里剔除的字符，与前端实现一致。 */
    private const val FILTERED_CHARS = "!'()*"

    /**
     * 计算签名。
     *
     * @param params 业务参数。若已包含 `wts` 会被本次时间戳覆盖；`w_rid` 会被忽略。
     * @param mixinKey [WbiMixinTable.mixinKey] 的结果（32 位）。
     * @param timestampSeconds 当前时间戳（秒）。显式传参是为了让单测能固定时间。
     */
    fun sign(
        params: Map<String, String>,
        mixinKey: String,
        timestampSeconds: Long,
    ): SignedQuery {
        require(mixinKey.length >= WbiMixinTable.MIXIN_KEY_LENGTH) {
            "mixinKey 长度不足 ${WbiMixinTable.MIXIN_KEY_LENGTH}：${mixinKey.length}"
        }

        val cleaned = LinkedHashMap<String, String>(params.size + 1)
        for ((key, value) in params) {
            if (key == "w_rid") continue
            cleaned[key] = filterValue(value)
        }
        cleaned["wts"] = timestampSeconds.toString()

        val ordered = cleaned.toSortedMap(compareBy { it })
        val query = buildString {
            for ((key, value) in ordered) {
                if (isNotEmpty()) append('&')
                append(encodeQueryComponent(key))
                append('=')
                append(encodeQueryComponent(value))
            }
        }

        val wRid = md5Hex(query + mixinKey.substring(0, WbiMixinTable.MIXIN_KEY_LENGTH))
        return SignedQuery(
            query = "$query&w_rid=$wRid",
            wts = timestampSeconds,
            wRid = wRid,
        )
    }

    /**
     * 把参数表拼成最终请求 URL 的 query 串。
     *
     * 单独提供是因为调用方还要自己追加 `fnval` 之类的固定参数——统一走这里，
     * 避免有人在签名后又往 query 末尾塞参数（那会让签名立刻失效，且症状是 -352，
     * 极难排查）。
     */
    fun buildQuery(params: Map<String, String>, mixinKey: String, timestampSeconds: Long): String =
        sign(params, mixinKey, timestampSeconds).query

    /** 签名结果。`query` 已是可直接拼到 URL 上的完整串。 */
    data class SignedQuery(
        val query: String,
        val wts: Long,
        val wRid: String,
    )

    /** 剔除签名前必须过滤的字符。 */
    private fun filterValue(value: String): String {
        if (value.none { it in FILTERED_CHARS }) return value
        return value.filterNot { it in FILTERED_CHARS }
    }

    /**
     * 等价于 Python `urllib.parse.quote_plus(value, safe="")`。
     *
     * 为什么刻意对齐 Python 而不是用 `java.net.URLEncoder`：
     * `URLEncoder` 把 `~` 编成 `%7E`、把 `*` 保留成 `*`，与前端 `encodeURIComponent`
     * 和 Python 的 safe 集合都不同。我们的签名验证是用 Python 的 urlencode 做的，
     * 所以这里逐字符对齐它，保证「验证过的写法」和「上线的写法」是同一套。
     *
     * 规则：字母 / 数字 / `_` / `.` / `-` / `~` 原样保留；空格变 `+`；其余变大写 `%XX`。
     */
    private fun encodeQueryComponent(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xFF
            when {
                code == 0x20 -> builder.append('+')
                code in 0x30..0x39 || // 0-9
                    code in 0x41..0x5A || // A-Z
                    code in 0x61..0x7A || // a-z
                    code == 0x5F || // _
                    code == 0x2E || // .
                    code == 0x2D || // -
                    code == 0x7E -> builder.append(code.toChar()) // ~
                else -> {
                    builder.append('%')
                    builder.append(HEX_UPPER[code shr 4])
                    builder.append(HEX_UPPER[code and 0x0F])
                }
            }
        }
        return builder.toString()
    }

    private val HEX_UPPER: CharArray = "0123456789ABCDEF".toCharArray()

    /** MD5 小写 hex。用 MessageDigest 而不是自实现，避免手写轮函数出错。 */
    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.encodeToByteArray())
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val code = byte.toInt() and 0xFF
            builder.append(HEX_LOWER[code shr 4])
            builder.append(HEX_LOWER[code and 0x0F])
        }
        return builder.toString()
    }

    private val HEX_LOWER: CharArray = "0123456789abcdef".toCharArray()
}
