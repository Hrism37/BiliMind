package com.bilimind.app.tile

import com.bilimind.core.common.repo.ParseMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * 磁贴悬浮窗 → 主界面导航的一次性请求桥。
 *
 * `BiliMindRoot` 的 NavController 归主界面所有，悬浮窗不直接触碰它：
 * 悬浮窗只发出「导航到这条路由」的请求，由 `BiliMindRoot` 收集后 navigate 并 consume。
 * 这里直接携带与 `BiliMindRoot.Routes` 完全一致的 route 字符串，主界面不需要再解析参数。
 */
object TileOverlayBridge {

    data class NavigationRequest(val id: Long, val route: String)

    private val _requests = MutableStateFlow<NavigationRequest?>(null)
    val requests: StateFlow<NavigationRequest?> = _requests.asStateFlow()

    private val sequence = AtomicLong(0)

    /** 发出一次导航请求，返回请求 id（供 consume 使用）。 */
    fun request(route: String): Long {
        val id = sequence.incrementAndGet()
        _requests.value = NavigationRequest(id, route)
        return id
    }

    /** 主界面处理完（已 navigate）后调用；只清除匹配 id 的请求，避免新请求被旧回调清掉。 */
    fun consume(id: Long) {
        if (_requests.value?.id == id) _requests.value = null
    }

    /** 「解析」按钮：进入 parse 路由，由 parse 页按模式继续（AI 模式会转写并总结）。 */
    fun requestParse(raw: String, mode: ParseMode = ParseMode.AI): Long =
        request(parseRoute(raw, mode))

    /** 「仅转文字」按钮：直接进入 prepare 路由（需要先 resolve 得到 bvid / partId）。 */
    fun requestPrepare(bvid: String, partId: Long, mode: ParseMode = ParseMode.TEXT_ONLY): Long =
        request(prepareRoute(bvid, partId, mode))

    /** 与 `BiliMindRoot.Routes.parse(raw, mode)` 同一格式。 */
    fun parseRoute(raw: String, mode: ParseMode): String =
        "parse/${encodeUriComponent(raw)}?mode=${mode.name}"

    /** 与 `BiliMindRoot.Routes.prepare(bvid, partId, mode)` 同一格式。 */
    fun prepareRoute(bvid: String, partId: Long, mode: ParseMode): String =
        "prepare/$bvid/$partId?mode=${mode.name}"

    /**
     * 与 `android.net.Uri.encode` 默认保留字符集一致的纯 Kotlin 编码，
     * 便于在 JVM 单测里验证路由格式（不依赖 Android 框架）。
     */
    internal fun encodeUriComponent(value: String): String {
        val allowed = "-_.!~*'()"
        val out = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c.toChar().toString() in allowed
            ) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(HEX[c ushr 4])
                out.append(HEX[c and 0x0F])
            }
        }
        return out.toString()
    }

    private const val HEX = "0123456789ABCDEF"
}
