package com.bilimind.data.parser.api

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.NetworkErrors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * B站业务错误码 → 我们的 [ErrorCode] 的映射。
 *
 * ## 为什么必须单独做这一层
 *
 * B站所有接口的 HTTP 状态码都是 **200**，真正的错误在 body 的 `code` 里。
 * 如果只看 `response.isSuccessful`，一个「视频不存在」会被当成成功，
 * 然后在解析 `data` 时炸成 NPE —— 用户看到的是「未知错误」，
 * 而真相是链接里 BV 号打错了一个字符。
 *
 * 实测过的码（不是照抄资料）：
 * - `-404` 视频不存在
 * - `-352` 风控校验失败（WBI 签名错误 / 缺失）
 * - `-101` 账号未登录
 * - `-403` 权限不足（付费、大会员专享）
 * - HTTP 412 —— 缺 `wts` 时返回 **HTML 风控页**而不是 JSON，所以 412 必须在读 body 之前处理
 */
internal object BiliErrorCodes {

    /** 视频不存在 / BV 号无效。 */
    const val NOT_FOUND: Int = -404

    /** 啥都木有（B站原文），同样是找不到。 */
    const val NOT_FOUND_ALT: Int = 62002

    /** 风控校验失败：WBI 签名不对或缺失。 */
    const val RISK_CONTROL: Int = -352

    /** 账号未登录。 */
    const val NOT_LOGGED_IN: Int = -101

    /** 权限不足。 */
    const val FORBIDDEN: Int = -403

    /** 请求过于频繁。 */
    const val RATE_LIMIT: Int = -509

    /** 参数错误。 */
    const val BAD_REQUEST: Int = -400

    /**
     * 把 B站业务码翻译成结构化错误。
     *
     * @param code body 里的 `code`
     * @param message body 里的 `message`（B站原文，用于 detail）
     * @param context 出错的操作，例如 "获取视频信息"
     */
    fun toError(code: Int, message: String, context: String): AppError = when (code) {
        NOT_FOUND, NOT_FOUND_ALT -> AppError(
            code = ErrorCode.VIDEO_NOT_FOUND,
            message = "$context：视频不存在或已被删除，请检查链接",
            detail = "bili_code=$code msg=$message",
            retryable = false,
        )

        RISK_CONTROL -> AppError(
            code = ErrorCode.UNKNOWN,
            // 按 docs/02-风险清单.md R-03 的约定：接口变更时如实提示，不假装是网络问题。
            message = "B站接口校验未通过（风控），可能是接口已变更，请稍后重试或等待更新",
            detail = "bili_code=$code msg=$message",
            // 可重试：有时只是 WBI key 缓存过期，重新取 key 就能好。
            retryable = true,
        )

        NOT_LOGGED_IN -> AppError(
            code = ErrorCode.NO_PERMISSION,
            message = "该内容需要登录后才能访问，请在设置中配置你自己的 B站 Cookie",
            detail = "bili_code=$code msg=$message",
            retryable = false,
        )

        FORBIDDEN -> AppError(
            code = ErrorCode.NO_PERMISSION,
            // 合规红线：不提供任何绕过手段，只提示原因。
            message = "无权访问该视频（可能需要大会员或已购买），本应用不提供绕过方式",
            detail = "bili_code=$code msg=$message",
            retryable = false,
        )

        RATE_LIMIT -> AppError(
            code = ErrorCode.RATE_LIMITED,
            message = "请求过于频繁，已被 B站限流，请稍后再试",
            detail = "bili_code=$code msg=$message",
            retryable = true,
        )

        BAD_REQUEST -> AppError(
            code = ErrorCode.INVALID_URL,
            message = "$context：请求参数不被接受",
            detail = "bili_code=$code msg=$message",
            retryable = false,
        )

        else -> AppError(
            code = ErrorCode.UNKNOWN,
            message = "$context 失败（B站返回 code=$code）",
            detail = "bili_code=$code msg=$message",
            // 未知业务码可能是临时的服务端抖动，标成可重试；但 -1 这类通常是参数问题。
            retryable = code != -1,
        )
    }
}

