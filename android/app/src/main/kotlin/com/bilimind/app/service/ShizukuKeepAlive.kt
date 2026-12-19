package com.bilimind.app.service

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import com.bilimind.core.common.log.AppLogger
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * 可选的 Shizuku 保活增强。
 *
 * Shizuku 不是运行必需项：未安装 / 未授权 / 授权被拒时全部静默跳过，只依赖前台服务。
 * 授权后通过 shell 身份把本应用加入 Doze 白名单、设为 active standby bucket，
 * 降低后台转写/下载被系统冻结或杀死的概率。
 */
object ShizukuKeepAlive {
    private const val TAG = "ShizukuKeepAlive"
    private const val REQUEST_CODE = 0x5A1

    @Volatile
    private var listenersInstalled = false

    @Volatile
    private var requestedOnce = false

    @Volatile
    private var applying = false

    @Volatile
    private var applied = false

    /** 在 Activity onResume 里调用：有 Shizuku 时触发一次授权，授权完成后应用保活设置。 */
    fun onActivityResumed(activity: Activity) {
        installListeners(activity)
        val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!available) return
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (granted) {
            applyKeepAlive(activity)
            return
        }
        if (requestedOnce) return
        requestedOnce = true
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { AppLogger.w(TAG, "请求 Shizuku 权限失败：" + it::class.java.simpleName) }
    }

    private fun installListeners(activity: Activity) {
        if (listenersInstalled) return
        listenersInstalled = true
        runCatching {
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == REQUEST_CODE && grantResult == PackageManager.PERMISSION_GRANTED) {
                    applyKeepAlive(activity)
                }
            }
            Shizuku.addBinderReceivedListenerSticky {
                if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(-1) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    applyKeepAlive(activity)
                }
            }
        }.onFailure { AppLogger.w(TAG, "注册 Shizuku 监听失败：" + it::class.java.simpleName) }
    }

    private fun applyKeepAlive(context: Context) {
        if (applied || applying) return
        applying = true
        val pkg = context.packageName
        val script = listOf(
            "am set-standby-bucket $pkg active",
            "cmd deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
        ).joinToString("; ")
        // binder 调用与 waitFor 都可能阻塞，放到后台线程，避免在 onResume 卡主线程。
        Thread {
            val ok = runCatching {
                val binder = Shizuku.getBinder() ?: return@runCatching false
                // Shizuku 13 移除了 Shizuku.newProcess，直接用 AIDL 接口在 shell 身份执行命令。
                // IShizukuService 本身直接用 getBinder() 的原始 binder，不能再用 ShizukuBinderWrapper 包一层。
                val service = IShizukuService.Stub.asInterface(binder)
                val process = service.newProcess(arrayOf("sh", "-c", script), null, null)
                process.waitFor() == 0
            }.onFailure { AppLogger.w(TAG, "应用 Shizuku 保活失败：" + it::class.java.simpleName) }
                .getOrDefault(false)
            applying = false
            applied = ok
        }.start()
    }
}
