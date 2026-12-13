package com.bilimind.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 链接输入 BottomSheet。
 *
 * 校验在**本地先判**、不发请求：用户粘了一段明显不是链接的文字时立刻告诉他，
 * 而不是等他点「解析」再看联网失败——后者会把本地校验错误伪装成网络问题。
 *
 * 提交时只把原始输入交出去（[onSubmit]），本组件不负责解析、也不显示解析进度：
 * 解析页有自己的状态机。输入层保持薄，两条流程才不会互相纠缠。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkInputSheet(
    onDismiss: () -> Unit,
    onSubmit: (rawInput: String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val clipboard = LocalClipboardManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    val trimmed = text.trim()

    fun submit() {
        val validation = validateLinkInput(text)
        if (validation != null) {
            error = validation
            return
        }
        error = null
        onSubmit(trimmed)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 底部导航栏会盖住最后一行按钮，留出系统手势区的高度。
                .navigationBarsPadding()
                .padding(horizontal = Space.xl)
                .padding(bottom = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            Text(
                text = "吸附一个视频",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
            // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
            Text(
                text = "支持 b23.tv 短链、BV 号、完整视频链接。也可以直接粘贴分享文案，会自动提取。",
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )

            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    // 用户一改字就把上次的错误清掉，避免「改了还显示旧错误」。
                    if (error != null) error = null
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("https://www.bilibili.com/video/BV...") },
                singleLine = false,
                minLines = 2,
                maxLines = 4,
                isError = error != null,
                // 用 if 表达式而不是 error?.let { }：后者的 lambda 推断不出
                // @Composable 标注，编译器会把 Text 当成普通函数调用而报错。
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
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = {
                        // 剪贴板可能为空、也可能读不到。两种情况都静默不动：
                        // 「粘贴失败」不构成需要打断用户的问题——输入框没变化，
                        // 用户自然会手动粘贴。
                        val clip = clipboard.getText()?.text.orEmpty().trim()
                        if (clip.isNotEmpty()) {
                            text = clip
                            error = null
                        }
                    },
                ) {
                    Text("从剪贴板粘贴")
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${trimmed.length} 字符",
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.textTertiary,
                )
            }

            Button(
                onClick = { submit() },
                enabled = trimmed.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(Radius.lg),
            ) {
                // 提交后本 sheet 立即关闭，进度由解析页展示真实步骤，
                // 所以这里不做假的转圈。
                Text("开始解析")
            }

            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("取消")
            }
        }
    }
}
