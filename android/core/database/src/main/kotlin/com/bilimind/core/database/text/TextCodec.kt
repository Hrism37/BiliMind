package com.bilimind.core.database.text

/**
 * 把 [Map] 编解码成单列文本。
 *
 * 为什么手写而不上 kotlinx.serialization：`:core:database` 的 build.gradle.kts 里**没有**
 * serialization 插件，也没有 `kotlinx-serialization-json` 依赖；而依赖清单由 lead 维护，
 * 本任务明确禁止自行往 libs.versions.toml 里加东西。为了不把一个纯文本编解码需求变成
 * 一次跨模块的依赖变更，这里用「百分号转义 + 分号分隔」实现，行为完全可测。
 *
 * 为什么不用 `k=v&k=v` 直接拼：值里可能含 `=`、`;`、换行（HTTP 头的值理论上不含换行，
 * 但任务路径、错误文本之类的字符串并不保证），不转义就会解不回来。这里对 `%` `;` `=` 三个
 * 字符做百分号转义，编码后天然可逆。
 */
object TextCodec {

    private const val PAIR_SEPARATOR = ';'
    private const val KEY_VALUE_SEPARATOR = '='

    /** 编码键值对集合。空 Map 编码成空串。 */
    fun encodeMap(map: Map<String, String>): String {
        if (map.isEmpty()) return ""
        return map.entries.joinToString(PAIR_SEPARATOR.toString()) { (k, v) ->
            escape(k) + KEY_VALUE_SEPARATOR + escape(v)
        }
    }

    /**
     * 解码 [encodeMap] 的结果。
     *
     * 容错策略：坏片段（没有 `=` 的、或百分号转义不完整的）直接跳过而不是抛异常——
     * 一行历史数据损坏不该让整个下载任务读不出来。缺失的键值对由调用方用默认值兜底。
     */
    fun decodeMap(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split(PAIR_SEPARATOR)) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf(KEY_VALUE_SEPARATOR)
            if (idx <= 0) continue
            out[unescape(pair.substring(0, idx))] = unescape(pair.substring(idx + 1))
        }
        return out
    }

    /**
     * 编码 Long 列表成逗号分隔文本。
     *
     * 这里不需要转义：Long 的十进制表示只含数字和负号，逗号不可能出现在元素内部。
     */
    fun encodeLongList(values: List<Long>): String =
        values.joinToString(",")

    /** 解码 [encodeLongList] 的结果；无法解析的片段跳过。 */
    fun decodeLongList(raw: String?): List<Long> {
        if (raw.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Long>()
        for (part in raw.split(',')) {
            val v = part.trim().toLongOrNull()
            if (v != null) out.add(v)
        }
        return out
    }

    private fun escape(s: String): String {
        if (s.indexOf('%') < 0 && s.indexOf(PAIR_SEPARATOR) < 0 && s.indexOf(KEY_VALUE_SEPARATOR) < 0) {
            return s
        }
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '%' -> sb.append("%25")
                PAIR_SEPARATOR -> sb.append("%3B")
                KEY_VALUE_SEPARATOR -> sb.append("%3D")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun unescape(s: String): String {
        if (s.indexOf('%') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '%' && i + 2 < s.length) {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar())
                    i += 3
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }
}
