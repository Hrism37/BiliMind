package com.bilimind.core.ui.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * 变曲率圆角（variable-curvature corner）。
 *
 * 与普通四分之一圆弧（RoundedCornerShape）和均匀连续曲率（squircle）不同：
 * 每一段圆角是一条三次贝塞尔，曲率从直线段的 0 平滑过渡到圆角中部的大曲率，
 * 再由 [smoothness] 控制「饱满度」。默认 0.72（标准圆为 0.5523，
 * 越大越接近超椭圆的饱满转角），用来替代散落各处的 RoundedCornerShape。
 *
 * 说明：Compose 的 Shape 只能输出路径轮廓；对 Card/Button/Box 的 clip 与 background
 * 都生效。它不做真正的 G2 连续导数数学建模，但视觉上呈现的是「变曲率」而非单一半径圆弧。
 */
class VariableCornerShape(
    radius: Dp = 0.dp,
    private val topStart: Dp = radius,
    private val topEnd: Dp = radius,
    private val bottomEnd: Dp = radius,
    private val bottomStart: Dp = radius,
    private val smoothness: Float = 0.72f,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(Rect(0f, 0f, w, h))
        val k = smoothness.coerceIn(0.5f, 0.95f)
        val maxRadius = minOf(w, h) / 2f
        val ts = with(density) { topStart.toPx() }.coerceIn(0f, maxRadius)
        val te = with(density) { topEnd.toPx() }.coerceIn(0f, maxRadius)
        val be = with(density) { bottomEnd.toPx() }.coerceIn(0f, maxRadius)
        val bs = with(density) { bottomStart.toPx() }.coerceIn(0f, maxRadius)

        val path = Path().apply {
            moveTo(ts, 0f)
            lineTo(w - te, 0f)
            if (te > 0f) {
                cubicTo(
                    w - te * (1f - k), 0f,
                    w, te * (1f - k),
                    w, te,
                )
            }
            lineTo(w, h - be)
            if (be > 0f) {
                cubicTo(
                    w, h - be * (1f - k),
                    w - be * (1f - k), h,
                    w - be, h,
                )
            }
            lineTo(bs, h)
            if (bs > 0f) {
                cubicTo(
                    bs * (1f - k), h,
                    0f, h - bs * (1f - k),
                    0f, h - bs,
                )
            }
            lineTo(0f, ts)
            if (ts > 0f) {
                cubicTo(
                    0f, ts * (1f - k),
                    ts * (1f - k), 0f,
                    ts, 0f,
                )
            }
            close()
        }
        return Outline.Generic(path)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VariableCornerShape) return false
        return topStart == other.topStart && topEnd == other.topEnd &&
            bottomEnd == other.bottomEnd && bottomStart == other.bottomStart &&
            smoothness == other.smoothness
    }

    override fun hashCode(): Int {
        var result = topStart.hashCode()
        result = 31 * result + topEnd.hashCode()
        result = 31 * result + bottomEnd.hashCode()
        result = 31 * result + bottomStart.hashCode()
        result = 31 * result + smoothness.hashCode()
        return result
    }
}
