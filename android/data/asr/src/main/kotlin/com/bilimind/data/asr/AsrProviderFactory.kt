package com.bilimind.data.asr

import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.network.HttpClientFactory

/**
 * ASR Provider 工厂。
 *
 * 本地 SenseVoice 引擎已移除，当前唯一可用的语音识别链路是云端 DeepSeek ASR
 * （[DeepSeekAsrProvider]）。工厂保留两个入口，供 `:app` 装配层按 provider id 建实例。
 *
 * @param config 云端 ASR 配置（Key / endpoint / 超时）。
 * @param http 云端 HTTP 客户端工厂；null 时使用 [HttpClientFactory.generic]。
 * @return 严格匹配 [AsrProvider] 的实例；若调用方需要分段级时间，可 `as? DetailedAsrProvider`。
 */
object AsrProviderFactory {

    fun create(
        config: AsrConfig,
        http: HttpClientFactory? = null,
    ): AsrProvider = DeepSeekAsrProvider(config = config, http = http)

    /**
     * 按设置页的 provider id 创建实例（`:app` 每次转写前调用）。
     *
     * 当前只有云端 DeepSeek 一个实现，任何 id 都返回 [DeepSeekAsrProvider]；
     * 调用方（转写管线）会校验 `provider.id == 请求的 providerId`，不一致时给出
     * 「语音识别服务不可用，请在设置中重新选择」的可读错误，而不是悄悄换引擎。
     *
     * 注意：config 里的 `cloudApiKey` 必须是本次调用前现读的 Key——provider 构造时不会再去读密钥存储。
     */
    fun createForProviderId(
        providerId: String,
        config: AsrConfig,
        http: HttpClientFactory? = null,
    ): AsrProvider = create(config = config, http = http)
}
