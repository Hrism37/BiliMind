package com.bilimind.core.common.repo

import com.bilimind.core.common.result.AppResult

/**
 * 加密键值存储。**所有密钥、Token、RefreshToken 只能经由它落盘**，
 * 禁止进 Room、DataStore 明文、SharedPreferences 明文或任何日志。
 *
 * 实现位于 :core:security（Android Keystore + AES/GCM）。
 * 接口放在 :core:common 是为了让 :data:* 与 :core:database 都能依赖契约
 * 而不依赖具体实现。
 */
interface SecretStore {

    /** 写入或覆盖。value 为空串等价于 [remove]。 */
    suspend fun put(key: String, value: String): AppResult<Unit>

    /** 读取；不存在返回 Success(null)，**不是** Failure。 */
    suspend fun get(key: String): AppResult<String?>

    /** 删除；不存在也算成功（幂等）。 */
    suspend fun remove(key: String): AppResult<Unit>

    /** 是否已存有非空值。 */
    suspend fun has(key: String): Boolean

    /** 清空本 App 的全部密钥（退出登录 / 重置应用时调用）。 */
    suspend fun clearAll(): AppResult<Unit>
}

/** SecretStore 的键名常量。集中管理，避免散落的字符串字面量。 */
object SecretKeys {
    /** WorkBuddy accessToken（CN 区域）。 */
    const val WORKBUDDY_ACCESS_TOKEN = "workbuddy.cn.access_token"

    /** WorkBuddy refreshToken（CN 区域）。 */
    const val WORKBUDDY_REFRESH_TOKEN = "workbuddy.cn.refresh_token"

    /** WorkBuddy 凭据域，例如 www.codebuddy.cn。决定走哪个网关。 */
    const val WORKBUDDY_DOMAIN = "workbuddy.cn.domain"

    /** WorkBuddy accessToken 过期时间（epoch 秒，字符串形式）。 */
    const val WORKBUDDY_EXPIRES_AT = "workbuddy.cn.expires_at"

    /** WorkBuddy 账号 uid，用于 X-User-Id。 */
    const val WORKBUDDY_UID = "workbuddy.cn.uid"

    /** WorkBuddy 昵称，仅展示用。 */
    const val WORKBUDDY_NICKNAME = "workbuddy.cn.nickname"

    /**
     * 用户自己的 B站 Cookie（原始 `SESSDATA=...; bili_jct=...` 串）。
     *
     * 为什么放 SecretStore 而不是 DataStore：Cookie 等价于登录凭据，拿到即可冒用账号，
     * 必须走 Android Keystore 加密；也禁止写进日志、偏好或界面回显。
     */
    const val BILI_COOKIE = "bili.cookie"

    /** 通用 OpenAI 兼容 / DeepSeek 的 API Key，键名带 providerId 后缀。 */
    fun apiKey(providerId: String): String = "provider.$providerId.api_key"
}
