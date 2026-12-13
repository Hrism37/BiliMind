package com.bilimind.app.ui.home

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.bilimind.app.R
import com.bilimind.app.di.AppGraph
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 首页。视觉重心只有一个：磁铁。
 *
 * 为什么磁铁不是普通 FAB：它是这个应用唯一需要被记住的符号。
 * 所以它占据页面视觉中心、有自己的微动画，而不是缩在角落当一个按钮。
 */
@Composable
fun HomeScreen(graph: AppGraph) {
    val extra = LocalBiliMindExtra.current
    var showInputSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = Space.xl),
    ) {
        Spacer(Modifier.height(Space.xxl))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "BiliMind",
                style = MaterialTheme.typography.headlineSmall,
                color = extra.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "本地优先",
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        }

        Spacer(Modifier.weight(1f))

        MagnetEntry(
            onClick = { showInputSheet = true },
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )

        Spacer(Modifier.height(Space.lg))

        Text(
            text = stringResource(R.string.home_magnet_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.weight(1f))

        EmptyRecent()

        Spacer(Modifier.height(Space.xl))
    }

    if (showInputSheet) {
        // 输入弹窗由独立文件承载，避免首页文件膨胀。
        LinkInputDialog(onDismiss = { showInputSheet = false })
    }
}

/**
 * 磁铁入口：U 形磁体 + 呼吸的磁场弧线。
 *
 * 动画只作用于**外部磁场弧线**，磁体本体保持静止——
 * 让符号本身动会显得廉价，让磁场动才符合"在吸附"的语义。
 */
@Composable
private fun MagnetEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary

    val transition = rememberInfiniteTransition(label = "magnet")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )

    // 外圈半径随脉冲扩张并淡出，形成"磁场向外扩散"的观感。
    val ringRadius = 34.dp + (18.dp * pulse)
    val ringAlpha = (1f - pulse).coerceIn(0f, 1f) * 0.35f

    Box(
        modifier = modifier.size(148.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)

            // 扩散的磁场环
            drawCircle(
                color = accent.copy(alpha = ringAlpha),
                radius = ringRadius.toPx(),
                center = center,
                style = Stroke(width = 1.5.dp.toPx()),
            )

            // 磁体本体：U 形，开口朝上
            val magnetWidth = 44.dp.toPx()
            val magnetHeight = 52.dp.toPx()
            val strokeW = 13.dp.toPx()
            val left = center.x - magnetWidth / 2f
            val top = center.y - magnetHeight / 2f

            // 用两段直线 + 半圆画 U 形（开口朝上）
            val arcSize = magnetWidth - strokeW
            val path = Path().apply {
                moveTo(left + strokeW / 2f, top)
                lineTo(left + strokeW / 2f, top + magnetHeight / 2f)
                arcTo(
                    rect = Rect(
                        offset = Offset(left + strokeW / 2f, top + magnetHeight / 2f - arcSize / 2f),
                        size = Size(arcSize, arcSize),
                    ),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 180f,
                    forceMoveTo = false,
                )
                lineTo(left + magnetWidth - strokeW / 2f, top)
            }
            drawPath(
                path = path,
                color = accent,
                style = Stroke(width = strokeW, cap = StrokeCap.Butt),
            )

            // 两极：短而亮的端帽，暗示"吸力最强的地方"
            val poleH = 9.dp.toPx()
            drawRect(
                color = androidx.compose.ui.graphics.Color(0xFFFB7299),
                topLeft = Offset(left + strokeW / 2f - strokeW / 2f, top - poleH / 2f),
                size = Size(strokeW, poleH),
            )
            drawRect(
                color = androidx.compose.ui.graphics.Color(0xFFFB7299),
                topLeft = Offset(left + magnetWidth - strokeW / 2f - strokeW / 2f, top - poleH / 2f),
                size = Size(strokeW, poleH),
            )
        }

        // 点击热区覆盖整个磁铁区域，且大于视觉尺寸，符合触控目标下限。
        Box(
            modifier = Modifier
                .size(148.dp)
                .clip(CircleShape)
                .clickable(
                    // 交互源必需；indication = null 去掉默认涟漪。
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
        )
    }
}

@Composable
private fun EmptyRecent() {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(Space.lg),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Text(
            text = stringResource(R.string.home_empty_title),
            style = MaterialTheme.typography.titleSmall,
            color = extra.textPrimary,
        )
        Text(
            text = stringResource(R.string.home_empty_body),
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
    }
}
