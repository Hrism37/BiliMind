package com.bilimind.app.tile

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.bilimind.app.BiliMindApplication
import com.bilimind.app.MainActivity
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.ui.theme.BiliMindTheme
import com.bilimind.core.ui.theme.ThemeMode
import com.bilimind.core.ui.theme.VariableCornerShape
import kotlinx.coroutines.launch

/**
 * 磁贴点击后的应用内悬浮窗（透明 Activity 上的居中卡片，不是全屏主界面）。
 *
 * 为什么用 Activity 而不是系统悬浮窗（TYPE_APPLICATION_OVERLAY）：
 * - Android 10+ 只有前台应用 / 默认输入法能读剪贴板，系统悬浮窗读不到；
 * - 透明 Activity 在用户点磁贴后获得焦点，能合法读一次剪贴板，也无需 SYSTEM_ALERT_WINDOW；
 * - 外观是带变曲率圆角的悬浮卡片，颜色跟随系统深浅色（BiliMindTheme(ThemeMode.SYSTEM)）。
 *
 * 流程：获得焦点 → 读一次剪贴板 → 展示「是 / 仅转文本 / 否」。
 * 主操作横排（左「否」右「是」）：「是」走 parse 路由（AI），「否」关闭；
 * 按钮下方小字「仅转文本」先 resolve 得到 bvid/partId 再直接走 prepare 路由（TEXT_ONLY）。
 * 导航由 [TileOverlayBridge] 发出请求，`BiliMindRoot` 收集后执行。
 */
class TileOverlayActivity : ComponentActivity() {

    private var state by mutableStateOf<OverlayState>(OverlayState.Reading)
    private var clipboardRead = false
    private var resolving = false

    private val keyguard: KeyguardManager?
        get() = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 透明主题：窗口本身不配色，由 Compose 卡片跟随系统深浅色。
        window.setBackgroundDrawableResource(android.R.color.transparent)
        setContent {
            BiliMindTheme(mode = ThemeMode.SYSTEM) {
                BackHandler { finish() }
                OverlayContent(
                    state = state,
                    onAiParse = { raw -> navigateAi(raw) },
                    onTextOnly = { raw -> resolveAndPrepare(raw) },
                    onDismiss = { finish() },
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || clipboardRead) return
        if (keyguard?.isKeyguardLocked == true) return // 解锁后窗口重新获得焦点时会再次走到这里
        clipboardRead = true
        val raw = TileClipboard.readNow(this)
        when (val result = TileClipboard.classify(raw)) {
            is TileClipResult.ValidLink -> {
                // 记住这次已从悬浮窗确认过的链接，避免主界面 ON_RESUME 时再弹一遍同样的确认框。
                getSharedPreferences(CLIPBOARD_PROMPT_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(CLIPBOARD_PROMPT_KEY, result.raw)
                    .apply()
                state = OverlayState.Ready(result.raw)
            }
            is TileClipResult.Suspicious -> state = OverlayState.Ready(result.raw)
            TileClipResult.NoLink -> {
                Toast.makeText(this, "剪贴板里没有链接", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun navigateAi(raw: String) {
        TileOverlayBridge.requestParse(raw, ParseMode.AI)
        openMain()
    }

    private fun resolveAndPrepare(raw: String) {
        if (resolving) return
        resolving = true
        state = OverlayState.Resolving(raw)
        val graph = (application as BiliMindApplication).graph
        lifecycleScope.launch {
            when (val result = graph.biliParser.resolve(raw)) {
                is AppResult.Success -> {
                    val video = result.data
                    val part = video.parts.firstOrNull()
                    if (part == null) {
                        resolving = false
                        state = OverlayState.Error(raw, "没有可转写的分 P")
                    } else {
                        TileOverlayBridge.requestPrepare(video.bvid, part.cid, ParseMode.TEXT_ONLY)
                        openMain()
                    }
                }
                is AppResult.Failure -> {
                    resolving = false
                    val message = result.error.message.ifBlank { "解析失败，请重试" }
                    state = OverlayState.Error(raw, message)
                    Toast.makeText(this@TileOverlayActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openMain() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
        finish()
    }

    private companion object {
        const val CLIPBOARD_PROMPT_PREFS = "bilimind_clipboard_prompt"
        const val CLIPBOARD_PROMPT_KEY = "last_prompted"
    }
}

private sealed interface OverlayState {
    data object Reading : OverlayState
    data class Ready(val raw: String) : OverlayState
    data class Resolving(val raw: String) : OverlayState
    data class Error(val raw: String, val message: String) : OverlayState
}

@Composable
private fun OverlayContent(
    state: OverlayState,
    onAiParse: (String) -> Unit,
    onTextOnly: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(interactionSource = dimInteraction, indication = null) { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        val raw = when (state) {
            is OverlayState.Ready -> state.raw
            is OverlayState.Resolving -> state.raw
            is OverlayState.Error -> state.raw
            OverlayState.Reading -> null
        }
        if (raw == null) return@Box
        Card(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clickable(interactionSource = cardInteraction, indication = null) { },
            shape = VariableCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = raw,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state is OverlayState.Error) {
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(2.dp))
                // 主操作横排：左「否」右「是」（是 = 按 AI 模式解析链接）。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = state !is OverlayState.Resolving,
                    ) { Text("否") }
                    Button(
                        onClick = { onAiParse(raw) },
                        enabled = state !is OverlayState.Resolving,
                        shape = VariableCornerShape(14.dp),
                    ) { Text("是") }
                }
                // 仅转文本：主操作按钮下方居中的小字入口（低权重，不抢「是」）。
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    TextButton(
                        onClick = { onTextOnly(raw) },
                        enabled = state !is OverlayState.Resolving,
                    ) {
                        Text(
                            text = if (state is OverlayState.Resolving) "处理中…" else "仅转文本",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
