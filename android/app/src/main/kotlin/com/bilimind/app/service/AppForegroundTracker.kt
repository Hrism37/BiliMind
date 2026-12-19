package com.bilimind.app.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 用 Application 的 ActivityLifecycleCallbacks 判断「应用是否在前台」。
 *
 * - 多个 Activity 时，只要有任意一个处于 resumed 就算前台；
 * - 画中画（PiP，即小窗）里 Activity 会收到 onPause，但 [Activity.isInPictureInPictureMode]
 *   为 true，这里仍按前台处理，不启动自动退出；
 * - 只有所有 Activity 都 pause 且都不在画中画时才视为后台。
 *
 * 所有回调都在主线程，换成线程安全的身份集合只是防御。
 */
class AppForegroundTracker(
    private val controller: CompletionExitController,
) : Application.ActivityLifecycleCallbacks {

    private val foregroundActivities: MutableSet<Activity> =
        Collections.synchronizedSet(
            Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>()),
        )
    private var foreground = false

    fun install(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) {
        foregroundActivities.add(activity)
        publish()
    }

    override fun onActivityPaused(activity: Activity) {
        // 进入画中画或分屏/小窗时会 pause，但仍可见、算前台；等真正退出并 pause 时才移除。
        if (!activity.isInPictureInPictureMode && !activity.isInMultiWindowMode) {
            foregroundActivities.remove(activity)
        }
        publish()
    }

    override fun onActivityStopped(activity: Activity) {
        // 退出画中画后可能只收到 onStop（进画中画时已 pause 且被保留在集合里），
        // 此时要真正移出前台集合，否则会一直被视为前台而不安排自动退出。
        if (!activity.isInPictureInPictureMode) {
            foregroundActivities.remove(activity)
            publish()
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        foregroundActivities.remove(activity)
        publish()
    }

    private fun publish() {
        val now = foregroundActivities.isNotEmpty()
        if (now == foreground) return
        foreground = now
        if (now) controller.onAppForegrounded() else controller.onAppBackgrounded()
    }
}
