package com.zhusijiao.app.ui.common

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.zhusijiao.app.MainActivity
import com.zhusijiao.app.R

/**
 * 统一处理沉浸式边到边与丝滑二级页侧滑转场（吸收 FlClash / ReadYou 视差转场体验）：
 * 内容延伸到状态栏/导航栏之下，由各页面自行避让安全区；系统关闭动画时自动降级。
 */
open class BaseActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (this !is MainActivity && Motion.enabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.page_enter, R.anim.page_exit)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.page_pop_enter, R.anim.page_pop_exit)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    override fun startActivity(intent: Intent?) {
        super.startActivity(intent)
        if (Motion.enabled() && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.page_enter, R.anim.page_exit)
        }
    }

    override fun finish() {
        super.finish()
        if (this !is MainActivity && Motion.enabled() && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.page_pop_enter, R.anim.page_pop_exit)
        }
    }
}

/** 页签每次重新可见时刷新：Activity onResume 与切换到该页签时各调一次。 */
interface Refreshable {
    fun refresh()
}
