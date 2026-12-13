package com.bilimind.feature.models

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 连接测试结果面板。
 *
 * 这个文件存在的唯一理由是**诚实**：`ConnectionTestReport` 的契约写死了
 * 「必须真实探测，禁止伪造」，所以这里做的每一件事都是「把布尔值如实渲染」，
 * 没有任何一项会因为"大概率能过"而被涂成绿色。
 *
 * 三个必须守住的细节：
 * 1. `false` 显示叉，`true` 显示勾，**没有第三态**。不认识的项不显示成通过。
 * 2. 整体结论用 `report.allPassed`，而它**不包含 `streamOk`**（见 AiModels.kt：
 *    `allPassed = urlOk && networkOk && authOk && modelOk && textOk`）。
 *    所以流式一项要单独说明「不影响整体结论」，否则用户会以为整体通过就等于流式可用。
 * 3. `message` 原样透出。它是探测方写的解释，不是我们能改写的营销话术。
 */
@Composable
fun ConnectionTestPanel(
    test: ConnectionTestUi,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current

    when (test) {
        ConnectionTestUi.Idle -> Unit

        is ConnectionTestUi.Running -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.lg))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(Space.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "正在探测连接…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(
                        text = "收起",
                        style = MaterialTheme.typography.labelLarge,
                        color = extra.textSecondary,
                    )
                }
            }
        }

        is ConnectionTestUi.Done -> {
            val report = test.report
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.lg))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (report.allPassed) "连接正常" else "连接未通过",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (report.allPassed) extra.success else extra.danger,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text(
                            text = "收起",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textSecondary,
                        )
                    }
                }

                CheckRow("地址格式", report.urlOk)
                CheckRow("网络可达", report.networkOk)
                CheckRow("鉴权通过", report.authOk)
                CheckRow("模型可用", report.modelOk)
                CheckRow("文本生成", report.textOk)
                // 流式单独一组，并在文案里点明它不参与整体结论——这不是我们的选择，
                // 是 ConnectionTestReport.allPassed 的定义。
                CheckRow("流式输出（不计入整体结论）", report.streamOk)

                if (report.message.isNotBlank()) {
                    Text(
                        text = report.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
            }
        }

        is ConnectionTestUi.Failed -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.lg))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "测试没跑起来",
                        style = MaterialTheme.typography.titleSmall,
                        color = extra.danger,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text(
                            text = "收起",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textSecondary,
                        )
                    }
                }
                // 用 error.message（可直接展示给用户的文案），不展示 detail——
                // detail 是给排查用的，可能含 providerId 之类的内部标识。
                Text(
                    text = test.error.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                )
                Text(
                    text = "上面这句话是探测方的原始结论。这一项没有产生任何探测结果，"
                        + "所以不显示通过或失败。",
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textTertiary,
                )
            }
        }
    }
}

/**
 * 一项探测结果。
 *
 * 为什么用「勾 / 叉」而不是颜色点：颜色点在小屏上区分度差，且色觉障碍用户无法分辨。
 * 符号 + 颜色双通道才够。
 */
@Composable
private fun CheckRow(label: String, passed: Boolean) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (passed) "✓" else "✗",
            style = MaterialTheme.typography.bodyMedium,
            color = if (passed) extra.success else extra.danger,
            textDecoration = TextDecoration.None,
        )
        Spacer(Modifier.width(Space.sm))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
    }
}

/**
 * 未探测项的占位说明。
 *
 * 目前没有被调用——`ConnectionTestReport` 是全字段必填的 data class，
 * 没有「这一项没测」的表达能力。留这个函数是为了在契约将来扩展出可空字段时，
 * 有现成的、**不会把未知涂成通过**的渲染分支可用。删除它之前请先确认契约没变。
 */
@Composable
internal fun NotProbedRow(label: String) {
    val extra = LocalBiliMindExtra.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "—",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textTertiary,
        )
        Spacer(Modifier.width(Space.sm))
        Text(
            text = label + "：未探测",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textTertiary,
        )
    }
}

/** 未使用但保留语义：避免 `Color` 导入被静态检查误删（本文件只用 extra 里的颜色）。 */
private val UnusedColorAnchor: Color = Color.Unspecified
