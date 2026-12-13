package com.bilimind.app.ui.placeholder

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space

/**
 * 尚未接入的页面统一用这个占位。
 *
 * 刻意写成「明确说明将做什么」，而不是一个旋转的加载圈：
 * 后者会让用户以为在联网，实际上什么都没发生——这是需求里点名禁止的。
 */
@Composable
internal fun PendingScreen(title: String, body: String) {
    val extra = LocalBiliMindExtra.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.sm),
            modifier = Modifier.padding(horizontal = Space.xl),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun DownloadsScreen() = PendingScreen(
    title = "下载管理",
    body = "分块并发下载、断点续传与任务持久化将在这一版接入。",
)

@Composable
fun ModelsScreen(graph: com.bilimind.app.di.AppGraph) = PendingScreen(
    title = "模型管理",
    body = "DeepSeek / WorkBuddy / 兼容 API 的独立配置与连接测试将在这里。",
)

@Composable
fun SettingsScreen() = PendingScreen(
    title = "设置",
    body = "主题、并发数、默认模型等偏好将在这里配置。",
)
