package com.bilimind.data.parser.link

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.NetworkErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * 短链解析器：把 `https://b23.tv/xxxxx` 跟跳转还原成真实视频地址。
 *
 * ## 为什么需要手动跟跳转
 *
 * b23.tv 返回 **302**，`Location` 才是真正的 `https://www.bilibili.com/video/BVxxx`。
 * OkHttp 默认会自动跟随重定向，但那样有两个问题：
 * 1. **数不到跳转次数**——B站短链有时会连跳 2~3 次（b23.tv → bilibili.com/xxx →
 *    最终视频页），如果被恶意/异常地连跳几十次，自动跟随即等于让用户手机
 *    在后台静默请求几十次。所以这里**关掉自动跟跳，自己数**，上限 [MAX_REDIRECTS]。
 * 2. **拿不到中间域名**——我们需要判断「跳去了哪里」，如果跳到非 B站域名
 *    （钓鱼站、广告联盟），这**不是解析失败**，而是**非法输入**，
 *    错误文案必须区分：前者提示「稍后重试」，后者提示「这不是 B站链接」。
 *
 * ## 为什么用 newBuilder 而不是 new OkHttpClient
 *
 * `client.newBuilder().followRedirects(false).build()` **共享**原 client 的
 * 连接池、线程池、拦截器（UA/Referer/脱敏日志），只是覆盖一个 flag。
 * 直接 new 一个 OkHttpClient 会多出一整套连接池和线程池，是内存泄漏的经典来源。
 */
