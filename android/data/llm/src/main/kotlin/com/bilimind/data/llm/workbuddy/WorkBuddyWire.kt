package com.bilimind.data.llm.workbuddy

/**
 * WorkBuddy CN 网关的"线缆"常量与请求头构造。
 *
 * 为什么全部集中在一个 object 里：
 * - 端点、UA、错误码都是 docs/04-workbuddy-protocol.md 里**实测过**的硬事实。
 *   一旦散落到各文件，最容易被"顺手改成熟悉的形态"——例如把对话端点写成
 *   `/v1/chat/completions`（那是桌面端本地 shim 的入口，打上游直接 404）。
 * - 请求头存在"缺了不报错、但会静默走降级路径"的隐式约束（缺 X-User-Id、
 *   缺 X-Domain 都属于这类），只有集中构造才能保证每条链路的行为一致。
 *
 * 本文件只放常量与纯函数，不发请求、不碰凭据存储，便于单测。
 */
object WorkBuddyWire {

    /** CN 网关。对话 / 模型目录 / OAuth / 刷新都走它。BiliMind 第一版只支持 CN。 */
    const val CN_CHAT_BASE = "https://copilot.tencent.com"

    /**
     * `/v3/config` 的**硬性** UA：不带或带错会 `HTTP 400 / code 12403`
     * （"check ua, get coding copilot version error"）。原样保留，不要美化。
     */
    const val PRODUCT_UA = "WorkBuddy/5.8.3 WorkBuddy/5.8.3 CLI/2.161.0"

    /** 浏览器侧 Origin / Referer，模型目录接口会校验。 */
    const val ORIGIN_CODEBUDDY = "https://www.codebuddy.cn"
    const val REFERER_CODEBUDDY = "https://www.codebuddy.cn/"

    // ---- 路径（不要随手改版本号，尤其 PATH_CHAT）----

    /** 取 OAuth state，POST，body `{}`，需带 [QUERY_PLATFORM_WORKBUDDY]。 */
    const val PATH_AUTH_STATE = "/v2/plugin/auth/state"

    /** 轮询换 token，GET，`?state=<uuid>`。 */
    const val PATH_AUTH_TOKEN = "/v2/plugin/auth/token"

    /** 刷新 accessToken，POST。 */
    const val PATH_AUTH_REFRESH = "/v2/plugin/auth/token/refresh"

    /** 模型目录（62 个模型）。 */
    const val PATH_CONFIG = "/v3/config"

    /**
     * 真实对话端点：**是 /v2 不是 /v1**，且必须 `stream: true`
     * （`stream: false` → HTTP 400 / code 11101）。
     */
    const val PATH_CHAT = "/v2/chat/completions"

    /** 账号资料（uid / nickname）。可能回 12151 空数据。 */
    const val PATH_ACCOUNT = "/v2/plugin/account"

    /** 账号资料的回退路径：12151 时改打它。 */
    const val PATH_LOGIN_ACCOUNT = "/v2/plugin/login/account"

    /** 模型目录的降级路径：`/v3/config` 失败时用。 */
    const val PATH_MODELS_FALLBACK = "/v2/enterprises/personal/models"

    /** 取 state 时必带的 query 片段。 */
    const val QUERY_PLATFORM_WORKBUDDY = "platform=workbuddy"

    // ---- 上游业务错误码（docs 第 6 节）----

    const val WB_CODE_OK = 0

    /** 非流式请求不支持（`stream:false`）。 */
    const val WB_CODE_NON_STREAM_UNSUPPORTED = 11101

    /** 缺少会话标识。 */
    const val WB_CODE_MISSING_SESSION = 11128

    /** 账号被限权。 */
    const val WB_CODE_NO_PERMISSION = 11140

    /** 账号资料为空。**这不是错误**，上层应走回退路径（见 PATH_LOGIN_ACCOUNT）。 */
    const val WB_CODE_ACCOUNT_EMPTY = 12151

    /** 会话失效：先刷新 token，再判 API_KEY_INVALID。 */
    const val WB_CODE_SESSION_EXPIRED = 12153

    /** UA 校验失败（/v3/config 不带 PRODUCT_UA 时出现）。 */
    const val WB_CODE_UA_REJECTED = 12403

    /** 上游"离线会话不存在"的文案，出现即等同于 401，需要刷新。 */
    const val OFFLINE_SESSION_TEXT = "Offline user session not found"

    /** 拼接完整 URL。path 必须是以 `/` 开头的 [PATH_*] 常量。 */
    fun url(path: String): String = CN_CHAT_BASE + path

    /**
     * 对话请求头（文档 2.2 节实测过的最小集合）。
     *
     * 为什么 uid / domain 为空时要发 `X-No-*: 1` 而不是省略：
     * 省略 `X-User-Id` / `X-Domain` 也能过鉴权，但部分账号会走降级路径，
     * 显式的 `X-No-*: 1` 才是"我知道没有，请按没有处理"的语义。
     *
     * 注意：`X-Device-Token` 分钟级过期且取不到，**一律不发，绝不伪造**。
     */
    fun chatHeaders(token: String, uid: String?, domain: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>(8)
        headers["Authorization"] = "Bearer $token"
        headers["Content-Type"] = "application/json"
        // 流式必须声明 Accept，否则上游可能按普通 JSON 处理。
        headers["Accept"] = "text/event-stream"

        if (!uid.isNullOrBlank()) {
            headers["X-User-Id"] = uid.trim()
        } else {
            headers["X-No-User-Id"] = "1"
        }

        if (!domain.isNullOrBlank()) {
            headers["X-Domain"] = domain.trim()
        } else {
            // 文档 2.2 节未直接列出该头，但 BiliMind 第一版永远拿不到部门信息，
            // 按上游客户端的约定显式声明"无部门"，避免服务端反复查询。
            headers["X-No-Department-Info"] = "1"
        }

        // BiliMind 第一版不做企业版，恒无 enterpriseId，所以恒发 1。
        headers["X-No-Enterprise-Id"] = "1"
        headers["X-CodeBuddy-Request"] = "1"
        return headers
    }

    /**
     * 模型目录请求头（文档第 3 节）。[PRODUCT_UA] 是硬性要求，缺了就 400/12403。
     *
     * domain 非空时额外带上 `X-Domain`：文档第 3 节没列它，但区域判定（第 1 节）
     * 依赖同一个 domain，带上不会更糟，缺了国际账号会被拒。
     */
    fun catalogHeaders(token: String, domain: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>(8)
        headers["Authorization"] = "Bearer $token"
        headers["Accept"] = "application/json"
        headers["User-Agent"] = PRODUCT_UA
        headers["Origin"] = ORIGIN_CODEBUDDY
        headers["Referer"] = REFERER_CODEBUDDY
        if (!domain.isNullOrBlank()) {
            headers["X-Domain"] = domain.trim()
        }
        return headers
    }

    /**
     * 刷新 token 的请求头（文档第 5 节）。
     *
     * 这里同时带旧 accessToken 和 refreshToken：上游靠 `X-Auth-Refresh-Source`
     * 区分来源，`Bearer` 用来确认"是同一个会话在续期"。
     */
    fun refreshHeaders(token: String, refreshToken: String): Map<String, String> {
        val headers = LinkedHashMap<String, String>(4)
        headers["Authorization"] = "Bearer $token"
        headers["X-Refresh-Token"] = refreshToken
        headers["X-Auth-Refresh-Source"] = "workbuddy"
        headers["Content-Type"] = "application/json"
        return headers
    }
}
