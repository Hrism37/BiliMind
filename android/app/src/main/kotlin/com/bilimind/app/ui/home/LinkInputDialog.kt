package com.bilimind.app.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space

/**
 * 对话式链接输入。
 *
 * 为什么用 AlertDialog 而不是 BottomSheet：
 * 1. 这个应用的主入口只有一个动作，弹窗足够，不需要一个常驻面板；
 * 2. AlertDialog 自带焦点管理与软键盘避让，BottomSheet 需要自己处理
 *    输入法弹出时的高度变化，容易在小屏上把按钮顶出可视区。
 *
 * 校验放在**本地先判**，不发请求：用户粘贴了一个明显不是链接的文本时，
 * 立刻告诉他而不是等他点「吸附」再看联网失败——后者会把本地校验错误伪装成网络问题。
 */
@Composable
fun LinkInputDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit = {},
) {
    val extra = LocalBiliMindExtra.current
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }

    val trimmed = text.trim()
    val canSubmit = trimmed.isNotEmpty() && !submitting

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = {
            Text(
                text = "吸附一个视频",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                Text(
                    text = "支持 b23.tv 短链、BV 号、完整视频链接。也可以直接粘贴分享文案，会自动提取。",
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        // 用户一开始修改就把上一次的错误清掉，避免"改了还显示旧错误"
                        if (error != null) error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("https://www.bilibili.com/video/BV...") },
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    isError = error != null,
                    // 用 if 表达式而不是 error?.let { ... }：后者的 lambda 推断不出
                    // @Composable 标注，会把 Text 当成普通函数调用而编译失败。
                    supportingText = if (error != null) {
                        {
                            Text(
                                text = error.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else {
                        null
                    },
                    enabled = !submitting,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit,
                onClick = {
                    val validation = validateLinkInput(trimmed)
                    if (validation == null) {
                        submitting = true
                        error = null
                        // 真正的解析在后续版本由 :data:parser 完成；
                        // 这里只把用户输入交出去，不在 UI 层伪造"解析中"的假进度。
                        onSubmit(trimmed)
                        submitting = false
                        onDismiss()
                    } else {
                        error = validation
                    }
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (submitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.5.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(Space.sm))
                    }
                    Text("吸附")
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 本地校验。返回 null 表示通过，否则返回给用户看的原因。
 *
 * 刻意宽松：只拦"明显不是链接"的输入（空、纯空格、明显的中文句子）。
 * 严格的 BV 号格式校验交给解析层——因为 b23.tv 短链、AV 号、
 * 带参数的链接都在真实使用中出现过，这里拦太严会误伤。
 */
internal fun validateLinkInput(raw: String): String? {
    if (raw.isEmpty()) return "请输入视频链接或 BV 号"
    if (raw.length < 2) return "输入太短，请检查是否完整粘贴"
    // BV 号 / av 号 / 任何 http(s) 链接 / b23.tv 短链都放行
    val lower = raw.lowercase()
    val looksLikeLink = lower.startsWith("http://") ||
        lower.startsWith("https://") ||
        lower.startsWith("b23.tv/") ||
        lower.startsWith("bv") ||
        lower.startsWith("av") && lower.getOrNull(2)?.isDigit() == true
    // 分享文案里可能带链接，只要整体包含 BV 号或域名也放行
    val containsLink = lower.contains("bilibili.com") ||
        lower.contains("b23.tv") ||
        Regex("[Bb][Vv][0-9A-Za-z]{10}").containsMatchIn(raw)
    return if (looksLikeLink || containsLink) null else "没有识别到视频链接或 BV 号"
}