internal class LinkResolver(
    private val client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * 手动跟跳转，返回最终落地的 URL。
     *
     * 只有 `b23.tv` 这类**已知短链域名**才应该调用它；普通 `www.bilibili.com`
     * 链接直接走 [LinkParser] 就够了，不必多花一次网络往返。
     */
    suspend fun resolveShortLink(shortUrl: String): AppResult<String> =
        withContext(Dispatchers.IO) { followRedirects(shortUrl) }

    /**
     * 跟跳转的真正实现。
     *
     * ## 为什么拆成独立函数而不是写在 `withContext { }` 里
     *
     * 主体是 `while (true) { ... }`，所有出口都是 `return`。写成 lambda 时
     * lambda 的**最后一个表达式**是那个 while 循环，而循环的静态类型是 `Unit`，
     * 于是 `withContext` 的类型推断拿不到 `AppResult<String>`，报
     * 「Return type mismatch: expected AppResult, actual Unit」。
     * 拆成有显式返回类型的普通函数后，while 循环在函数体里，编译器按函数
     * 返回类型检查每个 `return`，就不再有推断问题。
     */
    private suspend fun followRedirects(shortUrl: String): AppResult<String> {
        // 关掉自动跟跳：见类注释第 1 点。
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        var currentUrl = shortUrl
        var hops = 0

        while (true) {
            if (hops >= MAX_REDIRECTS) {
                return AppResult.Failure(
                    AppError(
                        code = ErrorCode.SHORT_URL_FAILED,
                        message = "短链跳转次数过多（超过 $MAX_REDIRECTS 次），已停止",
                        detail = "hops=$hops last=$currentUrl",
                        retryable = false,
                    ),
                )
            }

            val request = try {
                Request.Builder()
                    .url(currentUrl)
                    // 用 HEAD 省流量：我们只要 Location，不关心页面内容。
                    .head()
                    .build()
            } catch (e: IllegalArgumentException) {
                // OkHttp 对非法 URL 抛 IllegalArgumentException（不是 IOException）。
                return AppResult.Failure(
                    AppError(
                        code = ErrorCode.INVALID_URL,
                        message = "短链地址格式不正确",
                        detail = "bad url: $currentUrl (${e.message})",
                        retryable = false,
                        cause = e,
                    ),
                )
            }

            val response = try {
                noRedirectClient.newCall(request).execute()
            } catch (e: IOException) {
                return AppResult.Failure(
                    NetworkErrors.fromIOException(e).let { netError ->
                        // 保留网络错误分类，但补上「短链解析失败」的上下文，
                        // 否则用户只看到「网络错误」，不知道是哪一步。
                        netError.copy(
                            message = "短链解析失败：${netError.message}",
                            detail = "short_link $shortUrl -> $currentUrl | ${netError.detail ?: ""}",
                        )
                    },
                )
            }

            response.use {
                val location = it.header("Location")
                val code = it.code

                // 3xx 且带 Location → 继续跟。
                if (code in 300..399) {
                    if (location.isNullOrBlank()) {
                        return AppResult.Failure(
                            AppError(
                                code = ErrorCode.SHORT_URL_FAILED,
                                message = "短链跳转失败（服务器未返回跳转地址）",
                                detail = "http=$code no_location at $currentUrl",
                                retryable = true,
                            ),
                        )
                    }
                    val next = absolutize(location, currentUrl)
                        ?: return AppResult.Failure(
                            AppError(
                                code = ErrorCode.SHORT_URL_FAILED,
                                message = "短链跳转失败（跳转地址无法识别）",
                                detail = "location=$location base=$currentUrl",
                                retryable = true,
                            ),
                        )

                    // 关键判定：跳到非 B站域名 → 非法输入，不是解析失败。
                    val host = LinkParser.hostOf(next)
                    if (host == null || !LinkParser.isBilibiliHost(host)) {
                        return AppResult.Failure(
                            AppError(
                                code = ErrorCode.INVALID_URL,
                                message = "该短链跳转到了非 B站地址（$host），已停止解析",
                                detail = "redirect_to_non_bilibili host=$host from=$currentUrl",
                                retryable = false,
                            ),
                        )
                    }

                    hops += 1
                    currentUrl = next
                    continue
                }

                // 200 说明短链直接返回了页面而不是跳转。这种情况在 b23.tv 上偶尔出现
                // （例如短链已失效，返回一个提示页）。把当前 URL 交回去，让上层
                // 从 URL 里再找 BV 号；找不到就会得到 INVALID_URL。
                if (code in 200..299) {
                    return AppResult.Success(currentUrl)
                }

                // 4xx/5xx：短链服务本身出错。
                return AppResult.Failure(
                    AppError(
                        code = ErrorCode.SHORT_URL_FAILED,
                        message = "短链解析失败（HTTP $code）",
                        detail = "http=$code at $currentUrl",
                        retryable = code >= 500,
                    ),
                )
            }
        }
    }

    /**
     * 把可能相对的 `Location` 补成绝对 URL。
     *
     * OkHttp 的 `HttpUrl.resolve()` 处理了相对路径的各种情况，比自己拼字符串可靠。
     * 但 `Location` 也可能本身就是完整的（绝大多数情况），此时 resolve 会原样返回。
     */
    private fun absolutize(location: String, baseUrl: String): String? {
        // `//host/path` 形式：协议相对，补 https。
        if (location.startsWith("//")) return "https:$location"
        if (location.startsWith("http://") || location.startsWith("https://")) return location
        return runCatching {
            // OkHttp 5 把 `HttpUrl.Companion.parse(String)` 标成 deprecated，
            // 替代品是扩展函数 `String.toHttpUrlOrNull()`——解析失败返回 null
            // 而不是抛异常，正好和这里的「补不出绝对地址就返回 null」语义一致。
            baseUrl.toHttpUrlOrNull()?.resolve(location)?.toString()
        }.getOrNull()
    }

    companion object {
        /**
         * 跳转次数上限。
         *
         * 正常 B站短链 1~2 跳就落地；留 5 次余量足以覆盖「短链 → 中转页 → 视频页」
         * 这类正常链路，又能挡住异常循环。取 5 而不是更大，是因为每多一跳都是
         * 一次真实网络请求，用户不该为异常链接白等。
         */
        const val MAX_REDIRECTS: Int = 5
    }
}
