package com.bilimind.data.asr

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工厂单测：当前只保留云端 DeepSeek 实现，`create` / `createForProviderId` 都返回它。
 *
 * 这些用例只构造 provider（DeepSeekAsrProvider 的 OkHttpClient 是 lazy 的），不访问网络。
 */
class AsrProviderFactoryTest {

    @Test
    fun `工厂返回云端 DeepSeek provider`() {
        val provider = AsrProviderFactory.create(config = AsrConfig())
        assertEquals("deepseek", provider.id)
        assertEquals("DeepSeek 云端", provider.displayName)
        assertTrue(provider is DeepSeekAsrProvider)
        assertTrue(provider is DetailedAsrProvider)
    }

    @Test
    fun `createForProviderId 对 deepseek 返回云端 provider`() {
        val provider = AsrProviderFactory.createForProviderId("deepseek", AsrConfig(cloudApiKey = "sk-test"))
        assertEquals(DeepSeekAsrProvider.PROVIDER_ID, provider.id)
        assertTrue(provider is DeepSeekAsrProvider)
    }

    @Test
    fun `createForProviderId 对未知 id 仍返回云端 provider 由管线校验 id 不一致`() {
        val provider = AsrProviderFactory.createForProviderId("sensevoice_local", AsrConfig())
        assertEquals(DeepSeekAsrProvider.PROVIDER_ID, provider.id)
        assertEquals("deepseek", provider.id)
    }

    @Test
    fun `缺 Key 时 prepare 明确报认证失败`() {
        val config = AsrConfig(cloudApiKey = "")
        val provider = AsrProviderFactory.create(config = config)
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.API_KEY_INVALID, error.code)
        assertTrue(error.message.contains("设置 → 模型"))
    }

    @Test
    fun `有 Key 时 prepare 成功`() {
        val provider = AsrProviderFactory.create(config = AsrConfig(cloudApiKey = "sk-test"))
        val result = runBlocking { provider.prepare() }
        assertTrue(result is AppResult.Success)
    }

    @Test
    fun `provider id 常量与设置页选项一致`() {
        assertEquals("deepseek", DeepSeekAsrProvider.PROVIDER_ID)
    }

    private fun failureOf(result: AppResult<*>): com.bilimind.core.common.error.AppError = when (result) {
        is AppResult.Failure -> result.error
        is AppResult.Success -> throw AssertionError("期望失败，实际成功")
    }
}
