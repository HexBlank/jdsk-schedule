package com.zhusijiao.app.ui.eams.automation

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 凭据留在此处。使用自动登录的功能只处理会话是否恢复。 */
internal class EamsAutoLogin(context: Context, private val testAccount: EamsCredentials.Account? = null) {
    private val script by lazy {
        context.assets.open("eams-auto-login.js").bufferedReader().use { it.readText() }
    }
    private var attempted = false
    var submitted = false
        private set

    private val allowed: Boolean
        get() = if (testAccount == null) EamsAutomation.canLogIn else EamsAutomation.loginAvailable

    /** false 表示需手动登录，null 表示页面仍在加载，true 表示已交给网页处理。 */
    suspend fun submitIfReady(view: WebView, page: String, isActive: () -> Boolean): Boolean? {
        if (!EamsSchoolPages.canFillLogin(page) || !allowed || (testAccount == null && !EamsCredentials.exists())) return false
        if (attempted) return null
        val expectedPage = JSONObject.quote(page)
        when (view.evaluate("($script)($expectedPage, null)")) {
            "ready" -> Unit
            "wait" -> return null
            else -> return false
        }
        EamsAutomation.reloadPolicy()
        if (!isActive() || !allowed || view.url != page) return false
        val account = testAccount ?: withContext(Dispatchers.IO) { EamsCredentials.load() } ?: return false
        if (!isActive() || !allowed || view.url != page) return false
        attempted = true
        // 关闭 WebView 调试后才将密码交给页面，避免通过调试接口看到输入。
        WebView.setWebContentsDebuggingEnabled(false)
        val fields = JSONArray().put(account.username).put(account.password)
        val result = view.evaluate("($script)($expectedPage, $fields)") ?: return null
        submitted = result == "submitted"
        return submitted
    }
}
