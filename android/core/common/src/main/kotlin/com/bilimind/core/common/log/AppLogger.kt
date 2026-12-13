package com.bilimind.core.common.log

import android.util.Log

/**
 * 全局日志。所有输出都会经过 [redact] 脱敏，禁止直接 Log.d 输出网络请求内容。
 */
object AppLogger {

    private const val PREFIX = "BiliMind"

    /** 统一脱敏规则：API Key、Bearer Token、Cookie、常见 query 参数。 */
    private val PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)(sk-[A-Za-z0-9_\-]{4})[A-Za-z0-9_\-]{8,}""") to "$1***",
        Regex("""(?i)(bearer\s+)[A-Za-z0-9_\-\.]{8,}""") to "$1***",
        Regex("""(?i)(authorization["']?\s*[:=]\s*["']?)[^\s"',}]{8,}""") to "$1***",
        Regex("""(?i)(cookie["']?\s*[:=]\s*["']?)[^\s"',}]{8,}""") to "$1***",
        Regex("""(?i)(SESSDATA=)[^;&\s"']{4,}""") to "$1***",
        Regex("""(?i)(bili_jct=)[^;&\s"']{4,}""") to "$1***",
        Regex("""(?i)(access_token=)[^&\s"']{4,}""") to "$1***",
        Regex("""(?i)(api[_-]?key["']?\s*[:=]\s*["']?)[^\s"',}]{8,}""") to "$1***",
    )

    fun redact(input: String?): String {
        // 显式写 `input == null` 而不是 `isNullOrEmpty()`：后者对 `String?` 的 smart cast
        // 在 Kotlin 2.2 的某些调用形态下不被采纳，导致下面的 `out` 被推断成 `String?`，
        // 而 `Regex.replace(CharSequence, String)` 拒绝可空实参，编译直接失败。
        if (input == null || input.isEmpty()) return ""
        var out: String = input
        for ((regex, replacement) in PATTERNS) {
            out = regex.replace(out, replacement)
        }
        return out
    }

    fun d(tag: String, msg: String) {
        Log.d(fullTag(tag), redact(msg))
    }

    fun i(tag: String, msg: String) {
        Log.i(fullTag(tag), redact(msg))
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        Log.w(fullTag(tag), redact(msg), t)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(fullTag(tag), redact(msg), t)
    }

    private fun fullTag(tag: String): String = "$PREFIX/$tag".take(60)
}
