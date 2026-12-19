package com.bilimind.core.ui.theme;

import androidx.compose.foundation.shape.CornerBasedShape;
import androidx.compose.material3.Shapes;

/**
 * Material3 1.4 的 Shapes 主构造器是 internal（带 8 个参数含默认值），
 * Kotlin 调用 5 参数公共构造器时会被重载解析到 internal 主构造器导致编译失败；
 * 这里用 Java 显式调用字节码中的 public 5 参数构造器。
 */
public final class BiliMindShapesFactory {
    private BiliMindShapesFactory() {}

    public static Shapes create(
            CornerBasedShape extraSmall,
            CornerBasedShape small,
            CornerBasedShape medium,
            CornerBasedShape large,
            CornerBasedShape extraLarge) {
        return new Shapes(extraSmall, small, medium, large, extraLarge);
    }
}
