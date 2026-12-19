package com.bilimind.feature.settings

import com.bilimind.core.common.repo.WorkBuddyAccount

/**
 * WorkBuddy 账号分区的 UI 状态。
 *
 * 拆成独立的状态对象而不是往 [SettingsViewModel] 上加七八个 StateFlow：它们描述的是
 * 同一件事（一次授权流程 + 当前账号），放在同一个不可变快照里，界面只需要收集一路，
 * 也不会出现「authorizing 已变 false 但 authUrl 还是旧的」这类中间态撕裂。
 *
 * 刻意不含 `state` / token：轮询句柄只留在 ViewModel 的协程里，凭据只留在 `:app` 适配器
 * 与加密存储中；Compose 状态、重组快照与日志都不会碰到它们。
 */
data class WorkBuddyUiState(
    /** 当前构建是否注入了账号网关；未注入时分区降级为「不可用」而不是假按钮。 */
    val available: Boolean = true,

    /** 正在读取已保存的账号概览（首次进入设置页）。 */
    val loading: Boolean = false,

    /** 账号概览；未登录时为 `WorkBuddyAccount()`（loggedIn=false）。 */
    val account: WorkBuddyAccount = WorkBuddyAccount(),

    /** 读取账号概览失败的原因；有值时界面显示可关闭的错误条。 */
    val accountError: String? = null,

    /** 是否正在等待用户在浏览器里完成授权（轮询协程存活期间为 true）。 */
    val authorizing: Boolean = false,

    /**
     * 待交给 Compose 用 Intent 打开的授权 URL。
     *
     * 一次性事件：界面在 LaunchedEffect 里先调 `consumeWorkBuddyAuthUrl()` 再启动浏览器，
     * 消费后置空，避免旋转屏幕/重组时反复打开同一个页面。[authNonce] 每次新授权 +1，
     * 作为 LaunchedEffect 的 key，保证重新授权（URL 相同或被清空后再次得到）仍会触发。
     */
    val authUrl: String? = null,

    /** 授权 URL 的递增序号，只用作一次性事件的触发键。 */
    val authNonce: Int = 0,

    /** 操作回执（失败原因、已取消、已连接、已退出）；界面以醒目的文字条展示。 */
    val notice: String? = null,

    /** 是否正在后台拉取 WorkBuddy 模型目录并合并进模型仓库。 */
    val modelSyncing: Boolean = false,

    /** 模型同步失败的原因；界面在账号分区里显示，不清掉账号本身的状态。 */
    val modelSyncError: String? = null,

    /** 模型同步成功的短回执（同步了多少个模型）；与 [notice] 分开，避免覆盖授权回执。 */
    val modelSyncNotice: String? = null,
)
