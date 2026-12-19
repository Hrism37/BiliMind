package com.bilimind.app

import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.app.di.AppGraph
import com.bilimind.app.service.ShizukuKeepAlive
import com.bilimind.app.tile.TileTapController
import com.bilimind.app.ui.BiliMindRoot
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.ui.theme.BiliMindTheme
import com.bilimind.core.ui.theme.ThemeMode

/**
 * 唯一 Activity。所有页面由 Compose Navigation 承载。
 *
 * 为什么单 Activity：平板双栏与横竖屏切换都发生在页面内部，
 * 多 Activity 会让「同一个视频的上下文」在转屏/分屏时丢失。
 *
 * 磁贴入口：快捷设置磁贴点击会带着 [com.bilimind.app.tile.TileRequest.ACTION_TILE] 启动本 Activity；
 * 剪贴板只在窗口获得焦点且未锁屏时由 [TileTapController] 读一次（详见该类注释）。
 */
class MainActivity : ComponentActivity() {

    private lateinit var graph: AppGraph
    private lateinit var tileTapController: TileTapController

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        graph = (application as BiliMindApplication).graph
        tileTapController = TileTapController(this)
        tileTapController.onIntent(intent)
        requestNotificationPermissionIfNeeded()

        setContent {
            // 主题模式/纯黑跟随设置页偏好；首帧用默认值避免闪白。
            val preferences by graph.preferencesStore.preferences
                .collectAsStateWithLifecycle(initialValue = UserPreferences())

            BiliMindTheme(
                mode = preferences.darkMode.toThemeMode(),
                amoled = preferences.amoledBlack,
            ) {
                BiliMindRoot(
                    graph = graph,
                    tileRequests = tileTapController.requests,
                    onTileRequestConsumed = tileTapController::consume,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        tileTapController.onIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        ShizukuKeepAlive.onActivityResumed(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        tileTapController.onWindowFocusChanged(hasFocus)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0x4E01)
        }
    }

    private fun DarkMode.toThemeMode(): ThemeMode = when (this) {
        DarkMode.SYSTEM -> ThemeMode.SYSTEM
        DarkMode.LIGHT -> ThemeMode.LIGHT
        DarkMode.DARK -> ThemeMode.DARK
    }
}
