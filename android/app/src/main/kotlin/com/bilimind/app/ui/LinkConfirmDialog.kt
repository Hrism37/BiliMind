package com.bilimind.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape

/**
 * 链接确认弹窗（剪贴板与磁贴悬浮窗共用）。
 *
 * 版式固定为：标题 / 链接预览 / 左「否」右「是」两个等宽按钮 / 底下一行小字「仅转文本」。
 * 采用 iPhone 提醒框式的居中短文案与 340dp 最大宽度，横屏/平板上不会拉成一整条。
 */
@Composable
fun LinkConfirmDialog(
    title: String,
    url: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = "是",
    dismissLabel: String = "否",
    message: String? = null,
    textOnlyLabel: String? = "仅转文本",
    onTextOnly: (() -> Unit)? = null,
    busy: Boolean = false,
    errorMessage: String? = null,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 340.dp)
                    .fillMaxWidth(),
                shape = VariableCornerShape(Radius.xxl),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.xl, vertical = Space.xl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    if (!message.isNullOrBlank()) {
                        Text(
                            text = message,
                            modifier = Modifier.padding(top = Space.sm),
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Space.md),
                        shape = VariableCornerShape(Radius.md),
                        color = extra.surfaceMuted,
                    ) {
                        Text(
                            text = url,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Space.md, vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textPrimary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!errorMessage.isNullOrBlank()) {
                        Text(
                            text = errorMessage,
                            modifier = Modifier.padding(top = Space.sm),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Space.lg),
                        horizontalArrangement = Arrangement.spacedBy(Space.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onDismiss,
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .height(adaptive.buttonMinHeight),
                            shape = VariableCornerShape(Radius.md),
                            contentPadding = PaddingValues(0.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = extra.surfaceMuted,
                                contentColor = extra.textPrimary,
                            ),
                        ) {
                            Text(
                                text = dismissLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Button(
                            onClick = onConfirm,
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .height(adaptive.buttonMinHeight),
                            shape = VariableCornerShape(Radius.md),
                            contentPadding = PaddingValues(0.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text(
                                text = if (busy) "处理中…" else confirmLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    if (textOnlyLabel != null) {
                        TextButton(
                            onClick = { onTextOnly?.invoke() },
                            enabled = !busy && onTextOnly != null,
                            modifier = Modifier
                                .padding(top = Space.sm)
                                .heightIn(min = 40.dp),
                            contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.xs),
                        ) {
                            Text(
                                text = textOnlyLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (busy) extra.textTertiary else MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}
