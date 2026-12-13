package com.bilimind.core.security

import android.content.Context
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.repo.SecretStore

/**
 * `:core:security` 唯一的装配入口。
 *
 * 为什么要有这层门面：`:app` 与 `:data:llm` 只依赖 `:core:common` 里的 [SecretStore] 接口，
 * 具体实现类不应该出现在它们的 import 里。这样以后换实现（例如改用硬件 StrongBox 或
 * 换一种密文格式）时，只需要改这一个工厂，调用方一行都不用动。
 */
object SecurityModule {

    /**
     * 生产环境使用默认调度器。
     *
     * dispatchers 允许注入，是为了让测试能在 `Dispatchers.Unconfined` 上直接跑
     * Keystore 调用，不必引入额外的依赖或替换全局调度器。
     */
    fun createSecretStore(
        context: Context,
        dispatchers: AppDispatchers = DefaultAppDispatchers,
    ): SecretStore = AndroidKeystoreSecretStore(context, dispatchers)
}
