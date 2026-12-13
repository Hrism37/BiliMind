package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.errorOrNull
import com.bilimind.core.common.result.getOrNull
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.serialization.json.JsonObject

/**
 * WorkBuddy OAuth 授权、凭据存储与刷新。
 *
 * 协议依据 docs/04-workbuddy-protocol.md 第 4 节（OAuth 三步）与第 5 节（刷新），
 * 全部结论都是 2026-12-13 用真实凭据在本机实测出来的，**不要凭直觉改**：
 *
 * 1. 取 state 必须 `POST /v2/plugin/auth/state?platform=workbuddy` 且 body 是 `{}`，
 *    query 少了 `platform=workbuddy` 上游会按别的客户端处理。
 * 2. state 有效期 600 秒，轮询间隔 2 秒——这是文档给的数，不是我们拍的。
 * 3. "还没好"的判定是**两个条件组合**：`code != 0 && code != 200` 或
 *    `data.accessToken` 为空。只判其中一个都会出现"明明还没授权却当成成功"。
 * 4. 过期时间是 **epoch 秒**（实测 `expiresAt: 1798353558`），不是毫秒。写进
 *    SecretStore 前统一按秒存，读出来也只按秒解释——混用单位会造成"刚登录就过期"
 *    或者"过期十年"这种极难排查的 bug。
 *
 * 安全红线（第 7 节）：
 * - token 只经由 [SecretStore] 落盘（Android Keystore 加密），绝不进 Room、不进日志。
 * - 本文件的三个凭据 data class **全部覆写 toString**，token 打码；即使有人顺手
 *   `AppLogger.d(tag, "$credential")` 也不会泄漏。
 * - [AppError.detail] 里只允许出现 state / op / source 这类元信息。
 */
private const val TAG_AUTH = "WbAuth"

/** state 有效期（秒）。文档第 4 节：600 秒，轮询总超时与它对齐。 */
private const val STATE_TTL_SECONDS = 600L

/**
 * 轮询间隔（毫秒），文档第 4 节建议 2 秒：再短是空转，再长用户会以为卡住。
 * 暴露给 UI 层用，所以是 internal 而不是 private——轮询节奏必须由界面控制
 * （界面可能因为切到后台而暂停），本类不持有循环。
 */
internal const val WB_AUTH_POLL_INTERVAL_MS = 2_000L

/** accessToken 临期阈值（秒）。剩余不足 60 秒就主动刷新，避免请求发出瞬间刚好过期。 */
private const val EXPIRY_SKEW_SECONDS = 60L

/** `/v2/plugin/account` 的"账号资料为空"业务码，不是错误，要走回退路径。 */
private const val WB_CODE_ACCOUNT_EMPTY = 12151

/** 打码工具。**只保留长度信息**：连前缀都不露，避免"前 4 位"这种伪脱敏。 */
private fun maskSecret(raw: String?): String =
    if (raw.isNullOrEmpty()) "<none>" else "<redacted:len=" + raw.length + ">"

/**
 * 授权会话（第一步的产物）。
 *
 * [state] 本身不是密钥（它只是换取 token 的一次性票据，600 秒后失效），
 * 但 [authUrl] 的 query 里带着同一个 state，所以 [toString] 把两者一起打码：
 * 只要泄漏一次 state，600 秒内任何人都能抢先把 token 轮询走。
 */
data class WbLoginSession(
    val state: String,
    val authUrl: String,
    val expiresInSec: Long = STATE_TTL_SECONDS,
) {
    override fun toString(): String =
        "WbLoginSession(state=" + maskSecret(state) + ", authUrl=" + maskSecret(authUrl) +
            ", expiresInSec=" + expiresInSec + ")"
}

/**
 * 第三步轮询的产物。
 *
 * 为什么有 [pending] 字段：task-3 约定的签名是 `pollLogin(...): AppResult<WbLoginResult>`，
 * 而"尚未授权完成"既不是成功（拿不到 token）也不该是错误（用户还在扫码/登录）。
 * 为此**没有**另造一个 sealed 类型让上层多学一套分支，而是在同一个结果上放一个
 * 默认 false 的 [pending] 标记：调用方 `if (result.pending) 继续轮询`，
 * 这条路径与被 `error` 覆盖的路径完全分开，不会误判。
 *
 * 注意 [accessToken] 在 pending 状态下是空串（此时上游还没给）。
 */
