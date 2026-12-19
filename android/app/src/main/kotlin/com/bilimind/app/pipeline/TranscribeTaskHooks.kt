package com.bilimind.app.pipeline

/**
 * 转写任务的进程内钩子。
 *
 * 管线/任务管理器是纯 JVM 可单测的，不能直接引用 Android 前台服务；
 * 由 [com.bilimind.app.BiliMindApplication] 安装监听器，把进度同步到前台服务通知。
 * 单测里没有安装监听器时全部为空操作。
 */
object TranscribeTaskHooks {
    interface Listener {
        fun onProgress(bvid: String, partId: Long, label: String, fraction: Float)

        fun onFinished(bvid: String, partId: Long, success: Boolean)

        /** 用户主动取消：只移除进度通知，不发送「完成/失败」通知。 */
        fun onCancelled(bvid: String, partId: Long) = Unit
    }

    @Volatile
    var listener: Listener? = null

    fun progress(bvid: String, partId: Long, label: String, fraction: Float) {
        listener?.onProgress(bvid, partId, label, fraction)
    }

    fun finished(bvid: String, partId: Long, success: Boolean) {
        listener?.onFinished(bvid, partId, success)
    }

    fun cancelled(bvid: String, partId: Long) {
        listener?.onCancelled(bvid, partId)
    }
}
