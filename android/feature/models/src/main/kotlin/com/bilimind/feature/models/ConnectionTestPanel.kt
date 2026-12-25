package com.bilimind.feature.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.GroupedDivider
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space

/**
 * 连接测试结果面板。
 *
 * 这个文件存在的唯一理由是**诚实**：`ConnectionTestReport` 的契约写死了
 * 「必须真实探测，禁止伪造」，所以这里做的每一件事都是「把布尔值如实渲染」，
 * 没有任何一项会因为"大概率能过"而被涂成绿色。
 *
 * 三个必须守住的细节：
 * 1. `false` 显示「未通过」，`true` 显示「通过」，**没有第三态**。不认识的项不显示成通过。
 *    用 [Badge] 的文字 + 颜色双通道而不是单纯色点。
 * 2. 整体结论用 `report.allPassed`，而它**不包含 `streamOk`**（见 AiModels.kt：
 *    `allPassed = urlOk && networkOk && authOk && modelOk && textOk`）。
 *    所以流式一项要单独说明「不影响整体结论」。
 * 3. `message` 原样透出。它是探测方写的解释，不是我们能改写的营销话术。
 *
 * 视觉：0.3 设计系统的无阴影分组卡片，状态用 [Badge] + 文字颜色。
 *
 * [providerName] 是可选的新增参数（默认 null，保持旧调用兼容）。
 */
@Composable
fun ConnectionTestPanel(
    test: ConnectionTestUi,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    providerName: String? = null,
) {
    val extra = LocalBiliMindExtra.current

    when (test) {
        ConnectionTestUi.Idle -> Unit

        is ConnectionTestUi.Running -> {
            PanelSurface(modifier = modifier) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(text = "探测中", tone = PillTone.ACCENT)
                    Spacer(Modifier.width(Space.sm))
                    Text(
                        text = if (providerName != null) {
                            "正在探测「" + providerName + "」的连接…"
                        } else {
                            "正在探测连接…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    DismissButton(onDismiss)
                }
            }
        }

        is ConnectionTestUi.Done -> {
            val report = test.report
            PanelSurface(modifier = modifier) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(
                        text = if (report.allPassed) "连接正常" else "连接未通过",
                        tone = if (report.allPassed) PillTone.SUCCESS else PillTone.DANGER,
                    )
                    Spacer(Modifier.weight(1f))
                    DismissButton(onDismiss)
                }
                if (providerName != null) {
                    Text(
                        text = "服务商：" + providerName,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                GroupedDivider(startInset = 0.dp)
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
            PanelSurface(modifier = modifier) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(text = "测试没跑起来", tone = PillTone.DANGER)
                    Spacer(Modifier.weight(1f))
                    DismissButton(onDismiss)
                }
                if (providerName != null) {
                    Text(
                        text = "服务商：" + providerName,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                // 用 error.message（可直接展示给用户的文案），不展示 detail——
                // detail 是给排查用的，可能含 providerId 之类的内部标识。
                ErrorCallout(
                    error = test.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** 提示块容器：无阴影分组卡片。 */
@Composable
private fun PanelSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    GroupedSurface(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(adaptive.cardPadding),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
            content = content,
        )
    }
}

/** 面板右上角的「收起」。收起只关面板，不会中断正在进行的探测。 */
@Composable
private fun DismissButton(onDismiss: () -> Unit) {
    TextAction(
        text = "收起",
        onClick = onDismiss,
    )
}

/**
 * 一项探测结果。
 *
 * 为什么右侧用带文字的 [Badge] 而不是颜色点：颜色点在小屏上区分度差，
 * 且色觉障碍用户无法分辨；「通过 / 未通过」文字才是可靠通道，颜色只是辅助。
 */
@Composable
private fun CheckRow(label: String, passed: Boolean) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Badge(
            text = if (passed) "通过" else "未通过",
            tone = if (passed) PillTone.SUCCESS else PillTone.DANGER,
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
