package com.bilimind.core.ui.component

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bilimind.core.common.error.AppError
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.Layout
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.ReaderTokens
import com.bilimind.core.ui.theme.Space

/**
 * 1px 发丝分割线。
 *
 * 为什么：Editorial Minimalism 用细线而不是阴影/大卡片来分层；
 * 所有分隔统一走这里，颜色默认取 `extra.hairline`，避免各处硬编码灰值。
 */
@Composable
fun HairlineDivider(
    modifier: Modifier = Modifier,
    color: Color = LocalBiliMindExtra.current.hairline,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(color),
    )
}

/**
 * 分区小标签（如「最近处理」「章节」）。
 *
 * 为什么：分区标题不应抢主标题的层级，用 12sp、次级文字色 + 略宽字距
 * 做「安静的目录线索」，不依赖全大写（中文不适合大写化）。
 */
@Composable
fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        modifier = modifier.semantics { heading() },
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.4.sp),
        color = LocalBiliMindExtra.current.textSecondary,
    )
}

/** 状态标签语义。映射到容器色 + 语义文字色，强调色仅用于当前选中/主操作。 */
enum class PillTone { NEUTRAL, ACCENT, SUCCESS, WARNING, DANGER }

/**
 * 圆角状态小标签。
 *
 * 为什么：状态信息要能一眼扫到，但不能用大色块抢阅读；胶囊形 + 低饱和容器底色
 * 是「标记」而非「按钮」，不承载点击。padding 8/3dp、labelMedium 保持小体量。
 */
@Composable
fun StatusPill(
    text: String,
    tone: PillTone,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val scheme = MaterialTheme.colorScheme
    val container: Color
    val contentColor: Color
    when (tone) {
        PillTone.NEUTRAL -> {
            container = scheme.surfaceVariant
            contentColor = extra.textSecondary
        }
        PillTone.ACCENT -> {
            container = scheme.primaryContainer
            contentColor = scheme.primary
        }
        PillTone.SUCCESS -> {
            container = extra.successContainer
            contentColor = extra.success
        }
        PillTone.WARNING -> {
            container = extra.warningContainer
            contentColor = extra.warning
        }
        PillTone.DANGER -> {
            container = extra.dangerContainer
            contentColor = extra.danger
        }
    }
    Box(
        modifier = modifier.background(container, VariableCornerShape(Radius.pill))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 可读错误提示块。
 *
 * 为什么：错误文案要「说人话」且可恢复；容器底色 + 语义文字色比红字裸奔更易被识别。
 * 只展示 `error.message`，**绝不展示 `error.detail`**（detail 面向排查日志，可能含技术细节）。
 * 重试按钮仅当 `onRetry != null` 且 `error.retryable` 才出现，避免给不可重试错误虚假希望。
 */
@Composable
fun ErrorCallout(
    error: AppError,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(extra.dangerContainer, VariableCornerShape(Radius.md))
            .padding(start = Space.md, end = Space.sm, top = Space.sm, bottom = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = error.message,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = extra.danger,
        )
        if (error.retryable && onRetry != null) {
            TextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = Space.sm, vertical = 0.dp),
            ) {
                Text(
                    text = "重试",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.danger,
                )
            }
        }
    }
}

/**
 * 克制的空态：无插画、一句话标题 + 可选说明 + 可选操作。
 *
 * 为什么：空态是「提示下一步」而不是「装饰页面」；居中留白即可，
 * 用真实文案（如「还没有处理记录」）代替通用插画，减少包体也避免视觉噪音。
 */
@Composable
fun EmptyState(
    title: String,
    body: String?,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = adaptive.screenGutter, vertical = Space.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = extra.textPrimary,
            textAlign = TextAlign.Center,
        )
        if (!body.isNullOrBlank()) {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

/**
 * 当前屏幕宽度是否达到平板/展开断点。
 *
 * 为什么：用 `LocalConfiguration.screenWidthDp`（无需引入 material3-window-size-class 依赖），
 * 宽度 ≥ 840dp 时切换平板留白/双栏；返回 Boolean 便于调用方直接 if 分支。
 */
@Composable
fun rememberIsExpandedLayout(): Boolean {
    val configuration = LocalConfiguration.current
    return configuration.screenWidthDp >= Layout.expandedBreakpointDp
}

/**
 * 阅读型内容列：手机左右留白 20dp、平板自动切 32dp，正文宽度上限 680dp 居中。
 *
 * 为什么：长文横跨整个平板/折叠屏会破坏可读性（行太长眼睛换行困难），
 * 所以外层 `fillMaxWidth().padding(horizontal = gutter)` 负责留白，
 * 内部 `widthIn(max = maxWidth).fillMaxWidth().align(Alignment.TopCenter)` 负责限宽居中；
 * 调用方无需自己判断平板留白。注意：外层 padding 在限宽之前，保证窄屏两侧始终有留白。
 *
 * @param modifier 调用方附加修饰符（作用于最外层 Box）
 * @param maxWidth 内容列最大宽度，默认 [Layout.maxContentWidth]（680dp）
 * @param horizontalGutter 手机端左右留白，默认 [Layout.phoneGutter]（20dp）；
 *   展开布局（宽度 ≥ 840dp）时自动改用 [Layout.tabletGutter]（32dp）
 * @param content 列内内容
 */
@Composable
fun ReadingColumn(
    modifier: Modifier = Modifier,
    maxWidth: Dp = Layout.maxContentWidth,
    horizontalGutter: Dp = Layout.phoneGutter,
    content: @Composable ColumnScope.() -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    val gutter = if (horizontalGutter == Layout.phoneGutter) adaptive.screenGutter else horizontalGutter
    val effectiveMaxWidth = if (maxWidth == Layout.maxContentWidth) adaptive.contentMaxWidth else maxWidth
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = gutter),
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = effectiveMaxWidth)
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            content = content,
        )
    }
}

