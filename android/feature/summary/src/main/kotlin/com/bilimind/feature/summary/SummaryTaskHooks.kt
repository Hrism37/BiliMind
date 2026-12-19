package com.bilimind.feature.summary

/**
 * 总结任务的进程内钩子。
 *
 * `:feature:summary` 只依赖 `:core:common`/`:core:ui`，不能引用 `:app` 的 Android 服务；
 * 由应用入口安装监听器，把总结进度同步到前台服务通知与完成通知。
 * 未安装监听器时为空操作，单测不受影响。
 */
object SummaryTaskHooks {
    interface Listener {
        fun onProgress(bvid: String, title: String, label: String, fraction: Float?)

        fun onFinished(bvid: String, title: String, success: Boolean, message: String?)

        /** 用户取消或页面销毁导致任务中止：移除进度通知即可，不算「完成/失败」。 */
        fun onCancelled(bvid: String, title: String) = Unit
    }

    @Volatile
    var listener: Listener? = null

    fun progress(bvid: String, title: String, label: String, fraction: Float?) {
        listener?.onProgress(bvid, title, label, fraction)
    }

    fun finished(bvid: String, title: String, success: Boolean, message: String? = null) {
        listener?.onFinished(bvid, title, success, message)
    }

    fun cancelled(bvid: String, title: String) {
        listener?.onCancelled(bvid, title)
    }
}
