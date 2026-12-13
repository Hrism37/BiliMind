package com.bilimind.feature.home

/**
 * 本地链接校验：返回 null 表示「看起来像个视频链接」，否则返回可直接给用户看的原因。
 *
 * 为什么在 feature 模块里再实现一份、而不复用 `:app` 里的同名函数：
 * 依赖方向是 `:app → feature`，feature 反向依赖 :app 会形成循环依赖；
 * 提到 `:core:common` 属于跨模块改动，不在本次任务可写范围内。
 * feature:parse 里也有一份**独立实现**（那边有自己的单测兜底）。
 * 两处重复合计不到三十行，维护成本低于破坏模块依赖边界的成本。
 *
 * 为什么刻意宽松：只拦「明显不是链接」的输入。b23.tv 短链、AV 号、带 `?p=` 的完整链接、
 * 整段分享文案都真实出现在用户输入里。真正的格式判定交给解开层的解析请求，
 * 那边失败会以 INVALID_URL 回到界面，同样给出可读文案。
 */
internal fun validateLinkInput(raw: String): String? {
    // 先 trim：用户从别处粘贴时常带首尾空白与换行，不归一化会把合法输入判成非法。
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "请输入视频链接或 BV 号"
    if (trimmed.length < 2) return "输入太短，请检查是否完整粘贴"

    val lower = trimmed.lowercase()

    // `av` 后必须紧跟数字，避免把 "avatar" 之类的英文单词当成 AV 号。
    val looksLikeLink = lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("b23.tv/") ||
        lower.startsWith("bv") ||
        (lower.startsWith("av") && lower.getOrNull(2)?.isDigit() == true)

    // 分享文案里链接常不在开头，只要整体含域名或 BV 号也放行。
    val containsLink = lower.contains("bilibili.com") ||
        lower.contains("b23.tv") ||
        BV_PATTERN.containsMatchIn(trimmed)

    return if (looksLikeLink || containsLink) null else "没有识别到视频链接或 BV 号"
}

/** BV 号形如 `BV1xx411c7mD`：前缀 BV + 10 位大小写字母数字。 */
private val BV_PATTERN = Regex("[Bb][Vv][0-9A-Za-z]{10}")
