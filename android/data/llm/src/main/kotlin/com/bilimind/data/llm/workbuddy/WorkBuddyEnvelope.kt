package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull

/**
 * 上游统一响应信封：`{"code":0,"msg":"OK","data":{...}}`。
 *
 * 为什么 data 是泛型而不是 JsonElement：
 * - 上层（catalog / auth）希望直接 `decodeData(raw, WbCatalogData.serializer())`
 *   拿到强类型对象，泛型信封能省掉一次手工取值。
 * - 传输层本身只关心 code/msg，用 `WbEnvelope<JsonElement>` 即可。
 *
 * 为什么另给一套手工解析（[WbEnvelopeCodec.parse]）而不是只靠 `decodeFromString`：
 * 上游响应会随版本加字段（实测就有 displayMsg / retry_policy 这类文档没提全的），
 * 一旦调用方传进来的 Json 没开 ignoreUnknownKeys，强解就会整体失败。
 * 手工解析对未知字段天然免疫，且能把 `code` 是字符串 `"0"` 这种脏数据也吃掉。
 */
@Serializable
data class WbEnvelope<T>(
    val code: Int = -1,
    val msg: String? = null,
    val requestId: String? = null,
    /** 上游给的本地化文案，优先展示 zh。 */
    val displayMsg: WbDisplayMsg? = null,
    val data: T? = null,
)

/**
 * 上游的本地化错误文案。实测字段是 `en` / `zh` / `zh-hant`。
 * 注意 JSON key 里带连字符，必须用 @SerialName 映射，否则 Kotlin 标识符写不出来。
 */
@Serializable
data class WbDisplayMsg(
    val en: String? = null,
    val zh: String? = null,
    @SerialName("zh-hant") val zhHant: String? = null,
) {
    /** 取一条能直接展示的文案：zh → zh-hant → en。 */
    fun preferred(): String? = sequenceOf(zh, zhHant, en).firstOrNull { !it.isNullOrBlank() }
}

/**
 * 宽松 Json 实例：忽略未知字段、容忍非标准字面量。
 * 单测与运行时共用，避免"测试里宽松、线上严格"的两套行为。
 */
val WB_JSON: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
}

/** 信封解析工具。 */
object WbEnvelopeCodec {

    /**
     * 把原始响应体解析成信封。**失败返回 null 而不是抛异常**：
     * 传输层要在"连信封都解析不了"时走 HTTP 状态码兜底，不能因此崩掉。
     */
    fun parse(raw: String?, json: Json = WB_JSON): WbEnvelope<JsonElement>? {
        if (raw.isNullOrBlank()) return null
        val obj = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        return WbEnvelope(
            code = readInt(obj, "code") ?: -1,
            msg = readString(obj, "msg"),
            // 上游有的接口用 requestId，有的用 request_id，都收。
            requestId = readString(obj, "requestId") ?: readString(obj, "request_id"),
            displayMsg = readDisplayMsg(obj["displayMsg"]),
            data = obj["data"],
        )
    }

    /**
     * 解析并把 data 解成强类型。data 缺失或解不动时返回 data=null 的信封，
     * 保留 code/msg 供上层判断——这样"业务报错但结构不符预期"仍能报出正确文案。
     */
    fun <T> parseTyped(
        raw: String?,
        dataSerializer: KSerializer<T>,
        json: Json = WB_JSON,
    ): WbEnvelope<T>? {
        val base = parse(raw, json) ?: return null
        val typed: T? = base.data?.let { element ->
            runCatching { json.decodeFromJsonElement(dataSerializer, element) }.getOrNull()
        }
        return WbEnvelope(
            code = base.code,
            msg = base.msg,
            requestId = base.requestId,
            displayMsg = base.displayMsg,
            data = typed,
        )
    }

    /** 只要 data 的便捷入口。 */
    fun <T> decodeData(raw: String?, dataSerializer: KSerializer<T>, json: Json = WB_JSON): T? =
        parseTyped(raw, dataSerializer, json)?.data