/**
 * 阅读/资料库共用搜索框。
 *
 * 为什么：搜索条采用 Apple 搜索栏式的填充底（surfaceMuted，无描边、变曲率圆角 Radius.md），
 * 清空按钮只在有内容且提供了 onClear 时出现，
 * 避免空框时出现无意义的「×」。图标只用 material-icons 里确定存在的 Outlined.Search / Close。
 */
@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    val clearAction = onClear
    val trailing: (@Composable () -> Unit)? = if (value.isNotEmpty() && clearAction != null) {
        {
            IconButton(onClick = clearAction) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "清空搜索",
                    tint = extra.textSecondary,
                    modifier = Modifier.size(IconSize.md),
                )
            }
        }
    } else {
        null
    }
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = extra.textPrimary),
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = extra.textSecondary,
                modifier = Modifier.size(LocalAdaptiveSizes.current.icon),
            )
        },
        trailingIcon = trailing,
        shape = VariableCornerShape(Radius.md),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = extra.surfaceMuted,
            unfocusedContainerColor = extra.surfaceMuted,
            disabledContainerColor = extra.surfaceMuted,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            focusedTextColor = extra.textPrimary,
            unfocusedTextColor = extra.textPrimary,
            cursorColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/**
 * 轻量顶栏：Apple 导航栏式的居中标题 + 左侧返回 + 右侧操作（可选副标题）。
 *
 * 为什么：阅读页/总结页/对话页需要一致的顶栏高度（约 56dp）与发丝底边，
 * 避免用大色块或阴影与内容抢注意力；标题单行省略保证长视频标题不把顶栏撑高。
 * 背景用 `background`（纸色/纯黑）与页面融合，底部细线由 [showDivider] 控制。
 *
 * @param title 标题，单行省略
 * @param modifier 作用于最外层 Column
 * @param onBack 返回回调；非空时在左侧显示返回按钮
 * @param subtitle 可选副标题（如 UP 主 · 时长），单行省略
 * @param showDivider 是否在底部显示 [HairlineDivider]，默认 true
 * @param actions 右侧操作区（IconButton 等），置于 `RowScope` 内
 */
@Composable
fun TopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    showDivider: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.topBarHeight),
        ) {
            Row(
                modifier = Modifier.matchParentSize().padding(horizontal = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack, modifier = Modifier.size(adaptive.touchTarget)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "返回",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(adaptive.icon),
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = adaptive.touchTarget + Space.md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = title,
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (showDivider) {
            HairlineDivider()
        }
    }
}

/**
 * 阅读正文段落：按 ReaderTokens 排版，支持关键词高亮（全部不区分大小写匹配）。
 *
 * 为什么：阅读页要「文章感」——不加气泡、不套卡片，靠行高与段距分隔；
 * 高亮用半透明主色底 + 主文字色（不用纯色块盖住文字），保证高亮处仍可读。
 * 高亮匹配用 `indexOf(ignoreCase = true)` 逐次推进，命中**所有**匹配位置且不会因大小写
 * 转换改变长度而错位。`SelectionContainer` 由调用方包裹（本组件只负责排版与高亮）。
 *
 * @param text 段落正文
 * @param modifier 作用于 Text
 * @param highlight 高亮关键词；为空/全空白时不高亮
 * @param fontSize 字号，默认 [ReaderTokens.bodySize]（17sp）
 * @param lineHeight 行高，默认 [ReaderTokens.bodyLineHeight]（28sp）
 * @param highlightColor 高亮底色，默认主色 18% 透明度
 */
@Composable
fun ReaderParagraph(
    text: String,
    modifier: Modifier = Modifier,
    highlight: String? = null,
    fontSize: TextUnit = ReaderTokens.bodySize,
    lineHeight: TextUnit = ReaderTokens.bodyLineHeight,
    highlightColor: Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
) {
    val extra = LocalBiliMindExtra.current
    val textColor = extra.textPrimary
    val annotated = remember(text, highlight, highlightColor, textColor) {
        buildAnnotatedString {
            val keyword = highlight
            if (keyword.isNullOrBlank()) {
                append(text)
                return@buildAnnotatedString
            }
            // 逐次查找不区分大小写的全部匹配，避免 lower() 引起下标错位。
            var from = 0
            while (from <= text.length) {
                val found = text.indexOf(keyword, startIndex = from, ignoreCase = true)
                if (found < 0) break
                if (found > from) {
                    append(text.substring(from, found))
                }
                withStyle(SpanStyle(background = highlightColor, color = textColor)) {
                    append(text.substring(found, found + keyword.length))
                }
                from = found + keyword.length
            }
            if (from < text.length) {
                append(text.substring(from))
            }
        }
    }
    Text(
        text = annotated,
        modifier = modifier,
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = fontSize,
            lineHeight = lineHeight,
        ),
        color = textColor,
    )
}
