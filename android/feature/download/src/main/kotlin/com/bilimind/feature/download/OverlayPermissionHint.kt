package com.bilimind.feature.download

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 后台保活提示。
 *
 * 为什么需要这个组件：B 站视频动辄几百 MB，下载必然要跨应用切后台。
 * 国产 ROM 的省电策略会在息屏后冻结进程，表现就是"进度停住不动、重新打开又跳一段"，
 * 用户很容易把它误判成"下载功能坏了"。所以这里在下载页上把因果关系讲清楚，
 * 并给一个直达设置的入口。
 *
 * **这个组件本身不申请任何权限、不调用任何系统 API**：
 * 它只渲染提示并回调 [onOpenSettings]，跳不跳、跳到哪，由持有 Activity 的调用方决定。
 * 这样 feature 模块保持纯 UI，同时避免在这里硬编码 Intent Action 带来的机型兼容问题。
 *
 * 提示是**可关闭**的：它是建议而不是错误，用户选择忽略后不该每次进页面都被拦一次。
 * 关闭状态由调用方持久化（本组件无状态，`visible` 由外部控制）。
 */
@Composable
fun OverlayPermissionHint(
    visible: Boolean,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // visible 为 false 时整块不占位：用早退而不是 `if` 包住内部，
    // 保证关闭后布局立刻收回，不会留一段空白。
    if (!visible) return

    val extra = LocalBiliMindExtra.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.lg))
            // 用 warning 的淡底而不是 danger：这是"可能发生"的风险，
            // 不是已经出错的故障，用红色会让用户以为下载已经失败。
            .background(extra.warning.copy(alpha = 0.10f))
            .padding(start = Space.lg, end = Space.md, top = Space.md, bottom = Space.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "让下载在后台继续",
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "不再提示",
                    style = MaterialTheme.typography.labelMedium,
                    color = extra.textTertiary,
                )
            }
        }

        Spacer(Modifier.height(Space.xs))

        Text(
            text = "部分手机会在息屏后冻结后台进程，导致下载暂停。把本应用加入电池优化白名单" +
                "（或允许后台活动），可以显著减少这种情况。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )

        Spacer(Modifier.height(Space.xs))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = onOpenSettings,
                contentPadding = PaddingValues(horizontal = Space.md),
            ) {
                Text(
                    text = "去设置",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.warning,
                )
            }
        }
    }
}