data class WbLoginResult(
    val accessToken: String = "",
    val refreshToken: String? = null,
    val domain: String? = null,
    val expiresIn: Long? = null,
    val pending: Boolean = false,
) {
    /** 只有拿到非空 accessToken 且未标记 pending 才算真正完成。 */
    val isComplete: Boolean get() = !pending && accessToken.isNotBlank()

    override fun toString(): String =
        "WbLoginResult(accessToken=" + maskSecret(accessToken) +
            ", refreshToken=" + maskSecret(refreshToken) +
            ", domain=" + domain +
            ", expiresIn=" + expiresIn +
            ", pending=" + pending + ")"

    companion object {
        /** "还没好"的显式结果。[state] 只用于日志定位，不参与判定。 */
        fun pendingResult(state: String): WbLoginResult {
            AppLogger.d(TAG_AUTH, "授权尚未完成，继续轮询 state=" + maskSecret(state))
            return WbLoginResult(pending = true)
        }
    }
}

/**
 * 已落盘的凭据。**不含任何明文**（只有 token 本身，且 toString 打码）。
 *
 * [expiresAt] 是 **epoch 秒**。为什么不叫 expiresIn：存的是"过期时刻"而不是"还剩多久"，
 * 因为凭据是跨进程持久化的，相对时长一落盘就失真了。
 */
data class WbCredential(
    val accessToken: String,
    val refreshToken: String? = null,
    val domain: String? = null,
    val expiresAt: Long = 0L,
    val uid: String? = null,
    val nickname: String? = null,
) {
    /** 是否已过期。[skewSeconds] 用默认值即"提前 60 秒视为过期"，供调用方决策刷新。 */
    fun isExpired(nowSeconds: Long = nowEpochSeconds(), skewSeconds: Long = EXPIRY_SKEW_SECONDS): Boolean {
        // expiresAt<=0 说明上游没给 expiresIn：无法判断，按"未知即过期"处理，
        // 让上层去刷新一次（刷新失败才真正提示重新登录），比假设它永不过期安全。
        if (expiresAt <= 0L) return true
        return nowSeconds + skewSeconds >= expiresAt
    }

    override fun toString(): String =
        "WbCredential(accessToken=" + maskSecret(accessToken) +
            ", refreshToken=" + maskSecret(refreshToken) +
            ", domain=" + domain +
            ", expiresAt=" + expiresAt +
            ", uid=" + uid +
            ", nickname=" + nickname + ")"
}

/** 当前 epoch 秒。集中一处，避免有人写成毫秒（单位混用是本协议最容易踩的坑）。 */
private fun nowEpochSeconds(): Long = System.currentTimeMillis() / 1000L

/**
 * WorkBuddy 授权管理器。
 *
 * 职责边界：只管"拿凭据、存凭据、续凭据、清凭据"。**不发对话请求、不管模型目录**
 * （后者在 [WorkBuddyCatalog]）。刷新后的重试同样不在这里——传输层把会话失效标成
 * `detail="auth_expired"`，由上层 provider 决定"刷新 + 重试一次"，这样并发请求不会
 * 出现两个协程同时刷新、互相覆盖对方新 token 的竞态。
 */