    /** `code` 可能是数字也可能是字符串，两种都吃。 */
    private fun readInt(obj: JsonObject, key: String): Int? {
        val p = obj[key] as? JsonPrimitive ?: return null
        if (p is kotlinx.serialization.json.JsonNull) return null
        p.intOrNull?.let { return it }
        return p.contentOrNull?.trim()?.toIntOrNull()
    }

    private fun readString(obj: JsonObject, key: String): String? {
        val p = obj[key] as? JsonPrimitive ?: return null
        if (p is kotlinx.serialization.json.JsonNull) return null
        return p.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun readDisplayMsg(element: JsonElement?): WbDisplayMsg? {
        val obj = element as? JsonObject ?: return null
        val msg = WbDisplayMsg(
            en = readString(obj, "en"),
            zh = readString(obj, "zh"),
            zhHant = readString(obj, "zh-hant"),
        )
        return if (msg.preferred() == null) null else msg
    }
}

/**
 * 上游 code → 全应用 ErrorCode（docs 第 6 节）。
 *
 * 12151（账号资料为空）刻意映射成 UNKNOWN：它**不是错误**，
 * 上层看到它应当改打 [WorkBuddyWire.PATH_LOGIN_ACCOUNT]，不该直接报给用户。
 */
fun mapErrorCode(code: Int): ErrorCode = when (code) {
    WorkBuddyWire.WB_CODE_NON_STREAM_UNSUPPORTED,
    WorkBuddyWire.WB_CODE_MISSING_SESSION,
    WorkBuddyWire.WB_CODE_UA_REJECTED,
    -> ErrorCode.PROVIDER_UNSUPPORTED

    WorkBuddyWire.WB_CODE_NO_PERMISSION -> ErrorCode.NO_PERMISSION

    WorkBuddyWire.WB_CODE_SESSION_EXPIRED -> ErrorCode.API_KEY_INVALID

    else -> ErrorCode.UNKNOWN
}

/**
 * 用户可见文案。优先级严格按文档第 6 节：
 * `displayMsg.zh`（上游写好的中文，最准确）→ `msg`（上游英文/混合）→ 兜底中文。
 *
 * 为什么兜底要按 HTTP 状态分：`msg` 常常是 "OK" 或者干脆没有，
 * 直接拼上去会出现"请求失败：OK"这种给用户看的垃圾。
 */
fun wbErrorMessage(envelope: WbEnvelope<*>?, httpStatus: Int): String {
    envelope?.displayMsg?.preferred()?.let { if (it.isNotBlank()) return it }
    val msg = envelope?.msg
    if (!msg.isNullOrBlank() && !msg.equals("OK", ignoreCase = true)) return msg
    // HTTP 200 时状态码兜底毫无信息量，改用 code 语义兜底。
    if (httpStatus in 200..299) {
        return codeFallbackText(envelope?.code ?: -1)
    }
    return httpFallbackText(httpStatus)
}

/** 直接吃原始响应体的重载：传输层拿不到强类型信封时用。 */
fun wbErrorMessage(rawBody: String?, httpStatus: Int): String =
    wbErrorMessage(WbEnvelopeCodec.parse(rawBody), httpStatus)

private fun codeFallbackText(code: Int): String = when (code) {
    WorkBuddyWire.WB_CODE_OK -> "请求成功"
    WorkBuddyWire.WB_CODE_NON_STREAM_UNSUPPORTED -> "该模型不支持非流式请求"
    WorkBuddyWire.WB_CODE_MISSING_SESSION -> "缺少会话标识，请重新发起对话"
    WorkBuddyWire.WB_CODE_NO_PERMISSION -> "当前账号没有使用该模型的权限"
    WorkBuddyWire.WB_CODE_ACCOUNT_EMPTY -> "账号资料暂时不可用"
    WorkBuddyWire.WB_CODE_SESSION_EXPIRED -> "登录状态已失效，请重新登录"
    WorkBuddyWire.WB_CODE_UA_REJECTED -> "客户端版本校验失败，请升级应用后重试"
    else -> "上游返回了未知错误（code $code）"
}

private fun httpFallbackText(httpStatus: Int): String = when (httpStatus) {
    400 -> "请求参数不被上游接受"
    401 -> "登录状态已失效，请重新登录"
    403 -> "当前账号无权访问该功能"
    404 -> "接口路径不存在，可能上游版本已变更"
    408 -> "上游处理超时，请稍后重试"
    413 -> "提交内容超出上游限制"
    429 -> "请求过于频繁，请稍后重试"
    in 500..599 -> "上游服务暂时不可用，请稍后重试"
    else -> "请求失败（HTTP $httpStatus）"
}

/**
 * 是否需要刷新 token（docs 第 5 节：三者任一）。
 *
 * 放在信封层是因为三个判据里有两个要看响应体，属于"响应语义"而不是传输细节；
 * 传输层只负责把结果包成 detail="auth_expired" 的 Failure，**刷新动作交给上层**，
 * 这样传输层保持无状态、可重入。
 */
fun isWbAuthExpired(httpStatus: Int, rawBody: String?): Boolean {
    if (httpStatus == 401) return true
    val body = rawBody ?: return false
    if (body.contains(WorkBuddyWire.OFFLINE_SESSION_TEXT, ignoreCase = true)) return true
    // 用字符串包含而不是解析信封：错误体可能不是合法 JSON（网关层直接吐 HTML），
    // 而 12153 这个数字出现在别处的概率极低。
    if (body.contains(WorkBuddyWire.WB_CODE_SESSION_EXPIRED.toString())) return true
    return false
}

/**
 * 会话失效的统一错误。detail 固定成 `auth_expired`，cause 固定是 [WorkBuddyAuthExpired]，
 * 上层任一方式都能辨识（字符串给日志看，类型给 `when` 用）。
 *
 * 抽成独立函数是为了让"HTTP 200 但响应体里藏着 12153"这条路径复用同一份文案，
 * 避免两处各写一遍中文导致不一致。
 */
fun wbAuthExpiredError(): AppError = AppError(
    code = ErrorCode.API_KEY_INVALID,
    message = "WorkBuddy 登录状态已失效，请重新登录",
    detail = "auth_expired",
    retryable = false,
    cause = WorkBuddyAuthExpired(),
)

/** 把 HTTP 失败包装成结构化错误，供传输层复用。 */
fun wbHttpError(httpStatus: Int, rawBody: String?): AppError {
    if (isWbAuthExpired(httpStatus, rawBody)) {
        return wbAuthExpiredError()
    }
    val envelope = WbEnvelopeCodec.parse(rawBody)
    val mapped = mapErrorCode(envelope?.code ?: -1)
    val message = wbErrorMessage(envelope, httpStatus)
    val code = when {
        mapped != ErrorCode.UNKNOWN -> mapped
        httpStatus == 429 -> ErrorCode.RATE_LIMITED
        httpStatus == 408 -> ErrorCode.PROVIDER_TIMEOUT
        httpStatus == 413 -> ErrorCode.CONTEXT_OVERFLOW
        httpStatus == 403 -> ErrorCode.NO_PERMISSION
        httpStatus == 404 -> ErrorCode.PROVIDER_UNSUPPORTED
        httpStatus in 500..599 -> ErrorCode.NETWORK
        else -> ErrorCode.UNKNOWN
    }
    return AppError(
        code = code,
        message = message,
        detail = "HTTP $httpStatus / code ${envelope?.code ?: -1}",
        retryable = code == ErrorCode.RATE_LIMITED ||
            code == ErrorCode.NETWORK ||
            code == ErrorCode.PROVIDER_TIMEOUT,
    )
}

/**
 * 会话失效标记异常。
 *
 * 为什么要有一个专门的异常类型而不是只靠 detail 字符串：
 * 上层 provider 需要在 `error.cause is WorkBuddyAuthExpired` 时决定"刷新后重试一次"，
 * 类型判断比字符串比较更难写错，也不会被脱敏/改写影响。
 */
class WorkBuddyAuthExpired(message: String = "WorkBuddy session expired") : Exception(message)
