package com.bilimind.app.di

import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.parser.api.CookieProvider

/**
 * 从加密存储读用户自己的 B站 Cookie，供 BiliParserImpl 在解析、取字幕、下载音频时使用。
 *
 * 为什么每次请求都现读 [SecretStore] 而不是在构造时缓存：
 * - 设置页保存/删除后立刻生效，用户不需要杀进程重进；
 * - Cookie 是登录凭据，不在内存里多留一份副本。
 *
 * 契约要点（以 `BiliHttp` 的实际用法为准）：
 * [CookieProvider.cookieHeader] 返回的是完整 Cookie 头的**值**（如
 * `SESSDATA=xxx; bili_jct=yyy`），不带 `Cookie: ` 前缀——`BiliHttp` 直接把它交给
 * OkHttp 的 `Request.Builder.header("Cookie", cookie)`。
 */
class SecretBackedCookieProvider(
    private val secretStore: SecretStore,
) : CookieProvider {

    /**
     * 当前生效的 Cookie；未配置、读失败或归一化后为空时返回 null（匿名访问）。
     *
     * 读失败不抛异常：解析/字幕请求不带 Cookie 也大多能工作（只是画质与字幕受限），
     * 为一个 Keystore 抖动让整个解析失败不值得；设置页自己会通过 SecretStore 明确报错。
     */
    override suspend fun cookieHeader(): String? {
        val stored = when (val result = secretStore.get(SecretKeys.BILI_COOKIE)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> null
        }
        return normalizeCookieHeader(stored)
    }

    /** 与 [cookieHeader] 走同一套归一化，避免「状态显示已配置、请求却没带 Cookie」的不一致。 */
    override suspend fun hasCookie(): Boolean = cookieHeader() != null
}

/**
 * 把用户粘贴的内容整成可安全放进请求头的单行 Cookie 值。
 *
 * - 去掉首尾空白；纯空白视为未配置（SecretStore 里空串等价于删除）。
 * - 去掉从 DevTools / curl 复制时常带的 `Cookie:` 前缀，否则会变成
 *   `Cookie: Cookie: SESSDATA=...`，服务端不认。
 * - 去掉 CR/LF：`Request.Builder.header` 遇到换行会抛 IllegalArgumentException，
 *   而那次调用在 `BiliHttp` 的 try 之外，异常会逃出 AppResult 直接抛给调用方。
 */
private fun normalizeCookieHeader(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val withoutPrefix = if (trimmed.startsWith("cookie:", ignoreCase = true)) {
        trimmed.substring("cookie:".length).trim()
    } else {
        trimmed
    }
    return withoutPrefix
        .replace("\r", "")
        .replace("\n", " ")
        .trim()
        .takeIf { it.isNotEmpty() }
}