class WorkBuddyAuth(
    private val http: WorkBuddyHttp,
    private val secrets: SecretStore,
) {

    /**
     * 第一步：取 state 与 authUrl。用户随后在 WebView 打开 [WbLoginSession.authUrl] 登录。
     *
     * body 传 `{}` 而不是空串：上游按 JSON 解析，空串会 400。
     */
    suspend fun startLogin(): AppResult<WbLoginSession> {
        val url = WorkBuddyWire.url(WorkBuddyWire.PATH_AUTH_STATE) +
            "?" + WorkBuddyWire.QUERY_PLATFORM_WORKBUDDY
        // 这一步还没有 token，用的是一套"匿名"头：只带 UA / Origin / Referer，
        // 与模型目录同一套客户端标识，避免上游把它当成未知客户端。
        val raw = http.postJson(url, anonymousHeaders(), "{}")
        val err = raw.errorOrNull()
        if (err != null) {
            AppLogger.w(TAG_AUTH, "取 OAuth state 失败：" + err.logLine())
            return AppResult.Failure(err)
        }
        val body = raw.getOrNull()
        val data = extractData(body, "auth/state")
        val dataError = data.errorOrNull()
        if (dataError != null) return AppResult.Failure(dataError)
        val obj = data.getOrNull()
            ?: return AppResult.Failure(
                wbResultError(ErrorCode.UNKNOWN, "WorkBuddy 未返回授权地址", "op=auth/state stage=no_data", true)
            )

        val state = WbJson.str(obj, "state")
        val authUrl = WbJson.str(obj, "authUrl") ?: WbJson.str(obj, "auth_url")
        if (state.isNullOrBlank() || authUrl.isNullOrBlank()) {
            // 缺任何一个都没法继续：state 是轮询票据，authUrl 是登录入口
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 返回的授权信息不完整，请稍后重试",
                    "op=auth/state stage=incomplete state=" + (state != null) + " url=" + (authUrl != null),
                    retryable = true,
                )
            )
        }
        AppLogger.i(TAG_AUTH, "已创建授权会话，state=" + maskSecret(state))
        return AppResult.Success(WbLoginSession(state = state, authUrl = authUrl))
    }

    /**
     * 第三步：轮询换取 token。
     *
     * 判定严格按文档第 4 节，**两个条件都要判**：
     * - `code != 0 && code != 200`  → 还没好（返回 [WbLoginResult.pendingResult]）
     * - `data.accessToken` 为空     → 还没好
     *
     * 为什么不把"还没好"当 Failure 返回：轮询是正常业务流程，把它做成错误会让上层
     * 每 2 秒走一次错误分支，日志噪声大、也没法区分"用户还没登录"和"网络坏了"。
     *
     * 调用方负责循环与总超时（[STATE_TTL_SECONDS]）；本函数只做**一次**探测，
     * 这样重试节奏完全由 UI 控制，也不会把协程按在这里几百秒。
     */
    suspend fun pollLogin(state: String): AppResult<WbLoginResult> {
        if (state.isBlank()) {
            return AppResult.Failure(
                wbResultError(ErrorCode.UNKNOWN, "授权会话无效，请重新发起登录", "op=auth/token stage=state_blank")
            )
        }
        val url = WorkBuddyWire.url(WorkBuddyWire.PATH_AUTH_TOKEN) + "?state=" + state
        val raw = http.getJson(url, anonymousHeaders())
        val err = raw.errorOrNull()
        if (err != null) {
            // 网络层失败是真错误（区别于业务上的"还没好"），原样上抛让 UI 决定是否重试
            AppLogger.w(TAG_AUTH, "轮询授权状态失败：" + err.logLine())
            return AppResult.Failure(err)
        }
        val body = raw.getOrNull()
        val root = WbJson.parseObject(body)
            ?: return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 返回内容无法解析，请稍后重试",
                    "op=auth/token stage=parse",
                    retryable = true,
                )
            )

        // 判定一：业务 code。0 与 200 都算"上游正常应答"；
        // 其它 code 在轮询语境下只表示"票据还没被消费/还没授权"，继续等即可。
        val code = WbJson.int(root, "code")
        if (code != null && code != 0 && code != 200) {
            return AppResult.Success(WbLoginResult.pendingResult(state))
        }

        val data = root["data"] as? JsonObject
            ?: return AppResult.Success(WbLoginResult.pendingResult(state))

        // 判定二：accessToken 必须非空。空串/缺字段都算还没好——实测授权刚完成的一瞬间
        // 上游会先返回 code=0 但 data 里只有 domain 的中间态。
        val accessToken = WbJson.str(data, "accessToken") ?: WbJson.str(data, "access_token")
        if (accessToken.isNullOrBlank()) {
            return AppResult.Success(WbLoginResult.pendingResult(state))
        }

        val result = WbLoginResult(
            accessToken = accessToken,
            refreshToken = WbJson.str(data, "refreshToken") ?: WbJson.str(data, "refresh_token"),
            domain = WbJson.str(data, "domain"),
            // expiresIn 上游可能给数字也可能给字符串，WbJson.long 两种都吃
            expiresIn = WbJson.long(data, "expiresIn") ?: WbJson.long(data, "expires_in"),
            pending = false,
        )
        AppLogger.i(TAG_AUTH, "已拿到 WorkBuddy token：" + maskSecret(accessToken))
        return AppResult.Success(result)
    }

    /**
     * 第四步：补账号资料并落盘全部凭据。
     *
     * 顺序很重要：**先取账号资料再写 SecretStore**。反过来的话，账号接口失败会让"token 已存
     * 但 uid 缺"的半残状态留在盘上，下次启动又要重新登录一次。
     *
     * uid 只用于 `X-User-Id` 头和界面展示，**绝不参与任何鉴权判断**。
     */
    suspend fun completeLogin(result: WbLoginResult): AppResult<Unit> {
        if (!result.isComplete) {
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.API_KEY_INVALID,
                    "授权尚未完成，请先完成登录",
                    "op=login/complete stage=not_ready",
                )
            )
        }
        val domain = result.domain

        val profile = fetchProfile(result.accessToken, domain)
        val uid = profile.first
        val nickname = profile.second

        // 过期时刻按秒存。expiresIn 缺失时存 0，[WbCredential.isExpired] 会把 0 当作
        // "未知 → 视为过期"，从而在第一次使用前触发一次刷新，不会被当成永久有效。
        val expiresAt = result.expiresIn?.takeIf { it > 0 }?.let { nowEpochSeconds() + it } ?: 0L

        return saveCredential(
            WbCredential(
                accessToken = result.accessToken,
                refreshToken = result.refreshToken,
                domain = domain,
                expiresAt = expiresAt,
                uid = uid,
                nickname = nickname,
            )
        )
    }

    /**
     * 从 SecretStore 读回凭据。**没有任何凭据时返回 `Success(null)`**，不是 Failure：
     * "没登录"是正常初始状态，上层据此显示"去授权"而不是报错。
     */
    suspend fun loadCredential(): AppResult<WbCredential?> {
        val token = secrets.get(SecretKeys.WORKBUDDY_ACCESS_TOKEN)
        val tokenError = token.errorOrNull()
        if (tokenError != null) return AppResult.Failure(tokenError)

        val accessToken = token.getOrNull()
        if (accessToken.isNullOrBlank()) return AppResult.Success(null)

        // 以下任何一项读失败都**不该**让整份凭据作废：refreshToken 缺失只影响"能不能续期"，
        // 让用户因为读一个可选字段失败而重新扫码登录，是很糟的体验。
        val refreshToken = secrets.get(SecretKeys.WORKBUDDY_REFRESH_TOKEN).getOrNull()
        val domain = secrets.get(SecretKeys.WORKBUDDY_DOMAIN).getOrNull()
        val uid = secrets.get(SecretKeys.WORKBUDDY_UID).getOrNull()
        val nickname = secrets.get(SecretKeys.WORKBUDDY_NICKNAME).getOrNull()
        // epoch 秒以字符串形式存（SecretStore 是 String 键值存储）；解析不出来按 0 处理
        val expiresAt = secrets.get(SecretKeys.WORKBUDDY_EXPIRES_AT).getOrNull()?.toLongOrNull() ?: 0L

        return AppResult.Success(
            WbCredential(
                accessToken = accessToken,
                refreshToken = refreshToken?.takeIf { it.isNotBlank() },
                domain = domain?.takeIf { it.isNotBlank() },
                expiresAt = expiresAt,
                uid = uid?.takeIf { it.isNotBlank() },
                nickname = nickname?.takeIf { it.isNotBlank() },
            )
        )
    }

    /**
     * 刷新 accessToken（文档第 5 节）。
     *
     * 触发条件三者任一（HTTP 401 / 响应体含 `Offline user session not found` / 含 `12153`），
     * 但那属于"调用方的判定"，这里只负责"拿旧凭据做一次续期"。
     *
     * 关键点：上游**可能**在响应里给新 refreshToken，也可能不给。给了就必须写回——
     * 很多实现只存 accessToken，结果第二次刷新必然失败（旧的 refreshToken 已被轮换作废）。
     */
    suspend fun refresh(): AppResult<Unit> {
        val loaded = loadCredential()
        val loadError = loaded.errorOrNull()
        if (loadError != null) return AppResult.Failure(loadError)

        val credential = loaded.getOrNull()
            ?: return AppResult.Failure(
                wbResultError(
                    ErrorCode.API_KEY_INVALID,
                    "尚未登录 WorkBuddy，请先完成授权",
                    "op=auth/refresh stage=no_credential",
                )
            )
        val refreshToken = credential.refreshToken
        if (refreshToken.isNullOrBlank()) {
            // 没有 refreshToken 就无法续期。此时**不做无效请求**，直接要求重新登录，
            // 文案要说清原因，否则用户会反复点"重试"。
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.API_KEY_INVALID,
                    "登录凭据已失效且无法自动续期，请重新登录 WorkBuddy",
                    "op=auth/refresh stage=no_refresh_token",
                )
            )
        }

        val url = WorkBuddyWire.url(WorkBuddyWire.PATH_AUTH_REFRESH)
        // 头按文档第 5 节：同时带旧 accessToken 与 refreshToken，
        // 由 X-Auth-Refresh-Source 表明来源是 workbuddy 客户端。
        val raw = http.postJson(
            url = url,
            headers = WorkBuddyWire.refreshHeaders(credential.accessToken, refreshToken),
            body = "{}",
        )
        val err = raw.errorOrNull()
        if (err != null) {
            AppLogger.w(TAG_AUTH, "刷新 token 失败：" + err.logLine())
            return AppResult.Failure(err)
        }
        val data = extractData(raw.getOrNull(), "auth/refresh")
        val dataError = data.errorOrNull()
        if (dataError != null) return AppResult.Failure(dataError)
        val obj = data.getOrNull()
            ?: return AppResult.Failure(
                wbResultError(ErrorCode.API_KEY_INVALID, "无法续期登录凭据，请重新登录 WorkBuddy", "op=auth/refresh stage=no_data")
            )

        val newAccessToken = WbJson.str(obj, "accessToken") ?: WbJson.str(obj, "access_token")
        if (newAccessToken.isNullOrBlank()) {
            // code=0 但没有新 token：这不是"稍后重试"能解决的，判定需要重新登录
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.API_KEY_INVALID,
                    "无法续期登录凭据，请重新登录 WorkBuddy",
                    "op=auth/refresh stage=no_new_token",
                )
            )
        }

        // 上游没给新 refreshToken 时保留旧的：轮换是"可能发生"，不是必发生。
        val newRefreshToken = (WbJson.str(obj, "refreshToken") ?: WbJson.str(obj, "refresh_token"))
            ?.takeIf { it.isNotBlank() }
            ?: refreshToken
        val expiresIn = WbJson.long(obj, "expiresIn") ?: WbJson.long(obj, "expires_in")
        val expiresAt = expiresIn?.takeIf { it > 0 }?.let { nowEpochSeconds() + it } ?: 0L

        val saved = saveCredential(
            credential.copy(
                accessToken = newAccessToken,
                refreshToken = newRefreshToken,
                // domain 以新响应为准，没给就沿用旧的（区域不会中途变，但别丢掉已有值）
                domain = WbJson.str(obj, "domain") ?: credential.domain,
                expiresAt = expiresAt,
            )
        )
        val saveError = saved.errorOrNull()
        if (saveError != null) return AppResult.Failure(saveError)
        AppLogger.i(TAG_AUTH, "已续期 WorkBuddy token：" + maskSecret(newAccessToken))
        return AppResult.Success(Unit)
    }

    /**
     * 退出登录：清掉全部 WORKBUDDY_* 键。
     *
     * 为什么逐个 remove 而不是 `secrets.clearAll()`：clearAll 会连用户的 DeepSeek /
     * OpenAI Key 一起抹掉，那是数据事故。这里只清 WorkBuddy 自己的六个键。
     */
    suspend fun logout(): AppResult<Unit> {
        val keys = listOf(
            SecretKeys.WORKBUDDY_ACCESS_TOKEN,
            SecretKeys.WORKBUDDY_REFRESH_TOKEN,
            SecretKeys.WORKBUDDY_DOMAIN,
            SecretKeys.WORKBUDDY_EXPIRES_AT,
            SecretKeys.WORKBUDDY_UID,
            SecretKeys.WORKBUDDY_NICKNAME,
        )
        // remove 是幂等的（不存在也算成功），所以不需要先查存在性；
        // 任何一个失败都记日志但不提前返回，尽量把能清的都清掉。
        var firstError: AppError? = null
        for (key in keys) {
            val removed = secrets.remove(key)
            val err = removed.errorOrNull()
            if (err != null) {
                AppLogger.w(TAG_AUTH, "清除凭据失败 key=" + key + "：" + err.logLine())
                if (firstError == null) firstError = err
            }
        }
        firstError?.let { return AppResult.Failure(it) }
        AppLogger.i(TAG_AUTH, "已退出 WorkBuddy 登录")
        return AppResult.Success(Unit)
    }

    // ---------------------------------------------------------------- 内部实现

    /**
     * 取账号资料（uid / nickname）。返回 Pair(uid, nickname)，两者都可为 null——
     * 拿不到资料**不能阻断登录**，token 才是唯一必要的东西。
     *
     * 三步回退（文档第 4 节第 4 点）：
     * 1. `GET /v2/plugin/account`（带 X-Domain）
     * 2. 回 `12151`（账号资料为空）或失败 → `GET /v2/plugin/login/account`
     * 3. 仍拿不到 uid → 解 JWT payload 的 `sub`
     */
    private suspend fun fetchProfile(token: String, domain: String?): Pair<String?, String?> {
        readProfileFrom(WorkBuddyWire.PATH_ACCOUNT, token, domain)?.let { return it }
        readProfileFrom(WorkBuddyWire.PATH_LOGIN_ACCOUNT, token, domain)?.let { return it }
        // 最后兜底：JWT 的 sub。**只用于显示和 X-User-Id，绝不做鉴权判断**——
        // 我们不解签名、不验 exp，任何安全语义都不该依赖它。
        val subFromJwt = decodeJwtSubject(token)
        if (subFromJwt != null) {
            AppLogger.i(TAG_AUTH, "账号资料不可用，uid 回退到 JWT sub")
        } else {
            AppLogger.w(TAG_AUTH, "账号资料不可用且 JWT 无 sub，uid 留空")
        }
        return Pair(subFromJwt, null)
    }

    /** 打一个账号端点；任何失败都返回 null（由调用方决定是否回退）。 */
    private suspend fun readProfileFrom(path: String, token: String, domain: String?): Pair<String?, String?>? {
        val raw = http.getJson(WorkBuddyWire.url(path), accountHeaders(token, domain))
        val body = raw.getOrNull() ?: return null
        val root = WbJson.parseObject(body) ?: return null
        val code = WbJson.int(root, "code")
        // 12151 是"账号资料为空"，明确走回退；其它非 0/200 同样回退（下一层或 JWT 兜底）
        if (code != null && code != 0 && code != 200) {
            if (code == WB_CODE_ACCOUNT_EMPTY) {
                AppLogger.d(TAG_AUTH, "账号资料为空(12151)，回退下一个端点")
            }
            return null
        }
        val obj = (root["data"] as? JsonObject) ?: return null
        // uid 字段在不同端点上叫法不一致：uid / userId / sub 都见过
        val uid = WbJson.str(obj, "uid")
            ?: WbJson.str(obj, "userId")
            ?: WbJson.str(obj, "sub")
        // 昵称同理；nickname 最常见
        val nickname = WbJson.str(obj, "nickname")
            ?: WbJson.str(obj, "name")
            ?: WbJson.str(obj, "nickName")
        if (uid.isNullOrBlank() && nickname.isNullOrBlank()) return null
        return Pair(uid, nickname)
    }

    /**
     * 把凭据整体写入 SecretStore。
     *
     * 为什么按顺序写、失败即返回：SecretStore 没有事务，只能靠"先写最重要的"来保证
     * 部分成功时的可用性——accessToken 写成功就已是可用的登录态，其余都是增强项。
     */
    private suspend fun saveCredential(credential: WbCredential): AppResult<Unit> {
        val writes: List<Pair<String, String>> = listOf(
            SecretKeys.WORKBUDDY_ACCESS_TOKEN to credential.accessToken,
            SecretKeys.WORKBUDDY_EXPIRES_AT to credential.expiresAt.toString(),
            SecretKeys.WORKBUDDY_REFRESH_TOKEN to (credential.refreshToken ?: ""),
            SecretKeys.WORKBUDDY_DOMAIN to (credential.domain ?: ""),
            SecretKeys.WORKBUDDY_UID to (credential.uid ?: ""),
            SecretKeys.WORKBUDDY_NICKNAME to (credential.nickname ?: ""),
        )
        for ((key, value) in writes) {
            // put 空串等价于 remove，正好符合"该字段没有就删掉"的语义
            val result = secrets.put(key, value)
            val err = result.errorOrNull()
            if (err != null) {
                AppLogger.w(TAG_AUTH, "写入凭据失败 key=" + key + "：" + err.logLine())
                return AppResult.Failure(err)
            }
        }
        AppLogger.i(TAG_AUTH, "WorkBuddy 凭据已加密保存（uid=" + credential.uid + "）")
        return AppResult.Success(Unit)
    }

    /**
     * 剥 `{"code":..,"data":{...}}` 信封，只返回 data；业务 code 非 0/200 时转成 Failure。
     *
     * 与 catalog 里的实现分开（没有复用 `WorkBuddyCatalog` 内部的私有方法），
     * 因为这里是"必须成功才能继续"的语义：登录/刷新拿不到 data 就是失败，
     * 而目录那边允许"没有数据但也没报错"这种中间态。
     */
    private fun extractData(raw: String?, op: String): AppResult<JsonObject> {
        val root = WbJson.parseObject(raw)
            ?: return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 返回内容无法解析，请稍后重试",
                    "op=$op stage=parse",
                    retryable = true,
                )
            )
        val code = WbJson.int(root, "code")
        if (code != null && code != 0 && code != 200) {
            // 文案走信封层统一实现：优先 displayMsg.zh（上游写好的中文最准确）
            return AppResult.Failure(
                wbResultError(
                    code = wbResultErrorCode(code),
                    message = wbResultMessage(raw, "WorkBuddy 请求失败（code=$code）"),
                    detail = "op=$op code=$code",
                    // 12153（会话失效）允许上层"刷新后重试一次"，所以标成可重试
                    retryable = code == WorkBuddyWire.WB_CODE_SESSION_EXPIRED,
                )
            )
        }
        val obj = root["data"] as? JsonObject
            ?: return AppResult.Failure(
                wbResultError(ErrorCode.API_KEY_INVALID, "WorkBuddy 未返回授权数据，请重新登录", "op=$op stage=no_data")
            )
        return AppResult.Success(obj)
    }

    /**
     * 匿名请求头（取 state 用）。还没有 token，所以只带客户端标识。
     * 与 [WorkBuddyWire.catalogHeaders] 同一套 UA / Origin / Referer：
     * 上游对同一来源的客户端校验是一致，漏掉就可能被当成未知客户端。
     */
    private fun anonymousHeaders(): Map<String, String> {
        val headers = LinkedHashMap<String, String>(5)
        headers["Accept"] = "application/json"
        headers["User-Agent"] = WorkBuddyWire.PRODUCT_UA
        headers["Origin"] = WorkBuddyWire.ORIGIN_CODEBUDDY
        headers["Referer"] = WorkBuddyWire.REFERER_CODEBUDDY
        headers["Content-Type"] = "application/json"
        return headers
    }

    /**
     * 账号端点的请求头。文档第 4 节要求带 `X-Domain`，缺了国际账号会被拒。
     *
     * 为什么不复用 [WorkBuddyWire.chatHeaders]：那套头里 `Accept` 是 `text/event-stream`
     * （为对话流准备的），账号接口是普通 JSON，声明错误的 Accept 有被上游按流处理的风险；
     * 而且 chatHeaders 会塞 `X-CodeBuddy-Request` 之类的对话专用标识。
     */
    private fun accountHeaders(token: String, domain: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>(6)
        headers["Authorization"] = "Bearer $token"
        headers["Accept"] = "application/json"
        headers["User-Agent"] = WorkBuddyWire.PRODUCT_UA
        if (!domain.isNullOrBlank()) {
            headers["X-Domain"] = domain.trim()
        }
        return headers
    }

    /**
     * 解 JWT payload 取 `sub`。**只用于展示与 X-User-Id，绝不用于鉴权判断**。
     *
     * 不验签、不看 exp、不看 aud：我们不是资源服务器，验签毫无意义；
     * 一旦把这里的值当成"身份证明"，就变成可以随便伪造的安全漏洞。
     *
     * 任何异常都吞掉返回 null：解析失败只意味着"少了个昵称候选"，
     * 绝不能因为一个可选字段把登录流程炸掉。
     */
    private fun decodeJwtSubject(token: String): String? {
        return try {
            val parts = token.split(".")
            if (parts.size < 2) return null
            val payload = parts[1]
            // base64url 允许省略 padding，Java 的解码器不接受，补到 4 的倍数
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val bytes = Base64.getUrlDecoder().decode(padded)
            val text = String(bytes, StandardCharsets.UTF_8)
            // parseObject 返回 JsonObject?；payload 不是对象（极少见）时直接放弃
            val obj = WbJson.parseObject(text) ?: return null
            WbJson.str(obj, "sub") ?: WbJson.str(obj, "uid")
        } catch (e: Throwable) {
            // 只记类型名：异常消息里可能带 token 片段
            AppLogger.d(TAG_AUTH, "JWT payload 解析失败：" + e::class.java.simpleName)
            null
        }
    }
}
