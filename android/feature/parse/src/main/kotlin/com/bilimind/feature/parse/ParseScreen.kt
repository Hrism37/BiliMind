package com.bilimind.feature.parse

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 解析页的订阅入口：只负责把 [ParseViewModel] 的 StateFlow 接到 UI。
 *
 * 为什么把 route 与 screen 分开：
 * screen 拿纯数据 + 回调，可以在预览和后续的 UI 测试里直接喂各种状态，
 * 不需要构造 ViewModel 和处理协程调度。
 */
@Composable
fun ParseRoute(
    viewModel: ParseViewModel,
    onStartTranscribe: (VideoInfo, List<Long>) -> Unit,
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ParseScreen(
        state = state,
        onRetry = viewModel::retry,
        onTogglePart = viewModel::togglePart,
        onStartTranscribe = {
            // 直接从 ViewModel 取当次状态，而不是捕获组合期的 `state`：
            // 后者是上一次组合的快照，快速点两下时可能把旧的分 P 选择传出去。
            val current = viewModel.uiState.value
            val ids = viewModel.selectedPartIds()
            if (current is ParseUiState.Done && ids.isNotEmpty()) {
                onStartTranscribe(current.video, ids)
            }
        },
        onBack = onBack,
    )
}

/** 解析页。按 [ParseUiState] 的互斥分支渲染，任何时刻只可能是其中一种。 */
@Composable
fun ParseScreen(
    state: ParseUiState,
    onRetry: () -> Unit,
    onTogglePart: (Int) -> Unit,
    onStartTranscribe: () -> Unit,
    onBack: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 自绘顶栏而不用 TopAppBar：这里只要一个返回和一行标题，
        // 用 TopAppBar 会引入 Experimental 注解并多出多余的层级。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.lg, vertical = Space.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
                Text("返回")
            }
            Spacer(Modifier.width(Space.xs))
            Text(
                text = "解析视频",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
        }

        // 用 Box 包一层并给 weight(1f)：下面的分支都以 fillMaxSize 铺满自己，
        // 直接放在 Column 里会按「整屏高度」测量，把内容挤出底边。
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when (state) {
                ParseUiState.Idle -> IdleContent()
                is ParseUiState.Resolving -> ProgressContent(
                    currentStep = 0,
                    detail = "正在识别链接…",
                    video = null,
                )
                is ParseUiState.FetchingMeta -> ProgressContent(
                    currentStep = 1,
                    detail = "正在获取视频信息…",
                    video = state.video,
                )
                is ParseUiState.FetchingSubtitle -> ProgressContent(
                    currentStep = 2,
                    detail = "正在检查字幕…",
                    video = state.video,
                )
                is ParseUiState.Done -> DoneContent(
                    state = state,
                    onTogglePart = onTogglePart,
                    onStartTranscribe = onStartTranscribe,
                )
                is ParseUiState.Failed -> FailedContent(error = state.error, onRetry = onRetry)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Idle
// ---------------------------------------------------------------------------

@Composable
private fun IdleContent() {
    val extra = LocalBiliMindExtra.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.sm),
            modifier = Modifier.padding(horizontal = Space.xl),
        ) {
            Text(
                text = "还没有要解析的链接",
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
            )
            Text(
                text = "回到首页粘贴一个 B站链接，就会从这里开始。",
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 进行中
// ---------------------------------------------------------------------------

/**
 * 进度条 + 步骤列表。四步固定，用 [currentStep] 标出当前步。
 *
 * 为什么不用一个转圈就把用户打发了：解析要跑三步网络请求，
 * 快的时候 200ms、慢的时候十几秒，不告诉用户在等什么，用户会以为卡死了。
 */
@Composable
private fun ProgressContent(
    currentStep: Int,
    detail: String,
    video: VideoInfo?,
) {
    val extra = LocalBiliMindExtra.current
    val steps = listOf("识别链接", "获取视频信息", "检查字幕", "完成")
    // 每一步占四分之一；当前步只算「走到这一步」，所以分母固定为步数。
    val fraction = ((currentStep + 1).toFloat() / steps.size.toFloat()).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.lg),
    ) {
        Spacer(Modifier.height(Space.md))

        if (video != null) {
            // 元数据一拿到就先显示标题：用户能确认「吸对了」，等待才不焦虑。
            Text(
                text = video.title,
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(Radius.pill)),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            steps.forEachIndexed { index, label ->
                val done = index < currentStep
                val current = index == currentStep
                val color = when {
                    current -> MaterialTheme.colorScheme.primary
                    done -> extra.success
                    else -> extra.textTertiary
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 用字符标记而不是图标：三种状态一眼可分，且不依赖图标库。
                    Text(
                        text = when {
                            done -> "✓"
                            current -> "•"
                            else -> "○"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = color,
                        modifier = Modifier.width(Space.lg),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Done
// ---------------------------------------------------------------------------

@Composable
private fun DoneContent(
    state: ParseUiState.Done,
    onTogglePart: (Int) -> Unit,
    onStartTranscribe: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val video = state.video

    Column(modifier = Modifier.fillMaxSize()) {
        // 视频信息卡与分 P 列表一起滚动：小屏上一个长分 P 列表会把按钮顶出屏幕，
        // 所以按钮固定在底部，列表单独滚动。
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(
                start = Space.xl,
                end = Space.xl,
                bottom = Space.lg,
            ),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            item { VideoHeader(video) }

            if (state.subtitleMissing) {
                item {
                    // 没有字幕不是失败：说明清楚「会自动换路」比报警更有用。
                    NoticeRow(
                        text = "该视频没有字幕，将走音频转写。",
                        color = extra.warning,
                    )
                }
            }

            if (state.saveFailed) {
                item {
                    NoticeRow(
                        text = "解析成功，但保存到本地失败。不影响本次转写。",
                        color = extra.warning,
                    )
                }
            }

            if (video.parts.size > 1) {
                item {
                    Text(
                        text = "选择要转写的分 P",
                        style = MaterialTheme.typography.titleSmall,
                        color = extra.textPrimary,
                    )
                }
                itemsIndexed(
                    items = video.parts,
                    key = { _, part -> part.cid },
                ) { index, part ->
                    PartRow(
                        part = part,
                        checked = part.cid in state.selectedCids,
                        onToggle = { onTogglePart(index) },
                    )
                }
            }
        }

        HorizontalDivider(color = extra.hairline)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl, vertical = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            Button(
                onClick = onStartTranscribe,
                enabled = state.selectedCids.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(Radius.lg),
            ) {
                Text("开始转写")
            }
            Text(
                text = if (state.selectedCids.isEmpty()) {
                    "至少选择一个分 P 才能开始。"
                } else {
                    "已选 ${state.selectedCids.size} / ${video.parts.size} 个分 P"
                },
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun VideoHeader(video: VideoInfo) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        Box(
            modifier = Modifier
                .width(120.dp)
                .height(68.dp)
                .clip(RoundedCornerShape(Radius.md))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            val cover = video.coverUrl
            if (!cover.isNullOrBlank()) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${video.ownerName} · ${formatDuration(video.durationMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (video.sourceNote.isNotBlank()) {
                // 数据来源必须可见：用户有权知道这份元数据是从哪来的。
                Text(
                    text = video.sourceNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PartRow(
    part: VideoPart,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .background(MaterialTheme.colorScheme.surface)
            // 整行可点，不必精确点中小方块——手机上拇指命中率更重要。
            .clickable(onClick = onToggle)
            .padding(end = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "P${part.page} ${part.title}",
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = formatDuration(part.durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        }
    }
}

@Composable
private fun NoticeRow(text: String, color: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
    )
}

// ---------------------------------------------------------------------------
// Failed
// ---------------------------------------------------------------------------

/**
 * 失败态。每个 [ErrorCode] 给不同文案与不同出路，
 * 因为它们的处理方式本来就不同——统一说「解析失败，请重试」等于什么也没说。
 */
@Composable
private fun FailedContent(error: AppError, onRetry: () -> Unit) {
    val extra = LocalBiliMindExtra.current
    val guide = errorGuidance(error.code)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        Spacer(Modifier.height(Space.xl))

        Text(
            text = guide.title,
            style = MaterialTheme.typography.titleMedium,
            color = extra.textPrimary,
        )
        Text(
            text = guide.body,
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textSecondary,
        )

        // error.message 是上层给的用户可见短句，和本地 guide 可能不同（例如来自解析层），
        // 两者都展示：guide 说怎么办，message 说具体发生了什么。
        if (error.message.isNotBlank() && error.message != guide.title) {
            Text(
                text = error.message,
                style = MaterialTheme.typography.bodySmall,
                color = extra.textTertiary,
            )
        }

        // 只有「再试一次有意义」的错误才给重试按钮：
        // 对「视频不存在或已删除」给重试按钮，用户点几次都是同一个结果，只会更困惑。
        // 文案按原因区分——网络问题叫「重试」，链接写错叫「重新解析」，动词对上用户的动作。
        if (error.retryable || guide.alwaysRetry) {
            Button(
                onClick = onRetry,
                shape = RoundedCornerShape(Radius.lg),
            ) {
                Text(if (error.retryable) "重试" else "重新解析")
            }
        }
    }
}

/** 一个错误码对应的引导文案 + 是否需要重试按钮。 */
private data class ErrorGuidance(
    val title: String,
    val body: String,
    /** true 表示无论 retryable 如何都显示重试（例如让用户改完输入再试）。 */
    val alwaysRetry: Boolean,
)

private fun errorGuidance(code: ErrorCode): ErrorGuidance = when (code) {
    ErrorCode.INVALID_URL -> ErrorGuidance(
        title = "链接格式不对",
        body = "请粘贴完整的视频链接、BV 号，或直接粘贴分享文案。",
        alwaysRetry = true,
    )
    ErrorCode.SHORT_URL_FAILED -> ErrorGuidance(
        title = "短链展开失败",
        body = "b23.tv 短链没能打开，可能是链接已失效。试试粘贴完整链接。",
        alwaysRetry = true,
    )
    ErrorCode.VIDEO_NOT_FOUND -> ErrorGuidance(
        title = "视频不存在或已删除",
        body = "确认视频还在 B站 上，且链接没有抄错。",
        alwaysRetry = false,
    )
    ErrorCode.NO_PERMISSION -> ErrorGuidance(
        title = "需要登录或有权限限制",
        body = "该视频可能是会员专享或仅粉丝可见。",
        alwaysRetry = false,
    )
    ErrorCode.NO_SUBTITLE -> ErrorGuidance(
        title = "该视频没有字幕，将走音频转写",
        body = "可以继续，转写会使用语音识别，耗时更长。",
        alwaysRetry = false,
    )
    ErrorCode.MULTI_PART_EMPTY -> ErrorGuidance(
        title = "这个视频没有可转写的分 P",
        body = "视频信息不完整，请稍后重试或换一个视频。",
        alwaysRetry = true,
    )
    ErrorCode.NETWORK -> ErrorGuidance(
        title = "网络问题，可重试",
        body = "检查一下网络连接，然后重试。",
        alwaysRetry = true,
    )
    // 当前 `VideoRepositoryImpl.resolve` 是未装配的桩，会返回这个码。
    // 单独成一条：如果落进下面的 else，用户会以为是自己链接写错了而反复试，
    // 实际是组合根还没把 `:data:parser` 接到仓库门面上——重试永远不会成功。
    ErrorCode.PROVIDER_UNSUPPORTED -> ErrorGuidance(
        title = "解析功能尚未装配",
        body = "当前版本的解析通道还没有接上，这不是链接的问题。请等后续版本更新。",
        alwaysRetry = false,
    )
    else -> ErrorGuidance(
        title = "解析没成功",
        body = "可以重试一次；如果一直失败，换一条链接试试。",
        alwaysRetry = true,
    )
}
