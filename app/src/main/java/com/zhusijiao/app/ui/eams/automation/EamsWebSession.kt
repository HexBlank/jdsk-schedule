package com.zhusijiao.app.ui.eams.automation

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.data.Prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 通过学校门户进入教务，在同一个 WebView 内完成调用方的只读操作。 */
internal class EamsWebSession(
    private val host: ViewGroup,
    private val allowed: () -> Boolean,
    private val loginWhenNeeded: (suspend (WebView, String) -> Boolean?)? = null
) {
    sealed interface Result<out T> {
        data object NeedsLogin : Result<Nothing>
        data class Data<T>(val value: T, val page: String) : Result<T>
        data class HttpFailure(val page: EamsHttpPage, val status: Int) : Result<Nothing>
    }

    private data class MainHttpError(val failure: Result.HttpFailure, val url: String, val method: String)

    suspend fun <T> testLogin(readPage: suspend (WebView, String) -> T?): Result<T>? =
        open(EamsSchoolPages.loginTestPage(), 40_000L, recoverLogin = true, readPage = readPage)

    suspend fun <T> read(
        cachedTimeout: Long,
        portalTimeout: Long,
        fallbackAfterRead: Boolean = true,
        trace: ((String) -> Unit)? = null,
        recoverAfterRead: ((T) -> Boolean)? = null,
        readPage: suspend (WebView, String) -> T?
    ): Result<T>? {
        var cachedFailure: Result.HttpFailure? = null
        val remembered = Prefs.eamsCoursePage?.let(EamsSchoolPages::coursePage)
        if (remembered != null) {
            var started = false
            trace?.invoke("打开已缓存教务页")
            val result = open(remembered, cachedTimeout, recoverLogin = false, trace = trace) { view, page ->
                started = true
                readPage(view, page)
            }
            when {
                result is Result.Data && recoverAfterRead?.invoke(result.value) == true ->
                    trace?.invoke("已缓存会话失效")
                result is Result.HttpFailure && !started -> cachedFailure = result
                result != null || (started && !fallbackAfterRead) -> return result
            }
        }
        trace?.invoke("打开学校门户")
        return open(AppConfig.EAMS_PORTAL_URL, portalTimeout, recoverLogin = true, trace = trace, readPage = readPage)
            ?: cachedFailure
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun <T> open(
        startPage: String,
        timeout: Long,
        recoverLogin: Boolean,
        trace: ((String) -> Unit)? = null,
        readPage: suspend (WebView, String) -> T?
    ): Result<T>? {
        if (!allowed()) return null
        val view = WebView(host.context)
        var readyUrl: String? = null
        var failed = false
        var onLoginPage = false
        var loginReported = false
        var mainHttpError: MainHttpError? = null
        var retryingFrom: Result.HttpFailure? = null
        var readFailure: CompletableDeferred<Result.HttpFailure>? = null
        val openedPortalPages = mutableSetOf<String>()
        try {
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(false)
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(view, false)
            }
            view.visibility = View.INVISIBLE
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    readyUrl = null
                    if (EamsSchoolPages.trusted(url) == null || !allowed()) {
                        trace?.invoke("页面导航被拦截")
                        failed = true
                        view.stopLoading()
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (url == view.url && mainHttpError == null) readyUrl = url
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && (EamsSchoolPages.trusted(request.url.toString()) == null ||
                        !allowed())

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        trace?.invoke("主页网络错误 ${error.errorCode}")
                        failed = true
                    } else if (request.url.path.orEmpty().contains("/eams/classroom/apply/")) {
                        trace?.invoke("教室页面网络错误 ${error.errorCode}")
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                    if (!request.isForMainFrame) return
                    val url = request.url.toString()
                    val page = EamsSchoolPages.trusted(url)?.encodedPath?.let(EamsHttpPage::fromPath)
                        ?: EamsHttpPage.SCHOOL
                    val failure = Result.HttpFailure(page, error.statusCode)
                    trace?.invoke("${page.label} HTTP ${failure.status}")
                    readyUrl = null
                    mainHttpError = MainHttpError(failure, url, request.method)
                    readFailure?.complete(failure)
                }

                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                    trace?.invoke("学校页面证书错误 ${error.primaryError}")
                    handler.cancel()
                }
            }
            host.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            view.loadUrl(startPage)
            val result = withTimeoutOrNull(timeout) {
                while (!failed && allowed()) {
                    val httpError = mainHttpError
                    if (httpError != null) {
                        val failure = httpError.failure
                        val home = if (recoverLogin && retryingFrom == null &&
                            failure.page.canRetryHome(httpError.method, failure.status)) {
                            EamsSchoolPages.homePage(httpError.url)
                        } else null
                        if (home == null) return@withTimeoutOrNull failure
                        trace?.invoke("正在重新打开教务主页")
                        delay(HOME_RETRY_DELAY_MS)
                        if (!allowed()) return@withTimeoutOrNull null
                        retryingFrom = failure
                        mainHttpError = null
                        onLoginPage = false
                        view.stopLoading()
                        readyUrl = null
                        view.loadUrl(home)
                        delay(POLL_MS)
                        continue
                    }
                    val page = readyUrl
                    val url = page?.takeIf { it == view.url }?.let(EamsSchoolPages::trusted)
                    if (page != null && url != null) {
                        val stage = EamsHttpPage.fromPath(url.encodedPath.orEmpty())
                        onLoginPage = stage == EamsHttpPage.LOGIN
                        when {
                            onLoginPage -> {
                                if (!loginReported) trace?.invoke("到达学校登录页")
                                loginReported = true
                                if (!recoverLogin) return@withTimeoutOrNull null
                                if (loginWhenNeeded == null || loginWhenNeeded.invoke(view, page) == false) {
                                    return@withTimeoutOrNull Result.NeedsLogin
                                }
                            }
                            EamsSchoolPages.coursePage(page) != null -> {
                                // 等学校的登录跳转页加载完成后再读取教务数据。
                                if (stage != EamsHttpPage.ENTRY) {
                                    trace?.invoke(if (retryingFrom == null) "已打开教务页面" else "教务主页重试成功")
                                    val interruption = CompletableDeferred<Result.HttpFailure>()
                                    readFailure = interruption
                                    val readResult = try {
                                        coroutineScope {
                                            val reading = async { readPage(view, page)?.let { Result.Data(it, page) } }
                                            try {
                                                select<Result<T>?> {
                                                    interruption.onAwait { it }
                                                    reading.onAwait { it }
                                                }
                                            } finally {
                                                reading.cancel()
                                            }
                                        }
                                    } finally {
                                        readFailure = null
                                    }
                                    if (readResult != null) return@withTimeoutOrNull readResult
                                    if (view.url == page) return@withTimeoutOrNull null
                                }
                            }
                            url.host == EamsSchoolPages.VPN_HOST && page !in openedPortalPages -> {
                                // 门户卡片同步调用 window.open；这里只在点卡片时放行，并由原 WebView 承接。
                                view.settings.javaScriptCanOpenWindowsAutomatically = true
                                try {
                                    if (view.evaluate("($OPEN_EAMS)(${JSONObject.quote(page)})") == true) {
                                        openedPortalPages.add(page)
                                        trace?.invoke("已点击门户教务入口")
                                    }
                                } finally {
                                    view.settings.javaScriptCanOpenWindowsAutomatically = false
                                }
                            }
                        }
                    }
                    delay(POLL_MS)
                }
                null
            }
            val pageFailure = mainHttpError?.failure ?: retryingFrom?.takeIf { readyUrl == null && !onLoginPage }
            if (result == null && pageFailure == null && !failed && allowed()) trace?.invoke("学校页面未返回结果")
            return result ?: pageFailure ?: Result.NeedsLogin.takeIf {
                recoverLogin && !failed && onLoginPage && allowed()
            }
        } finally {
            view.stopLoading()
            host.removeView(view)
            view.destroy()
        }
    }

    private companion object {
        const val POLL_MS = 400L
        const val HOME_RETRY_DELAY_MS = 750L
        // 从当前学校门户的可见入口导航，保留 WebVPN 自己生成的代理地址。
        val OPEN_EAMS = """
            function (page) {
              if (location.href !== page) return false;
              var selector = 'a,button,[role="button"],[title],[aria-label]';
              var entry = Array.from(document.querySelectorAll(selector)).find(function (el) {
                if (!el.getClientRects().length || getComputedStyle(el).visibility !== 'visible') return false;
                return [el.innerText, el.title, el.getAttribute('aria-label')].some(function (label) {
                  return /^(?:本科生?)?教务(?:管理)?(?:信息)?系统$/.test((label || '').replace(/\s+/g, ''));
                });
              });
              if (!entry) return false;
              var link = entry.closest('a');
              if (link) link.target = '_self';
              (link || entry).click();
              return true;
            }
        """.trimIndent()
    }
}
