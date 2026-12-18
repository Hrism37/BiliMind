package com.bilimind.app.tile

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * 磁贴点击 → 「一次剪贴板读取」的唯一守门人。
 *
 * 生命周期约束全部收在这里，方便审查：
 * 1. **只有在 Activity 窗口获得焦点、且系统未锁屏时**才读剪贴板；
 * 2. 每次点击只读**一次**，读完把 pending 清掉；
 * 3. 连续快速点击（< [DEBOUNCE_MS]）只算一次，避免两次磁贴点击弹出两个确认框；
 * 4. 不注册广播、不监听剪贴板变化、不用 Handler 轮询——只由生命周期回调驱动。
 *
 * 线程：只在主线程被调用（Activity 回调都在主线程），内部用 [AtomicLong] 仅作保险。
 */
class TileTapController(context: Context) {

    private val appContext = context.applicationContext
    private val keyguard = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    private val _requests = MutableStateFlow<TileRequest.Event?>(null)

    /** 最近一次需要界面处理的磁贴请求；null 表示没有待处理请求。 */
    val requests: StateFlow<TileRequest.Event?> = _requests.asStateFlow()

    private var windowFocused = false
    private var pendingTileTap = false
    private var lastAcceptedTapMs = 0L
    private val sequence = AtomicLong(0)

    /** Activity 的 onCreate / onNewIntent 里调用。 */
    fun onIntent(intent: Intent?) {
        if (intent?.action != TileRequest.ACTION_TILE) return
        // 消费掉 action：转屏/重建时 Activity 会带着同一个 intent 再次 onCreate，
        // 不清掉就会把「转屏」误当成「又点了一次磁贴」。
        intent.action = null
        val now = System.currentTimeMillis()
        if (pendingTileTap) return // 已经有一次点击在等窗口焦点，合并为一次
        if (now - lastAcceptedTapMs < DEBOUNCE_MS) return
        lastAcceptedTapMs = now
        pendingTileTap = true
        tryDeliver()
    }

    /** Activity.onWindowFocusChanged 里调用。 */
    fun onWindowFocusChanged(hasFocus: Boolean) {
        windowFocused = hasFocus
        if (hasFocus) tryDeliver()
    }

    /** 界面处理完一次请求（弹出确认框、跳转输入页等）后调用。 */
    fun consume(id: Long) {
        val current = _requests.value
        if (current != null && current.id == id) {
            _requests.value = null
        }
    }

    /**
     * 满足条件才真正读剪贴板。
     *
     * 锁屏时**保持 pending**：系统解锁后窗口会重新获得焦点，
     * 那时会再次走到这里，自然完成读取——不需要额外监听解锁广播。
     */
    private fun tryDeliver() {
        if (!pendingTileTap) return
        if (!windowFocused) return
        if (keyguard?.isKeyguardLocked == true) return

        pendingTileTap = false
        // 此刻：Activity 前台 + 有窗口焦点 + 未锁屏，满足「前台应用读剪贴板一次」的所有前提。
        val result = TileClipboard.classify(TileClipboard.readNow(appContext))
        _requests.value = TileRequest.Event(id = sequence.incrementAndGet(), result = result)
    }

    private companion object {
        /** 两次磁贴点击之间的最小间隔；小于它视为误触/连点，只处理一次。 */
        const val DEBOUNCE_MS = 500L
    }
}
