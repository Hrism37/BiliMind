package com.bilimind.app.di

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.repo.WorkBuddyAccount
import com.bilimind.core.common.repo.WorkBuddyAccountGateway
import com.bilimind.core.common.repo.WorkBuddyLoginPollResult
import com.bilimind.core.common.repo.WorkBuddyLoginPrompt
import com.bilimind.core.common.repo.WorkBuddyModelSyncResult
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.llm.workbuddy.WorkBuddyAuth
import com.bilimind.data.llm.workbuddy.WbCredential

/**
 * 把 `:data:llm` 的 [WorkBuddyAuth] 适配成设置页可见的 [WorkBuddyAccountGateway]。
 *
 * 为什么放在 `:app` 而不是 feature 或 data 层：
 * - 设置页（feature/settings）不能依赖 `:data:llm`，否则模型层会被拖进 feature 的编译图；
 * - `WorkBuddyAuth` 属于 data 层实现细节，不该反过来依赖 core:common 的 UI 接口；
 * - 组合根是唯一同时看得到两边的地方，token 也只在这里短暂经过，不下发给 UI。
 *
 * 这里不缓存任何凭据：每次 [loadAccount] 都现读加密存储，授权完成/退出后状态立即一致。
 */
class WorkBuddyAccountGatewayAdapter(
    private val auth: WorkBuddyAuth,
    private val modelSyncer: WorkBuddyModelSyncer? = null,
) : WorkBuddyAccountGateway {

    override suspend fun loadAccount(): AppResult<WorkBuddyAccount> =
        when (val result = auth.loadCredential()) {
            // loadCredential 在没存过 token 时返回 Success(null)，对界面就是「未连接」而非错误。
            is AppResult.Success -> AppResult.Success(result.data?.toAccount() ?: WorkBuddyAccount())
            is AppResult.Failure -> result
        }

    override suspend fun startLogin(): AppResult<WorkBuddyLoginPrompt> =
        when (val result = auth.startLogin()) {
            is AppResult.Success -> AppResult.Success(
                WorkBuddyLoginPrompt(
                    state = result.data.state,
                    authUrl = result.data.authUrl,
                    expiresInSec = result.data.expiresInSec,
                ),
            )
            is AppResult.Failure -> result
        }

    /**
     * 一次轮询：先把 `WorkBuddyAuth.pollLogin` 翻译成「等待 / 完成 / 失败」。
     *
     * 拿到完整授权结果后**立刻**调用 `completeLogin` 落盘：把这两步合并成一次对外调用，
     * UI 就不需要持有 `WbLoginResult`（里面有 accessToken），也不会出现「轮询说完成了、
     * 但凭据没保存」的半成品状态。
     */
    override suspend fun pollLogin(state: String): AppResult<WorkBuddyLoginPollResult> =
        when (val result = auth.pollLogin(state)) {
            is AppResult.Failure -> result
            is AppResult.Success -> {
                val login = result.data
                when {
                    // 平台已返回可用 token：立即换取资料并写入加密存储。
                    login.isComplete -> when (val completion = auth.completeLogin(login)) {
                        is AppResult.Success -> AppResult.Success(WorkBuddyLoginPollResult.Completed)
                        is AppResult.Failure -> completion
                    }
                    // 还在等用户点「同意」：调用方延时后继续轮询。
                    login.pending -> AppResult.Success(WorkBuddyLoginPollResult.Pending)
                    // 防御分支：既不是 pending 也没有 token（解析异常/字段缺失）。
                    // 若当成 Pending 会一直轮询到超时，直接给出可读失败更诚实。
                    else -> AppResult.Failure(
                        AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "授权服务返回了不完整的登录结果，请重新发起授权",
                        ),
                    )
                }
            }
        }

    override suspend fun logout(): AppResult<Unit> = auth.logout()

    override suspend fun syncModels(): AppResult<WorkBuddyModelSyncResult> =
        modelSyncer?.sync() ?: AppResult.Failure(
            AppError(
                code = ErrorCode.PROVIDER_UNSUPPORTED,
                message = "当前版本未接入 WorkBuddy 模型同步",
                retryable = false,
            ),
        )

    /**
     * 把凭证翻成不含 token 的概览。
     *
     * `expiresAt == 0` 原样保留：`WorkBuddyAuth` 在平台没给 expiresIn 时写 0，
     * 这里不能拿它去和当前时间比较后伪造一个「已过期」。
     */
    private fun WbCredential.toAccount(): WorkBuddyAccount =
        WorkBuddyAccount(
            loggedIn = true,
            domain = domain,
            uid = uid,
            nickname = nickname,
            expiresAtEpochSeconds = expiresAt,
        )
}
