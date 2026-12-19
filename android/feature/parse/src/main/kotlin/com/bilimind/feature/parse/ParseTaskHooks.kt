package com.bilimind.feature.parse

/**
 * 解析任务完成钩子。
 *
 * feature 模块不能直接依赖 app 的通知/生命周期实现，由 app 层安装监听器，
 * 用来在解析完成时发系统通知，并在应用处于后台时启动「1 分钟后自动结束」计时。
 */
object ParseTaskHooks {
    interface Listener {
        fun onParseFinished(rawInput: String, title: String, success: Boolean, message: String?)
    }

    @Volatile
    var listener: Listener? = null
}
