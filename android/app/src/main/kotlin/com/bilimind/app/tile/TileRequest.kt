package com.bilimind.app.tile

/**
 * 磁贴点击 → Activity 的 intent 约定。
 *
 * 为什么单独一个 action，而不是用普通 LAUNCHER intent：
 * Activity 需要区分「用户从桌面启动」和「用户点了快捷设置磁贴」，
 * 只在后者才在获得焦点后读一次剪贴板。
 */
object TileRequest {
    /** 磁贴点击时带给 [com.bilimind.app.MainActivity] 的 action。 */
    const val ACTION_TILE = "com.bilimind.app.action.TILE_TAP"

    /**
     * 单次有效磁贴请求的唯一序号（由 [TileTapController] 递增）。
     * 用来让「确认框消费掉这一次请求」与「界面上另一个确认框」互不干扰。
     */
    data class Event(val id: Long, val result: TileClipResult)
}
