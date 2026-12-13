package com.bilimind.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.common.result.getOrNull
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * [SecretStore] 的 Android 实现：KeyStore 管密钥、AES/GCM 管加密、SharedPreferences 只放密文。
 *
 * 为什么不用 `EncryptedSharedPreferences`：
 * 它把「密钥怎么来、IV 怎么放、密文怎么序列化」都藏起来，出错时无法判断是密钥失效
 * 还是条目损坏，也就无法做到「密钥失效 → 清空并引导重新登录」这条明确要求。
 * 自己持有一层 AES/GCM 后，每个异常都能落到具体分支上。
 *
 * 安全边界（改动此文件前请先读）：
 * - 明文只在本类方法内部的临时变量里出现，绝不落盘、绝不进日志、绝不进 [AppError.detail]。
 * - Keystore 里的密钥无法导出（Android Keystore 的硬件/软件实现都不给导出接口），
 *   所以即使 SharedPreferences 文件被拖走，没有设备上这把密钥也解不开。
 * - 密钥别名与 IV 都不是秘密，可以出现在排查信息里；密文与明文不是，永远不要打印。
 */
class AndroidKeystoreSecretStore(
    context: Context,
    private val dispatchers: AppDispatchers,
) : SecretStore {

    /**
     * 只持有 applicationContext：SecretStore 生命周期跟着进程走，
     * 持有 Activity 会让整个界面栈泄漏。
     */
    private val appContext: Context = context.applicationContext ?: context

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Keystore 与 Cipher 都不是线程安全的，而 IO 调度器是多线程的。
     * 这把锁把「取密钥 + 加解密 + 删密钥」串起来，避免并发首次创建别名时互相踩。
     */
    private val cryptoLock = Any()

    override suspend fun put(key: String, value: String): AppResult<Unit> =
        withContext<AppResult<Unit>>(dispatchers.io) {
            // 空键名是调用方的编程错误，但如果抛异常就会炸到 UI 层，统一转成失败。
            if (key.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = MSG_INVALID_KEY,
                        retryable = false,
                    )
                )
            }
            // 契约规定空串等价于删除：这样「清掉某个 token」不用判断存不存在。
            if (value.isEmpty()) {
                return@withContext remove(key)
            }
            appRunCatchingAs(
                code = ErrorCode.DB_WRITE_FAILED,
                userMessage = MSG_WRITE_FAILED,
                retryable = true,
            ) {
                val blob = try {
                    encrypt(value)
                } catch (e: Throwable) {
                    failOnKeyInvalidation(e)
                    throw e
                }
                // commit() 而不是 apply()：必须把「这次真的写进磁盘了吗」变成可返回的失败，
                // 否则上层会以为 token 已存好，重启后才发现又得重新登录。
                val committed = prefs.edit().putString(key, blob).commit()
                ensureCommitted(committed, MSG_WRITE_FAILED, retryable = true)
            }
        }

    override suspend fun get(key: String): AppResult<String?> =
        withContext<AppResult<String?>>(dispatchers.io) {
            if (key.isBlank()) return@withContext AppResult.Success(null)
            // 不存在就是 Success(null)：上层用它判断「还没登录」，这不是错误。
            val blob = prefs.getString(key, null) ?: return@withContext AppResult.Success(null)
            appRunCatchingAs(
                code = ErrorCode.UNKNOWN,
                userMessage = MSG_READ_FAILED,
                retryable = true,
            ) {
                decryptOrRecover(blob, key)
            }
        }

    /**
     * 把「解密失败」分成两种截然不同的后果来处理：
     * - 密钥级故障：交给 [failOnKeyInvalidation] 全清并抛出，让上层引导重新登录。
     * - 单条密文损坏：只删这一条。其他账号的 token 没道理跟着一起阵亡。
     */
    private fun decryptOrRecover(blob: String, key: String): String {
        try {
            return decrypt(blob)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            failOnKeyInvalidation(e)
            prefs.edit().remove(key).commit()
            throw appError(
                code = ErrorCode.UNKNOWN,
                message = MSG_CORRUPTED,
                detail = e::class.java.simpleName,
                retryable = false,
                cause = e,
            )
        }
    }

    override suspend fun remove(key: String): AppResult<Unit> =
        withContext<AppResult<Unit>>(dispatchers.io) {
            appRunCatchingAs(
                code = ErrorCode.DB_WRITE_FAILED,
                userMessage = MSG_REMOVE_FAILED,
            ) {
                // remove() 对不存在的 key 也返回成功，天然幂等，无需先查存在性（少一次竞态窗口）。
                val committed = prefs.edit().remove(key).commit()
                ensureCommitted(committed, MSG_REMOVE_FAILED)
            }
        }

    /**
     * 接口签名不允许返回失败，所以任何异常都折叠成 false。
     * 解密失败也算 false：读不出来的值，对调用方而言等于没存。
     */
    override suspend fun has(key: String): Boolean = get(key).getOrNull()?.isNotEmpty() == true

    /**
     * 退出登录 / 重置应用时调用。
     *
     * 这里把 Keystore 别名一并删掉：密文清空后旧密钥已无用途，留着只是多一份
     * 可被滥用的材料。下次 put 会重新生成，代价只有一次 KeyGenerator.init。
     */
    override suspend fun clearAll(): AppResult<Unit> =
        withContext<AppResult<Unit>>(dispatchers.io) {
            appRunCatchingAs(
                code = ErrorCode.DB_WRITE_FAILED,
                userMessage = MSG_CLEAR_FAILED,
            ) {
                val committed = prefs.edit().clear().commit()
                ensureCommitted(committed, MSG_CLEAR_FAILED)
                deleteKeyEntryBestEffort()
            }
        }

    // ---------------------------------------------------------------- 内部实现

    /**
     * SharedPreferences 写盘失败时**不会抛异常**，只让 `commit()` 返回 false。
     * 如果这里不主动转成异常，上层会以为 token 已经存住，重启后才发现又要重新登录。
     * 抽成方法是为了让三个写入点共用一句文案而不是各自复制一段 if。
     */
    private fun ensureCommitted(committed: Boolean, message: String, retryable: Boolean = false) {
        if (!committed) {
            throw appError(
                code = ErrorCode.DB_WRITE_FAILED,
                message = message,
                retryable = retryable,
            )
        }
    }

    /**
     * 当前密钥可用就复用，不在就新建。
     *
     * `setUserAuthenticationRequired(false)`：凭据要在后台刷新 token、开机后自动续期，
     * 不能要求每次读写都过生物识别。
     * `setRandomizedEncryptionRequired(true)`：强制 Keystore 每次加密都换随机 IV，
     * 反过来也意味着 init 时**不能**自带 IV，否则抛 InvalidAlgorithmParameterException。
     */
    private fun loadOrCreateKey(): SecretKey = synchronized(cryptoLock) {
        val existing = androidKeyStore().getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            return@synchronized existing
        }
        val generator = KeyGenerator.getInstance(KEY_ALGORITHM, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setUserAuthenticationRequired(false)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        val created = generator.generateKey()
        // 走到这里说明旧密钥已经不在了（用户改锁屏、恢复备份、系统清理过 Keystore）。
        // 此刻残留的密文全部只能用旧密钥解开，不清理就是一批「必然解不开的死条目」，
        // 将来逐个 get 都会走到「密文损坏」分支并各自报一次错。一次性在这里清掉，
        // 让「密钥没了」只表现为一次明确的重新登录提示。
        val orphaned = prefs.all.size
        if (orphaned > 0) {
            // 只记录条数：键名里可能含 providerId 之类信息，没必要带出来。
            AppLogger.w(TAG, "检测到 Keystore 密钥已重建，清除 $orphaned 条失效密文")
            prefs.edit().clear().commit()
        }
        created
    }

    /**
     * 解密路径专用：绝不「顺手新建一把密钥」。
     * 新建出来的密钥对旧密文必然标签不匹配，等于把「密钥丢失」伪装成「密文损坏」，
     * 会让上层误以为是数据问题而不是需要重新登录。所以这里直接按密钥级故障处理。
     */
    private fun requireKey(): SecretKey = synchronized(cryptoLock) {
        val existing = androidKeyStore().getKey(KEY_ALIAS, null) as? SecretKey
        if (existing == null) {
            // 消息里不含任何密钥材料，只用于区分故障类别。
            throw UnrecoverableKeyException("keystore entry absent: $KEY_ALIAS")
        }
        existing
    }

    /**
     * AndroidKeyStore 是进程级单例，`getInstance` 之后必须先 `load` 才能用。
     * 这里显式走 `(InputStream, password)` 双参重载：AndroidKeyStore 两个参数都被忽略，
     * 写全参数是为了一眼能看出「这里没有也不需要有密码」。
     */
    private fun androidKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null, null) }

    /** 返回 `base64(iv) : base64(ciphertext)` 形式的密文包，可安全地放进 SharedPreferences。 */
    private fun encrypt(plain: String): String = synchronized(cryptoLock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateKey())
        // randomizedEncryptionRequired 打开了，IV 由 Keystore 生成，只能从这里取出来。
        val iv = cipher.iv
        val cipherText = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        buildString {
            append(Base64.encodeToString(iv, Base64.NO_WRAP))
            append(SEPARATOR)
            append(Base64.encodeToString(cipherText, Base64.NO_WRAP))
        }
    }

    private fun decrypt(blob: String): String = synchronized(cryptoLock) {
        val separatorIndex = blob.indexOf(SEPARATOR)
        if (separatorIndex <= 0 || separatorIndex == blob.length - 1) {
            // 格式不对等价于这条记录作废，交给上层按「损坏」处理；不打印 blob 本身。
            throw IllegalStateException("malformed secret blob")
        }
        // 两侧都 trim：契约文档里把格式写成 "base64(iv) : base64(ciphertext)"（带空格），
        // 而此处写盘不带空格。解析两端都容忍，将来格式漂移也不会炸。
        val iv = Base64.decode(blob.substring(0, separatorIndex).trim(), Base64.NO_WRAP)
        val cipherText = Base64.decode(blob.substring(separatorIndex + 1).trim(), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, requireKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(cipherText), Charsets.UTF_8)
    }

    /**
     * 密钥被系统干掉的情形：用户改了锁屏/指纹、密钥被移除、备份恢复到新设备等。
     * 这些情况下旧密文永久不可读，唯一正确的动作是清空并让上层引导重新登录。
     */
    private fun isKeyLevelFailure(e: Throwable): Boolean =
        e is UnrecoverableKeyException ||
            // KeyPermanentlyInvalidatedException 是 InvalidKeyException 的子类，
            // 单独列出来是为了让「用户改了锁屏/指纹」这条路径在源码里可见。
            e is KeyPermanentlyInvalidatedException ||
            e is InvalidKeyException

    /**
     * 密钥级故障的统一出口：先清掉不可用的密钥与全部密文，再转成带用户文案的失败。
     * 非密钥级故障直接返回，让调用方按自己的语义继续处理。
     */
    private fun failOnKeyInvalidation(e: Throwable) {
        if (e is CancellationException) return
        if (!isKeyLevelFailure(e)) return
        wipeAllSecrets()
        throw appError(
            code = ErrorCode.UNKNOWN,
            message = MSG_KEY_INVALIDATED,
            // 只留异常类名：类名足以定位分支，且不可能夹带密钥或明文。
            detail = e::class.java.simpleName,
            retryable = false,
            cause = e,
        )
    }

    /** 善后路径：两步都是尽力而为，任何一步失败都不能把「引导重新登录」这件事本身搞挂。 */
    private fun wipeAllSecrets() {
        try {
            prefs.edit().clear().commit()
        } catch (e: Throwable) {
            // 只记录类别，不记录内容。
            AppLogger.w(TAG, "清除本地密文失败: " + e::class.java.simpleName)
        }
        deleteKeyEntryBestEffort()
    }

    private fun deleteKeyEntryBestEffort() {
        try {
            synchronized(cryptoLock) {
                val keyStore = androidKeyStore()
                if (keyStore.containsAlias(KEY_ALIAS)) {
                    keyStore.deleteEntry(KEY_ALIAS)
                }
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "删除 Keystore 别名失败: " + e::class.java.simpleName)
        }
    }

    private companion object {
        const val TAG = "SecretStore"

        /** 库类型：密钥由系统 TEE/StrongBox 或本机安全存储托管，不可导出。 */
        const val ANDROID_KEYSTORE = "AndroidKeyStore"

        const val KEY_ALGORITHM = "AES"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SIZE_BITS = 256

        /** 带版本号：将来换算法/换参数时改别名即可，旧密文与旧密钥自然作废。 */
        const val KEY_ALIAS = "bilimind_secret_key_v1"

        const val PREFS_NAME = "bilimind_secrets"

        /** IV 与密文之间的分隔符，格式固定为 `base64(iv):base64(ciphertext)`。 */
        const val SEPARATOR = ':'

        const val GCM_TAG_BITS = 128

        const val MSG_INVALID_KEY = "内部错误：凭据名称为空"
        const val MSG_WRITE_FAILED = "无法保存本地凭据，请重试"
        const val MSG_READ_FAILED = "无法读取本地凭据，请重试"
        const val MSG_REMOVE_FAILED = "无法清除本地凭据，请重试"
        const val MSG_CLEAR_FAILED = "无法重置本地凭据，请重试"
        const val MSG_CORRUPTED = "本地凭据已损坏，请重新登录"
        const val MSG_KEY_INVALIDATED = "安全存储密钥已失效，请重新登录"
    }
}
