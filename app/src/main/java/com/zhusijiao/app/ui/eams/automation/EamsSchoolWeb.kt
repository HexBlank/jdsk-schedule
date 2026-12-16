package com.zhusijiao.app.ui.eams.automation

import android.net.Uri
import android.webkit.WebView
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONTokener

internal object EamsSchoolPages {
    const val VPN_HOST = "webvpn.hstc.edu.cn"
    private const val CAS_HOST = "hscas.hstc.edu.cn"
    private const val EAMS_HOST = "jw.hstc.edu.cn"
    private const val CAS_SERVICE = "https://webvpn.hstc.edu.cn/login?cas_login=true"

    // WebVPN 根地址当前跳转到的官方代理登录页。路径变动时由用户走手动登录。
    private const val PROXY_LOGIN = "/https/77726476706e69737468656265737421f8e4429d347e60436a0bc7a99c406d36a6/cas/login"

    fun loginTestPage(): String = Uri.Builder().scheme("https").authority(VPN_HOST).encodedPath(PROXY_LOGIN)
        .appendQueryParameter("service", CAS_SERVICE).appendQueryParameter("renew", "true").build().toString()

    fun canFillLogin(page: String): Boolean {
        val url = trusted(page) ?: return false
        if (url.getQueryParameters("service").singleOrNull() != CAS_SERVICE) return false
        return when (url.host) {
            CAS_HOST -> url.encodedPath == "/cas/login"
            VPN_HOST -> url.encodedPath == PROXY_LOGIN
            else -> false
        }
    }

    fun trusted(page: String): Uri? = Uri.parse(page).takeIf {
        it.scheme == "https" && it.encodedUserInfo == null && (it.port == -1 || it.port == 443) &&
            it.host in setOf(CAS_HOST, EAMS_HOST, VPN_HOST)
    }

    fun coursePage(page: String): String? = trusted(page)
        ?.takeIf { it.host != CAS_HOST && it.pathSegments.contains("eams") && ';' !in it.path.orEmpty() }
        ?.buildUpon()?.clearQuery()?.fragment(null)?.build()?.toString()?.takeIf { it.length <= 1024 }

    fun homePage(page: String): String? {
        val url = coursePage(page)?.let(Uri::parse) ?: return null
        val path = url.encodedPath.orEmpty()
        val eamsIndex = path.indexOf("/eams/").takeIf { it >= 0 }
            ?: path.lastIndexOf("/eams").takeIf { path.endsWith("/eams") }
            ?: return null
        return url.buildUpon().encodedPath(path.take(eamsIndex) + "/eams/homeExt.action").build().toString()
    }
}

internal suspend fun WebView.evaluate(script: String): Any? = suspendCancellableCoroutine { continuation ->
    if (!continuation.isActive) return@suspendCancellableCoroutine
    evaluateJavascript(script) { result ->
        continuation.resume(result?.let { runCatching { JSONTokener(it).nextValue() }.getOrNull() })
    }
}
