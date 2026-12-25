package com.bilimind.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape

/**
 * 新设计系统组件（BiliMind 0.3 · Apple 克制 × 硬核工具）。
 * 旧 DesignComponents 保留用于兼容迁移中的页面；新页面只使用本文件与主题 Token。
 */

/** 轻量顶栏（兼容旧 TopBar 样式，默认无底部分隔线）。 */
@Composable
fun BiliTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    showDivider: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.topBarHeight)
                .padding(horizontal = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconActionButton(
                    icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "返回",
                    onClick = onBack,
                )
            } else {
                Spacer(modifier = Modifier.width(Space.md))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = extra.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                content = actions,
            )
            Spacer(modifier = Modifier.width(Space.xs))
        }
        if (showDivider) {
            HairlineDivider()
        }
    }
}

/** 页面大标题：24sp 大标题 + 可选副标题 + 右侧操作。 */
@Composable
fun LargeTitleHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                    modifier = Modifier.padding(top = Space.xs),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            content = actions,
        )
    }
}

/** 分组标题：caption 风格次级文字 + 可选右侧文字操作。 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
            style = MaterialTheme.typography.labelMedium,
            color = extra.textSecondary,
        )
        val action = onAction
        if (actionLabel != null && action != null) {
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable { action() }
                    .padding(horizontal = Space.xs),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** 变曲率圆角分组表面（卡片）；不嵌套卡片、不使用阴影。 */
@Composable
fun GroupedSurface(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(0.dp),
    showBorder: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val shape = VariableCornerShape(Radius.xl)
    val base = Modifier
        .fillMaxWidth()
        .clip(shape)
        .background(MaterialTheme.colorScheme.surface)
    val withBorder = if (showBorder) {
        base.border(1.dp, extra.hairline, shape)
    } else {
        base
    }
    Column(
        modifier = modifier.then(withBorder).padding(padding),
        content = content,
    )
}

/** 分组内发丝分隔线，默认左侧缩进与文字对齐。 */
@Composable
fun GroupedDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = 16.dp,
) {
    HairlineDivider(modifier = modifier.padding(start = startInset))
}

/**
 * 分组列表行：左侧图标 + 标题/副标题 + 右侧文字/图标或自定义尾部。
 * 整行可点，最小高度随窗口大小类放大。
 */
@Composable
fun GroupedRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leadingIcon: ImageVector? = null,
    trailingText: String? = null,
    trailingIcon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    showDivider: Boolean = false,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val titleColor = when {
        !enabled -> extra.textTertiary
        destructive -> extra.danger
        else -> extra.textPrimary
    }
    val rowClick = onClick
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.listRowMinHeight)
                .then(
                    if (rowClick != null) {
                        Modifier.clickable(enabled = enabled) { rowClick() }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = adaptive.cardPadding, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = if (destructive) extra.danger else extra.textSecondary,
                    modifier = Modifier.size(adaptive.icon),
                )
                Spacer(Modifier.width(Space.md))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = titleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        modifier = Modifier.padding(top = 2.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(Space.md))
                trailing()
            } else {
                if (!trailingText.isNullOrBlank()) {
                    Spacer(Modifier.width(Space.md))
                    Text(
                        text = trailingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (trailingIcon != null) {
                    Spacer(Modifier.width(Space.xs))
                    Icon(
                        imageVector = trailingIcon,
                        contentDescription = null,
                        tint = extra.textTertiary,
                        modifier = Modifier.size(adaptive.icon),
                    )
                }
            }
        }
        if (showDivider) {
            val inset = if (leadingIcon != null) {
                adaptive.cardPadding + adaptive.icon + Space.md
            } else {
                adaptive.cardPadding
            }
            GroupedDivider(startInset = inset)
        }
    }
}

/** 主按钮：科技蓝填充、变曲率圆角、全宽（可关闭），加载时显示进度且禁用重复点击。 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    leadingIcon: ImageVector? = null,
    fillWidth: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val scheme = MaterialTheme.colorScheme
    val interactive = enabled && !loading
    val bg = if (interactive) scheme.primary else extra.surfacePressed
    val fg = if (interactive) extra.onAccent else extra.textTertiary
    val shape = VariableCornerShape(Radius.md)
    Box(
        modifier = modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = adaptive.buttonMinHeight)
            .clip(shape)
            .background(bg)
            .clickable(enabled = interactive) { onClick() }
            .padding(horizontal = Space.xl, vertical = Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = fg,
                )
                Spacer(Modifier.width(Space.sm))
            } else if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(adaptive.icon),
                )
                Spacer(Modifier.width(Space.sm))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 次按钮：表面色 + 细边框；与主按钮同高同形状。 */
@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    fillWidth: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val interactive = enabled
    val shape = VariableCornerShape(Radius.md)
    val bg = if (interactive) extra.surfaceElevated else extra.surfacePressed
    val fg = if (interactive) extra.textPrimary else extra.textTertiary
    Box(
        modifier = modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = adaptive.buttonMinHeight)
            .clip(shape)
            .background(bg)
            .border(1.dp, extra.hairline, shape)
            .clickable(enabled = interactive) { onClick() }
            .padding(horizontal = Space.xl, vertical = Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(adaptive.icon),
                )
                Spacer(Modifier.width(Space.sm))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 文字操作（次要/强调/危险）。 */
