package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工厂选择逻辑单测：engine → 实例、低内存降级、`createForProviderId` 的 id 映射。
 *
 * 这些用例只构造 provider（DeepSeekAsrProvider 的 OkHttpClient 是 lazy 的），不访问网络。
 */
class AsrProviderFactoryTest {

    @Test
    fun `本地 engine 返回本地 provider`() {
        val provider = AsrProviderFactory.create(config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE))
        assertEquals("sensevoice_local", provider.id)
        assertEquals("本地 SenseVoice", provider.displayName)
        assertTrue(provider is SenseVoiceProvider)
        assertTrue(provider is DetailedAsrProvider)
    }

    @Test
    fun `云端 engine 返回云端 provider`() {
        val provider = AsrProviderFactory.create(config = AsrConfig(engine = AsrEngine.CLOUD_DEEPSEEK))
        assertEquals("deepseek", provider.id)
        assertEquals("DeepSeek 云端", provider.displayName)
        assertTrue(provider is DeepSeekAsrProvider)
        assertTrue(provider is DetailedAsrProvider)
    }

    @Test
    fun `低内存设备选本地时工厂直接返回云端 provider`() {
        val config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = true, memoryClassMb = 512)
        val provider = AsrProviderFactory.create(config = config)
        assertEquals("deepseek", provider.id)
        assertTrue(provider is DeepSeekAsrProvider)
    }

    @Test
    fun `memoryClass 低于 256 时同样降级为云端 provider`() {
        val config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, memoryClassMb = 255)
        val provider = AsrProviderFactory.create(config = config)
        assertEquals("deepseek", provider.id)
    }

    @Test
    fun `本地 bridge 为 null 时仍返回本地 provider 且 prepare 给出未集成失败`() {
        val provider = AsrProviderFactory.create(
            config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE),
            bridge = null,
        )
        assertEquals("sensevoice_local", provider.id)
        val result = runBlocking { provider.prepare() }
        val error = failureOf(result)
        assertEquals(ErrorCode.ASR_MODEL_LOAD_FAILED, error.code)
        assertTrue(error.message.contains("未集成"))
    }

    @Test
    fun `低内存降级后云端 provider 缺 Key 时 prepare 明确报认证失败`() {
        val config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = true, cloudApiKey = "")
        val provider = AsrProviderFactory.create(config = config)
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.API_KEY_INVALID, error.code)
        assertTrue(error.message.contains("设置 → 模型"))
    }

    @Test
    fun `createForProviderId 对 deepseek 强制走云端`() {
        val config = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE)
        val provider = AsrProviderFactory.createForProviderId("deepseek", config)
        assertEquals("deepseek", provider.id)
        assertTrue(provider is DeepSeekAsrProvider)
    }

    @Test
    fun `createForProviderId 对 sensevoice_local 保持传入 engine 且不受低内存覆盖`() {
        val localConfig = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE)
        val localProvider = AsrProviderFactory.createForProviderId("sensevoice_local", localConfig)
        assertEquals("sensevoice_local", localProvider.id)

        // 传入 engine=LOCAL 且低内存：effectiveEngine 降级到云端，工厂返回云端 provider。
        val lowRamConfig = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE, isLowRamDevice = true)
        val downgraded = AsrProviderFactory.createForProviderId("sensevoice_local", lowRamConfig)
        assertEquals("deepseek", downgraded.id)

        // 按约定「其余 id → 保持 config.engine」：config 显式是 CLOUD 时即便 id 是本地也走云端。
        val explicitCloud = AsrConfig(engine = AsrEngine.CLOUD_DEEPSEEK)
        val cloudProvider = AsrProviderFactory.createForProviderId("sensevoice_local", explicitCloud)
        assertEquals("deepseek", cloudProvider.id)
    }

    @Test
    fun `createForProviderId 对未知 id 沿用 config engine`() {
        val cloudConfig = AsrConfig(engine = AsrEngine.CLOUD_DEEPSEEK)
        assertEquals("deepseek", AsrProviderFactory.createForProviderId("unknown_provider", cloudConfig).id)

        val localConfig = AsrConfig(engine = AsrEngine.LOCAL_SENSE_VOICE)
        assertEquals("sensevoice_local", AsrProviderFactory.createForProviderId("unknown_provider", localConfig).id)
    }

    @Test
    fun `provider id 常量与设置页选项一致`() {
        assertEquals("sensevoice_local", SenseVoiceProvider.PROVIDER_ID)
        assertEquals("deepseek", DeepSeekAsrProvider.PROVIDER_ID)
    }

    private fun failureOf(result: AppResult<*>): AppError = when (result) {
        is AppResult.Failure -> result.error
        is AppResult.Success -> throw AssertionError("期望失败，实际成功")
    }
}
