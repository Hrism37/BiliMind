package com.bilimind.app.di

import android.content.Context
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.core.security.SecurityModule
import com.bilimind.data.llm.workbuddy.WorkBuddyAiProvider
import com.bilimind.data.llm.workbuddy.WorkBuddyAuth
import com.bilimind.data.llm.workbuddy.WorkBuddyCatalog
import com.bilimind.data.llm.workbuddy.WorkBuddyHttp

/**
 * 组合根：整个应用唯一的依赖装配点。
 *
 * 为什么手写而不是上 Hilt：
 * - 模块的依赖关系已经在 `docs/03-模块契约.md` 里固定成单向图，没有运行时替换需求，
 *   Hilt 在此只会增加一个注解处理器和一层不可见的生成代码。
 * - 手写让「谁依赖谁」在**一个文件**里一眼可见，排查循环依赖不需要读生成的代码。
 *
 * 生命周期：所有字段都是进程级单例，与 Application 同寿。**这里不放任何
 * 持有 Activity / View 引用的东西**，否则就是进程级泄漏。
 */
class AppGraph(context: Context) {

    private val appContext: Context = context.applicationContext

    val dispatchers: AppDispatchers = DefaultAppDispatchers

    /**
     * 密钥存储。所有 token / API Key 的唯一落盘点。
     * 实现藏在 `:core:security`，对外只暴露 `:core:common` 的接口。
     */
    val secretStore: SecretStore = SecurityModule.createSecretStore(appContext, dispatchers)

    /** WorkBuddy 传输层。共享全局连接池（`HttpClientFactory.generic`）。 */
    val workBuddyHttp: WorkBuddyHttp by lazy {
        WorkBuddyHttp(HttpClientFactory.generic)
    }

    /**
     * WorkBuddy 模型目录读取器。
     *
     * 之所以按需 lazy：只有用户点开模型页或发起 AI 请求时才需要，
     * 冷启动阶段不构造它可以让首页更快出画面。
     */
    val workBuddyCatalog: WorkBuddyCatalog by lazy {
        WorkBuddyCatalog(workBuddyHttp)
    }

    /**
     * WorkBuddy 授权与凭据管理。
     *
     * 它需要 [SecretStore] 才能读写 token，所以必须在 `secretStore` 之后构造；
     * 用 lazy 是为了把 Keystore 的初始化推迟到真正要用 AI 的时候。
     */
    val workBuddyAuth: WorkBuddyAuth by lazy {
        WorkBuddyAuth(workBuddyHttp, secretStore)
    }

    /**
     * 所有可用的 AI provider，按 [AiProvider.id] 索引。
     *
     * 为什么用 Map 而不是 `when (config.kind)`：新增一家 provider 时只需要在这里
     * 加一行，调用方按 id 取即可，不会出现"忘了在某个 when 里补分支"的漏网。
     */
    val aiProviders: Map<String, AiProvider> by lazy {
        listOf(
            WorkBuddyAiProvider(workBuddyHttp, workBuddyAuth),
        ).associateBy { it.id }
    }

    /** 按配置找 provider。配置的 kind 与注册表对不上时返回 null，由调用方给出可读错误。 */
    fun aiProviderFor(providerId: String): AiProvider? = aiProviders[providerId]

    init {
        AppLogger.i(TAG, "依赖图已建立 version=${BuildConfigVersion.NAME}")
    }

    private companion object {
        const val TAG = "AppGraph"
    }
}

/**
 * 版本号通过 `:app` 的 BuildConfig 提供。
 *
 * 单独包一层是为了让 `AppGraph` 不直接依赖生成类——这样在 IDE 尚未完成
 * 一次构建时也能正常解析符号，减少"红屏但代码没错"的干扰。
 */
internal object BuildConfigVersion {
    const val NAME: String = com.bilimind.app.BuildConfig.VERSION_NAME
}