@Composable
fun TextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val extra = LocalBiliMindExtra.current
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = Space.md, vertical = 0.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = when {
                !enabled -> extra.textTertiary
                destructive -> extra.danger
                else -> MaterialTheme.colorScheme.primary
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 图标操作按钮，触达尺寸 ≥48dp。 */
@Composable
fun IconActionButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = LocalBiliMindExtra.current.textPrimary,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    IconButton(
        onClick = onClick,
        modifier = modifier.size(maxOf(adaptive.touchTarget, 48.dp)),
        enabled = enabled,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else extra.textTertiary,
            modifier = Modifier.size(adaptive.icon),
        )
    }
}

/** 分段控件（Apple 式分段）：容器 surfacePressed，选中段表面色 + 细边框。 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val containerShape = VariableCornerShape(Radius.md)
    val segmentShape = VariableCornerShape(Radius.sm)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(extra.surfacePressed)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { index, option ->
            val selected = index == selectedIndex
            val base = Modifier
                .weight(1f)
                .heightIn(min = adaptive.buttonMinHeight - 6.dp)
                .clip(segmentShape)
                .background(if (selected) extra.surfaceElevated else Color.Transparent)
            val withBorder = if (selected) {
                base.border(1.dp, extra.hairline, segmentShape)
            } else {
                base
            }
            Box(
                modifier = withBorder
                    .clickable(enabled = enabled && !selected) { onSelect(index) }
                    .padding(horizontal = Space.sm, vertical = Space.xs),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option,
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        selected -> extra.textPrimary
                        enabled -> extra.textSecondary
                        else -> extra.textTertiary
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 通用输入框：变曲率圆角、细边框、无填充噪声；支持多行、前后图标。 */
@Composable
fun BiliTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = false,
    maxLines: Int = 4,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val leading = leadingIcon
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else maxLines,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = extra.textPrimary),
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = extra.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = if (leading != null) {
            {
                Icon(
                    imageVector = leading,
                    contentDescription = null,
                    tint = extra.textSecondary,
                    modifier = Modifier.size(adaptive.icon),
                )
            }
        } else {
            null
        },
        trailingIcon = trailing,
        shape = VariableCornerShape(Radius.md),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = extra.surfaceElevated,
            unfocusedContainerColor = extra.surfaceElevated,
            disabledContainerColor = extra.surfacePressed,
            focusedIndicatorColor = MaterialTheme.colorScheme.primary,
            unfocusedIndicatorColor = extra.hairline,
            disabledIndicatorColor = extra.hairline,
            focusedTextColor = extra.textPrimary,
            unfocusedTextColor = extra.textPrimary,
            cursorColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/** 线性进度条（上传/下载/转写）。fraction 自动裁剪到 0..1。 */
@Composable
fun LinearProgress(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val fraction = progress.coerceIn(0f, 1f)
    val shape = VariableCornerShape(2.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(shape)
            .background(extra.surfacePressed),
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

/** 不确定进度环（加载）。 */
@Composable
fun LoadingIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    CircularProgressIndicator(
        modifier = modifier.size(size),
        strokeWidth = 2.5.dp,
        color = color,
    )
}

/** 居中加载状态：进度环 + 可选文字。 */
@Composable
fun LoadingState(
    modifier: Modifier = Modifier,
    label: String? = null,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Space.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        LoadingIndicator()
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 小徽章（状态/来源标记），8dp 圆角。 */
@Composable
fun Badge(
    text: String,
    modifier: Modifier = Modifier,
    tone: PillTone = PillTone.NEUTRAL,
) {
    val extra = LocalBiliMindExtra.current
    val scheme = MaterialTheme.colorScheme
    val container: Color
    val content: Color
    when (tone) {
        PillTone.NEUTRAL -> {
            container = extra.surfacePressed
            content = extra.textSecondary
        }
        PillTone.ACCENT -> {
            container = scheme.primaryContainer
            content = scheme.primary
        }
        PillTone.SUCCESS -> {
            container = extra.successContainer
            content = extra.success
        }
        PillTone.WARNING -> {
            container = extra.warningContainer
            content = extra.warning
        }
        PillTone.DANGER -> {
            container = extra.dangerContainer
            content = extra.danger
        }
    }
    Box(
        modifier = modifier
            .clip(VariableCornerShape(Radius.sm))
            .background(container)
            .padding(horizontal = Space.sm, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 统一确认弹窗：变曲率 24dp 圆角、左取消右确认；危险操作确认按钮为红色。 */
@Composable
fun BiliAlertDialog(
    title: String,
    message: String?,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String = "取消",
    destructive: Boolean = false,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.xxl))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(Space.xl),
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                if (!message.isNullOrBlank()) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = adaptive.buttonMinHeight)
                            .clip(VariableCornerShape(Radius.md))
                            .background(extra.surfaceMuted)
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = Space.md, vertical = Space.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = dismissLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textPrimary,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = adaptive.buttonMinHeight)
                            .clip(VariableCornerShape(Radius.md))
                            .background(if (destructive) extra.danger else MaterialTheme.colorScheme.primary)
                            .clickable(onClick = onConfirm)
                            .padding(horizontal = Space.md, vertical = Space.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = confirmLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.onAccent,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 页面内容容器：按窗口大小类加左右留白并把内容限宽居中。
 * 新页面统一用它包裹可滚动内容；大屏不拉通整行。
 */
@Composable
fun PageContent(
    modifier: Modifier = Modifier,
    maxWidth: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = adaptive.screenGutter),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = maxWidth ?: adaptive.contentMaxWidth)
                .fillMaxWidth(),
            content = content,
        )
    }
}
