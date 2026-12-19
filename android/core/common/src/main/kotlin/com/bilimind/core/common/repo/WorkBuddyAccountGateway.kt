package com.bilimind.core.common.repo

import com.bilimind.core.common.result.AppResult

/**
 * WorkBuddy 账号概览（给界面看的只读投影）。
 *
 * 为什么单独定义而不是让设置页直接读 `:data:llm` 的凭证类型：
 * - feature 模块不允许依赖 `:data:llm`，`WbCredential` 这类字段（accessToken / refreshToken）
 *   不能跨模块暴露；
 * - 把 token 挡在组合根（`:app`）里，UI 的 StateFlow、重组快照与日志都不会碰到凭据。
 */
data class WorkBuddyAccount(
    /** 是否已保存有效授权的凭据。为 false 时其余字段没有意义。 */
    val loggedIn: Boolean = false,
    /** 授权域名（平台返回的 domain 字段），用于在界面上区分环境；可能为空。 */
    val domain: String? = null,
    /** 平台账号 uid；当前开放平台接口通常不返回，保留以便未来回显。 */
    val uid: String? = null,
    /** 平台昵称；获取失败时为空，不影响「已连接」状态。 */
    val nickname: String? = null,
    /**
     * 凭据过期时间（epoch 秒）。**0 表示平台下发时没有 expiresIn，不是「已过期」**：
     * 界面不能用 0 去和当前时间比较，否则会把可用的账号显示成过期。
     */
    val expiresAtEpochSeconds: Long = 0L,
)

/**
 * 一次授权会话的入口信息。
 *
 * [state] 是轮询句柄，也是防陈旧的键：[authUrl] 由组合根从 `WorkBuddyAuth.startLogin()` 得到，
 * 界面只负责用浏览器打开它；[expiresInSec] 是平台声明的会话有效期，轮询总超时与它对齐。
 */
data class WorkBuddyLoginPrompt(
    val state: String,
    val authUrl: String,
    val expiresInSec: Long = 600L,
)

/**
 * 一次轮询的结果。
 *
 * 为什么不把「拿到 token」作为返回值暴露出来：拿到 token 后的 `completeLogin`（拉资料、
 * 算过期时间、写入加密存储）在组合根适配器里紧接着完成，界面只需要知道「还在等」还是
 * 「已经连上」；token 从未离开 `:app` 与 `:data:llm`。
 */
sealed interface WorkBuddyLoginPollResult {
    /** 用户还没在浏览器里完成授权，继续等。 */
    data object Pending : WorkBuddyLoginPollResult

    /** 授权码已换到 token 且凭据已落盘，可以重新读取账号概览。 */
    data object Completed : WorkBuddyLoginPollResult
}

/**
 * WorkBuddy 账号能力的跨模块接口：OAuth 授权码登录、轮询、读取与退出。
 *
 * 实现只能放在 `:app` 的组合根（见 `WorkBuddyAccountGatewayAdapter`）：它持有真正的
 * `WorkBuddyAuth` 与加密存储，feature 只依赖本接口。所有方法都不抛业务异常，
 * 失败统一走 [AppResult.Failure]；协程取消仍按 `CancellationException` 原样传播。
 *
 * 轮询语义：[pollLogin] 返回 [WorkBuddyLoginPollResult.Pending] 时调用方负责等待后再次调用；
 * 返回 [WorkBuddyLoginPollResult.Completed] 时表示 token 已换取、凭据已保存、资料已尽力拉取，
 * 调用方应重新 [loadAccount]。总超时与轮询间隔由调用方控制，离开页面时应取消轮询协程。
 */
interface WorkBuddyAccountGateway {
    /** 读取当前账号概览；未登录返回 `Success(WorkBuddyAccount())`，读取失败返回 Failure。 */
    suspend fun loadAccount(): AppResult<WorkBuddyAccount>

    /** 向平台申请一次授权会话，拿到要交给浏览器打开的授权 URL。 */
    suspend fun startLogin(): AppResult<WorkBuddyLoginPrompt>

    /**
     * 查询一次 [state] 对应的授权进度。
     *
     * 还在等待用户授权时返回 `Success(Pending)`；拿到 token 后适配器会立刻完成落盘，
     * 成功则返回 `Success(Completed)`，落盘失败则返回 Failure（调用方应停止轮询并提示）。
     */
    suspend fun pollLogin(state: String): AppResult<WorkBuddyLoginPollResult>

    /** 退出登录并删除本机保存的 WorkBuddy 凭据。 */
    suspend fun logout(): AppResult<Unit>
}
