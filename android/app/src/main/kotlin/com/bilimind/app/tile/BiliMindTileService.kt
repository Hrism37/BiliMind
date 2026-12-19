package com.bilimind.app.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.bilimind.app.R

/**
 * 快捷设置磁贴。**只做一件事：把点击转成对 [TileOverlayActivity] 的启动。**
 *
 * 为什么它不碰剪贴板：
 * - Android 10+ 只有前台应用 / 默认输入法能读剪贴板，TileService 不是前台；
 * - 即使能读，在系统面板里读也会把「用户随手点一下磁贴」变成悄悄读取隐私内容。
 * 真正读取发生在 [TileOverlayActivity] 获得窗口焦点之后（见 [TileTapController]）。
 *
 * 为什么不是开关（STATE_ACTIVE）：它是一次性动作，不是持续状态；
 * 保持 STATE_INACTIVE，避免系统把「亮」误当成「功能开启中」。
 */
class BiliMindTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, TileOverlayActivity::class.java).apply {
            action = TileRequest.ACTION_TILE
            addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NEW_TASK,
            )
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // API 34+：必须用 PendingIntent 版本，Intent 版本在 34 已废弃且对后台启动更严格。
                val pending = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            // 悬浮窗启动失败（个别 ROM 限制后台启动 Activity）时降级回主界面，
            // 由 MainActivity 的 TileTapController 照旧弹确认框。
            Toast.makeText(this, "悬浮窗打开失败", Toast.LENGTH_SHORT).show()
            val fallback = Intent(this, com.bilimind.app.MainActivity::class.java).apply {
                action = TileRequest.ACTION_TILE
                addFlags(
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                )
            }
            runCatching { startActivity(fallback) }
        }
    }
}
