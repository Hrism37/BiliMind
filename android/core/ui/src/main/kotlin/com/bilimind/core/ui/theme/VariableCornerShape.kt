package com.bilimind.core.ui.theme

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * 变曲率圆角（variable-curvature corner）。
 *
 * 与普通四分之一圆弧（RoundedCornerShape）和均匀连续曲率（squircle）不同：
 * 每一段圆角是一条三次贝塞尔，曲率从直线段的 0 过渡到圆角中部的大曲率，
 * 再由 [smoothness] 控制「饱满度」。默认 0.72（标准圆为 0.5523，
 * 越大越接近超椭圆的饱满转角），用来替代散落各处的 RoundedCornerShape。
 *
 * 继承 [CornerBasedShape] 以兼容 Material3 1.4 `Shapes` 的 `CornerBasedShape` 参数；
 * 不直接重写 `createOutline(size, layoutDirection, density)`，由基类把 Dp 圆角换算成 px。
 */
class VariableCornerShape(
    topStartSize: CornerSize,
    topEndSize: CornerSize,
    bottomEndSize: CornerSize,
    bottomStartSize: CornerSize,
    private val smoothness: Float = 0.72f,
) : CornerBasedShape(topStartSize, topEndSize, bottomEndSize, bottomStartSize) {

    /** 常用构造：四角同一半径（dp），也可分别指定。 */
    constructor(
        radius: Dp = 0.dp,
        topStart: Dp = radius,
        topEnd: Dp = radius,
        bottomEnd: Dp = radius,
        bottomStart: Dp = radius,
        smoothness: Float = 0.72f,
    ) : this(
        topStartSize = CornerSize(topStart),
        topEndSize = CornerSize(topEnd),
        bottomEndSize = CornerSize(bottomEnd),
        bottomStartSize = CornerSize(bottomStart),
        smoothness = smoothness,
    )

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection,
    ): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(Rect(0f, 0f, w, h))
        val k = smoothness.coerceIn(0.5f, 0.95f)
        val maxRadius = minOf(w, h) / 2f
        val ts = topStart.coerceIn(0f, maxRadius)
        val te = topEnd.coerceIn(0f, maxRadius)
        val be = bottomEnd.coerceIn(0f, maxRadius)
        val bs = bottomStart.coerceIn(0f, maxRadius)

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

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize,
    ): CornerBasedShape = VariableCornerShape(
        topStartSize = topStart,
        topEndSize = topEnd,
        bottomEndSize = bottomEnd,
        bottomStartSize = bottomStart,
        smoothness = smoothness,
    )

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
