package com.bilimind.data.asr

import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.network.HttpClientFactory

/**
 * ASR Provider 工厂。
 *
 * ## 引擎选择
 * 直接使用 [AsrConfig.effectiveEngine]，不在这里重复判断低内存：低内存自动降级
 * （本地 → 云端）只在那一处定义，避免两处规则漂移导致「设置显示本地、实际走云端」却没有说明。
 *
 * ## `bridge == null` 时的行为
 * 选到本地引擎但没传 bridge 时，仍然返回 [SenseVoiceProvider]（bridge 为空），
 * 它的 `prepare`/`recognize` 会给出「本地语音识别组件未集成」的明确 Failure。
 * 为什么不自动 fallback 到云端、也不自动 new `SenseVoiceBridgeReflective()`：
 * - 静默切云端会让用户以为本地引擎在跑，直到账单出来才发现；
 * - 自动 new 反射桥接会把「AAR 是否集成」这个装配决定藏进工厂，单测与排查都难受。
 * 所以由 `:app` 装配层显式决定是否传 `SenseVoiceBridgeReflective()`。
 *
 * @param config ASR 配置。
 * @param bridge 本地推理桥接；已集成 sherpa-onnx AAR 时由装配层传 `SenseVoiceBridgeReflective()`。
 * @param http 云端 HTTP 客户端工厂；null 时云端 provider 使用 [HttpClientFactory.generic]。
 * @return 严格匹配 [AsrProvider] 的实例；若调用方需要分段级时间，可 `as? DetailedAsrProvider`。
 */
object AsrProviderFactory {

    fun create(
        config: AsrConfig,
        bridge: SenseVoiceBridge? = null,
        http: HttpClientFactory? = null,
    ): AsrProvider = when (config.effectiveEngine) {
        AsrEngine.LOCAL_SENSE_VOICE -> SenseVoiceProvider(config = config, bridge = bridge)
        AsrEngine.CLOUD_DEEPSEEK -> DeepSeekAsrProvider(config = config, http = http)
    }

    /**
     * 按设置页的 provider id 创建实例（`:app` 每次转写前调用）。
     *
     * 设置页只会在 `"deepseek"` 与 `"sensevoice_local"` 之间选择
     * （见 `SettingsScreen.kt:449-452`）。映射规则：
     * - `"deepseek"` → `AsrEngine.CLOUD_DEEPSEEK`（即使 config.engine 是 LOCAL，用户显式选了云端就以用户为准）；
     * - 其余（含 `"sensevoice_local"` 与未知 id）→ 保持 `config.engine`，从而**不覆盖低内存自动降级**：
     *   若 config.engine=LOCAL 且设备低内存，`effectiveEngine` 仍会落到 CLOUD；
     *   未知 id 走 fallback 时也沿用调用方传入的 engine，避免工厂替调用方做未经说明的选择。
     *
     * 注意：config 里的 `cloudApiKey` 必须是本次调用前现读的 Key——provider 构造时不会再去读密钥存储。
     */
    fun createForProviderId(
        providerId: String,
        config: AsrConfig,
        bridge: SenseVoiceBridge? = null,
        http: HttpClientFactory? = null,
    ): AsrProvider {
        val resolvedConfig = if (providerId == DeepSeekAsrProvider.PROVIDER_ID) {
            config.copy(engine = AsrEngine.CLOUD_DEEPSEEK)
        } else {
            config
        }
        return create(resolvedConfig, bridge = bridge, http = http)
    }
}