/**
 * 极简 HTTP 传输层。**只做三件事**：拼请求、读 body、把异常/状态码/业务码翻成 AppResult。
 *
 * ## 为什么不用 Retrofit
 *
 * 本模块只有 5 个 GET 接口，且每个接口的外层信封结构略有差异。Retrofit 会引入
 * 反射与额外依赖，而 [AppResult] 的错误语义（业务码 vs HTTP 码 vs 网络异常）
 * 还是得手写转换器。直接用 OkHttp 反而更短、更可控。
 *
 * ## 必须复用 [OkHttpClient]
 *
 * 构造函数注入，**不自己 new**。组合根传的是 `HttpClientFactory.bilibili`，
 * 它已经装了 UA/Referer 拦截器、脱敏日志、连接池。自己 new 会丢掉这些，
 * 而且每次 new 都新建一个连接池 + 线程池，是典型的内存泄漏源。
 *
 * ## OkHttp 5.x 注意
 *
 * `response.body` 在 5.x 是**非空**的（4.x 可空），所以这里直接 `response.body.string()`
 * 不写 `?.`，也不写 `!!`。写成 4.x 的 `response.body?.string()` 会编译不过。
 */
internal class BiliHttp(
    private val client: OkHttpClient,
    private val json: Json,
    private val cookieProvider: CookieProvider,
    /**
     * 阻塞 IO 所在的调度器。
     *
     * 默认 [Dispatchers.IO]，但**必须可注入**：单测要用 `UnconfinedTestDispatcher`
     * 才能确定性等待，组合根也可能想统一换调度器。写死 `Dispatchers.IO`
     * 会让 `BiliParserImpl(dispatchers = ...)` 这个参数变成摆设。
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /**
     * GET 一个 B站接口并解析成 [T]，**严格判定业务码**。
     *
     * 返回值分三层判定，顺序不能反：
     * 1. **网络异常** → [NetworkErrors.fromIOException]
     * 2. **HTTP 非 2xx** → 412 是风控页（HTML），单独处理；其余交给 fromHttpCode
     * 3. **业务码 code != 0** → [BiliErrorCodes.toError]
     *
     * 只有三层都过了才解析 `data`。这样任何一层出错都有精确错误，不会掉进「未知错误」。
     */
    suspend fun <T> get(
        url: String,
        deserializer: DeserializationStrategy<T>,
        context: String,
    ): AppResult<T> = decodeOrError(
        raw = fetch(url, context, strictBusinessCode = true),
        deserializer = deserializer,
        context = context,
    )

    /**
     * GET 一个 B站接口并解析成 [T]，**跳过业务码判定**。
     *
     * 只为 `x/web-interface/nav` 存在。实测未登录时它返回
     * `{"code":-101,"message":"账号未登录","data":{"wbi_img":{...}}}`：
     * **业务码非 0，但我们要的 `data.wbi_img` 就在里面**。
     *
     * 如果 WBI 密钥的获取走 [get]，会永远拿不到 key —— 而错误信息还会指向
     * 「需要登录」，把排查方向彻底带偏（真实原因是签名体系失效）。
     * 这是全模块**唯一**一处故意忽略业务码的入口，调用方必须自己判断
     * 「解析出来的 data 到底能不能用」。
     */
    suspend fun <T> getIgnoringBusinessCode(
        url: String,
        deserializer: DeserializationStrategy<T>,
        context: String,
    ): AppResult<T> = decodeOrError(
        raw = fetch(url, context, strictBusinessCode = false),
        deserializer = deserializer,
        context = context,
    )

    // -----------------------------------------------------------------------
    // 内部：传输 + 解析
    // -----------------------------------------------------------------------

    /**
     * 发请求，只负责拿到「HTTP 层面成功」的 body 文本。
     *
     * @param strictBusinessCode true 时业务码非 0 直接失败；false 时把 body 原样返回。
     */
    private suspend fun fetch(
        url: String,
        context: String,
        strictBusinessCode: Boolean,
    ): AppResult<String> = withContext(ioDispatcher) {
        val requestBuilder = Request.Builder().url(url).get()

        // Cookie 只在这一处注入。HttpClientFactory 的日志拦截器已对 Cookie 头做脱敏，
        // 且我们从不打印 header，所以 SESSDATA 不会进日志。
        val cookie = cookieProvider.cookieHeader()
        if (!cookie.isNullOrBlank()) {
            requestBuilder.header("Cookie", cookie)
        }

        val request = requestBuilder.build()
        try {
            client.newCall(request).execute().use { response ->
                val raw = response.body.string()

                if (!response.isSuccessful) {
                    // 412 实测返回 HTML 风控页（缺 wts 时），body 不是 JSON。
                    if (response.code == HTTP_PRECONDITION_FAILED) {
                        return@withContext AppResult.Failure(
                            AppError(
                                code = ErrorCode.UNKNOWN,
                                message = "B站风控拦截（HTTP 412），可能是接口参数已变更，请稍后重试",
                                detail = "http=412 $context",
                                retryable = true,
                            ),
                        )
                    }
                    return@withContext AppResult.Failure(
                        NetworkErrors.fromHttpCode(
                            code = response.code,
                            bodySnippet = raw.take(SNIPPET_LIMIT),
                            context = context,
                        ),
                    )
                }

                if (!strictBusinessCode) {
                    return@withContext AppResult.Success(raw)
                }

                // 业务码判定。先解析成 JsonElement 探 code，避免为了读一个 int 解两遍。
                val root: JsonElement? = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                val code: Int = root.readIntOrNull("code") ?: 0

                if (code != 0) {
                    val msg = root.readStringOrNull("message") ?: ""
                    return@withContext AppResult.Failure(BiliErrorCodes.toError(code, msg, context))
                }
                AppResult.Success(raw)
            }
        } catch (e: IOException) {
            AppResult.Failure(NetworkErrors.fromIOException(e))
        }
    }

    /** 把 body 文本解成 [T]。失败时给出「接口可能变更」的精确错误。 */
    private fun <T> decodeOrError(
        raw: AppResult<String>,
        deserializer: DeserializationStrategy<T>,
        context: String,
    ): AppResult<T> = when (raw) {
        is AppResult.Failure -> raw
        is AppResult.Success -> try {
            AppResult.Success(json.decodeFromString(deserializer, raw.data))
        } catch (e: SerializationException) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "$context：返回数据格式无法解析，可能是 B站接口已变更",
                    detail = "SerializationException: ${e.message}",
                    retryable = true,
                    cause = e,
                ),
            )
        } catch (e: IllegalArgumentException) {
            // kotlinx.serialization 在缺必填字段时抛 IllegalArgumentException 而不是
            // SerializationException（例如 body 是 HTML 但 HTTP 200）。
            AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "$context：返回数据格式无法解析，可能是 B站接口已变更",
                    detail = "IllegalArgumentException: ${e.message}",
                    retryable = true,
                    cause = e,
                ),
            )
        }
    }

    private companion object {
        /** 错误 detail 里最多保留多少字符的响应体。够定位问题，又不会把日志撑爆。 */
        const val SNIPPET_LIMIT = 300

        /** HTTP 412 Precondition Failed：B站风控页。 */
        const val HTTP_PRECONDITION_FAILED = 412
    }
}

