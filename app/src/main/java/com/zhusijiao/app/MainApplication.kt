package com.zhusijiao.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.reminder.ClassReminders

/**
 * 全局 Application。仅持有应用级 Context，供 Prefs / ApiClient 等单例使用。
 * 同时追踪应用级前后台切换周期（[foregroundEpoch]），让自动同步只在真正打开/切回 App 时触发一次。
 * 保持轻量：不引入 DI 框架，避免增大包体。
 */
class MainApplication : Application() {

    private var startedActivities = 0
    private var changingConfigurations = false

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        Prefs.removeLegacyDemoData()
        // 每次进程启动都重排一次上课提醒：自愈被系统清掉的提醒，也补发错过但还没开始的课
        ClassReminders.requestSync()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (!changingConfigurations && startedActivities == 0) {
                    foregroundEpoch++
                }
                changingConfigurations = false
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                changingConfigurations = activity.isChangingConfigurations
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    companion object {
        lateinit var appContext: Context
            private set

        /** 应用从冷启动或后台回到前台的代次号；App 内切换页签或进出二级页面不会递增。 */
        @Volatile
        var foregroundEpoch: Long = 0L
            private set
    }
}
