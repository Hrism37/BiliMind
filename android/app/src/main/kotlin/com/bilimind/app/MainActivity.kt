package com.bilimind.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.bilimind.app.ui.BiliMindRoot
import com.bilimind.core.ui.theme.BiliMindTheme
import com.bilimind.core.ui.theme.ThemeMode

/**
 * 唯一 Activity。所有页面由 Compose Navigation 承载。
 *
 * 为什么单 Activity：平板双栏与横竖屏切换都发生在页面内部，
 * 多 Activity 会让「同一个视频的上下文」在转屏/分屏时丢失。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val graph = (application as BiliMindApplication).graph

        setContent {
            // 主题模式暂时跟随系统；设置页接入后会改为读取 DataStore。
            BiliMindTheme(mode = ThemeMode.SYSTEM, amoled = false) {
                BiliMindRoot(graph = graph)
            }
        }
    }
}