/** 从 JsonElement 里安全读一个 Int，读不到就返回 null（不抛异常）。 */
internal fun JsonElement?.readIntOrNull(key: String): Int? {
    val element = this ?: return null
    return runCatching { element.jsonObject[key]?.jsonPrimitive?.int }.getOrNull()
}

/** 从 JsonElement 里安全读一个 String，读不到就返回 null。 */
internal fun JsonElement?.readStringOrNull(key: String): String? {
    val element = this ?: return null
    return runCatching { element.jsonObject[key]?.jsonPrimitive?.content }.getOrNull()
}

/**
 * Cookie 来源抽象。
 *
 * ## 为什么要接口而不是直接传 String
 *
 * Cookie 存在 Keystore 加密存储里（docs/01 2.3 节），读取是异步的、可能失败、
 * 而且用户可能随时在设置里改。把「读 Cookie」抽成接口后：
 * - parser 模块不依赖任何存储实现（不引入 Room / Keystore 依赖）；
 * - 单测可以塞一个固定 Cookie 的假实现；
 * - 组合根决定是读加密存储还是读内存缓存。
 *
 * ## 合规约束
 *
 * 实现方**只能**返回用户自己配置的 Cookie。本模块不做任何内置 Cookie、
 * 不做任何形式的公共账号共享，也不上传 Cookie 到任何服务器。
 */
interface CookieProvider {
    /**
     * 返回可直接放进 `Cookie` 头的字符串，例如 `"SESSDATA=xxx; bili_jct=yyy"`。
     *
     * 未配置时返回 null 或空串——调用方必须能正确处理这种「匿名」状态。
     */
    suspend fun cookieHeader(): String?

    /** 是否已配置 Cookie。用于生成「需要登录」vs「该视频确实没有字幕」的区分文案。 */
    suspend fun hasCookie(): Boolean
}

/** 未配置任何 Cookie 时的默认实现，用于匿名浏览与单测。 */
object AnonymousCookieProvider : CookieProvider {
    override suspend fun cookieHeader(): String? = null
    override suspend fun hasCookie(): Boolean = false
}
