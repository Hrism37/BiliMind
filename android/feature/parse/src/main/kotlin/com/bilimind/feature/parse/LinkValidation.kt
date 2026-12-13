package com.bilimind.feature.parse

/**
 * 本地链接校验：返回 null 表示「看起来像个视频链接」，否则返回可直接给用户看的原因。
 *
 * 为什么在 feature 模块里再实现一份、而不复用 `:app` 里的同名函数：
 * `:app` 是组合根，依赖方向只有 `:app → feature`，feature 反向依赖 :app 会形成循环依赖；
 * 而把它提升到 `:core:common` 属于跨模块改动，不在本次任务允许写入的范围内。
 * 两份实现都只有二十行且都有单测兜底（见 [LinkValidationTest]），
 * 重复的维护成本低于破坏模块依赖方向的成本。
 *
 * 为什么刻意宽松：只拦「明显不是链接」的输入。b23.tv 短链、AV 号、带 `?p=` 参数的完整链接、
 * 整段分享文案都真实出现在用户输入里，这里拦得越严误伤越多。真正的格式解析交给 `:data:parser`，
 * 那边失败会以 INVALID_URL 回到 UI，同样是可读文案——本地校验只负责省掉一次必然失败的联网。
 */
fun validateLinkInput(raw: String): String? {
    // 先 trim 再判断：用户从别处粘贴时常带首尾空白和换行，
    // 不先归一化会把「空格 + 链接」误判成非法输入。
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "请输入视频链接或 BV 号"
    if (trimmed.length < 2) return "输入太短，请检查是否完整粘贴"

    val lower = trimmed.lowercase()

    // 以协议、短链域名、BV 号、AV 号开头的，直接放行。
    // `av` 后必须紧跟数字，避免把英文单词（如 "avalon"）当成 AV 号。
    val looksLikeLink = lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("b23.tv/") ||
        lower.startsWith("bv") ||
        (lower.startsWith("av") && lower.getOrNull(2)?.isDigit() == true)

    // 分享文案里通常前面还有一段推广文字，链接不在开头，
    // 所以只要整体包含域名或 BV 号也放行。
    val containsLink = lower.contains("bilibili.com") ||
        lower.contains("b23.tv") ||
        BV_PATTERN.containsMatchIn(trimmed)

    return if (looksLikeLink || containsLink) null else "没有识别到视频链接或 BV 号"
}

/**
 * BV 号形如 `BV1xx411c7mD`：前缀 BV + 10 位大小写字母数字。
 *
 * 只用于「有没有」这一层判断，不做严格解码校验——
 * BV 号真正的合法性由 B 站接口决定，本地无法可靠判定版本差异。
 */
private val BV_PATTERN = Regex("[Bb][Vv][0-9A-Za-z]{10}")
