package com.zhusijiao.app.ui.eams

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.R
import com.zhusijiao.app.data.EamsImportLog
import com.zhusijiao.app.databinding.ActivityEamsWebBinding
import com.zhusijiao.app.domain.EamsTerm
import com.zhusijiao.app.ui.common.ActionSheet
import com.zhusijiao.app.ui.common.AppToast
import com.zhusijiao.app.ui.common.BaseActivity
import com.zhusijiao.app.ui.eams.automation.EamsSchoolPages
import com.zhusijiao.app.util.Rpx
import com.zhusijiao.app.util.Ui
import org.json.JSONArray
import org.json.JSONObject

/**
 * 教务系统 WebView 导入页。
 * 三步清晰指引：1. 登录智慧韩园 → 2. 点击「教务系统」→ 3. 打开教务系统后点击底部「导入课表」。
 * 全程不接触、不上传账号、密码或 Cookie（Cookie 仅存在于 WebView 内）。
 */
class EamsWebActivity : BaseActivity() {

    private lateinit var binding: ActivityEamsWebBinding
    private var delivered = false
    private val examMode by lazy { intent.getBooleanExtra(EXTRA_EXAMS, false) }
    private val sessionOnly by lazy { intent.getBooleanExtra(EXTRA_SESSION_ONLY, false) }
    private val expectedExamTerm by lazy {
        intent.getStringExtra(EXTRA_EXAM_TERM)?.let { raw ->
            runCatching { EamsTerm.fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
    private var examTerms: List<EamsTerm> = emptyList()
    private var examTerm: EamsTerm? = null
    private var examSelection: String? = null
    private var examPageReady = false
    private var examBusy = false
    private var examToken = 0
    private var examTimeout: Runnable? = null
    // 默认手机模式：多数教务系统对手机 UA 也能正常出课表，且手机版更贴合竖屏；
    // 排版异常时再点右上角切到电脑模式。
    private var desktopMode = false
    private var defaultMobileUA = ""
    private lateinit var modeToggle: TextView
    private val diagSession by lazy { EamsImportLog.Session(examMode) }
    private val diagnosticFlow by lazy { EamsDiagnosticFlow(this, ::collectDiagnosticPayload) }

    private val watchdog = Handler(Looper.getMainLooper())
    private val watchdogRunnable = Runnable {
        if (!delivered && !isFinishing && !isDestroyed) {
            diagSession.recordOutcome("timeout", getString(R.string.eams_stuck_title))
            diagnosticFlow.showFailureDialog(getString(R.string.eams_stuck_title), getString(R.string.eams_stuck_content))
        }
    }

    private val exportScript: String by lazy {
        val script = assets.open("eams-export.js").bufferedReader().use { it.readText() }
        if (examMode) "window.ZSJExamMode = true;\n$script" else script
    }

    private val allowedSuffix: String by lazy {
        val host = Uri.parse(AppConfig.EAMS_PORTAL_URL).host ?: ""
        val parts = host.split(".")
        if (parts.size >= 3) parts.takeLast(3).joinToString(".") else host
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEamsWebBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.header.setTitle(getString(R.string.eams_title))
        binding.header.setBackVisible(true)
        binding.header.onBackClick = { handleBack() }

        binding.header.addAction(EamsDiagnosticFlow.headerAction(this) { diagnosticFlow.showSheet() })
        modeToggle = headerAction(getString(R.string.eams_mode_desktop)).apply {
            setOnClickListener { toggleMode() }
        }
        binding.header.addAction(modeToggle)
        binding.importActionBtn.setOnClickListener { manualRun() }
        if (sessionOnly) {
            binding.header.setTitle(getString(R.string.eams_login_required))
            binding.bottomBar.visibility = View.GONE
            binding.step3.visibility = View.GONE
        }
        if (examMode) {
            examSelection = savedInstanceState?.getString(STATE_EXAM_SELECTION)
            binding.header.setTitle(getString(R.string.exam_import))
            binding.step3.setText(R.string.exam_web_step)
            binding.examTermRow.setOnClickListener { showExamTerms() }
        }

        // 底部操作栏避让系统手势导航条
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom)
            insets
        }
        updateStepIndicator(AppConfig.EAMS_PORTAL_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        setupWebView()
        binding.webView.loadUrl(AppConfig.EAMS_PORTAL_URL)
        if (examMode) renderExamMode()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = binding.webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            settings.safeBrowsingEnabled = true
        }
        settings.userAgentString = settings.userAgentString + " ZhuSiJiaoApp/1.0"
        defaultMobileUA = settings.userAgentString
        applyMode()

        android.webkit.CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, false)
        }

        // JS 桥只在这里注入一次；来源可信性改在 Bridge 每个方法里按当前地址校验。
        if (!sessionOnly) binding.webView.addJavascriptInterface(Bridge(), "ZSJBridge")

        binding.webView.webViewClient = object : WebViewClient() {
            private var sessionHttpError = false

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                sessionHttpError = false
                val safeUrl = EamsImportLog.sanitizeUrl(url.orEmpty())
                diagSession.setCurrentUrl(safeUrl)
                diagSession.recordEvent("page_started", JSONObject().put("url", safeUrl))
                if (examMode) {
                    cancelExamRequest()
                    examTerms = emptyList()
                    examTerm = null
                    examPageReady = false
                    renderExamMode()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val safeUrl = EamsImportLog.sanitizeUrl(url.orEmpty())
                diagSession.setCurrentUrl(safeUrl)
                diagSession.recordEvent(
                    "page_finished",
                    JSONObject()
                        .put("url", safeUrl)
                        .put("title", view?.title.orEmpty().take(120))
                        .put("hostAllowed", url != null && hostAllowed(url))
                )
                updateStepIndicator(url.orEmpty())
                if (desktopMode) view?.let { injectDesktopViewportFix(it) }
                if (sessionOnly) {
                    val coursePage = url?.takeIf { !delivered && !sessionHttpError && it == view?.url }
                        ?.let(EamsSchoolPages::coursePage)
                    if (coursePage != null && Uri.parse(coursePage).lastPathSegment?.startsWith("login", ignoreCase = true) != true) {
                        Prefs.eamsCoursePage = coursePage
                        delivered = true
                        setResult(RESULT_OK)
                        finish()
                    }
                    return
                }
                if (!examMode && url != null && hostAllowed(url)) view?.evaluateJavascript(exportScript, null)
                if (examMode && url == view?.url && isExamPage(url.orEmpty()) && !examPageReady) {
                    examPageReady = true
                    requestExamData()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString().orEmpty()
                if (target.isNotBlank()) {
                    diagSession.recordEvent(
                        "navigate",
                        JSONObject()
                            .put("url", EamsImportLog.sanitizeUrl(target))
                            .put("mainFrame", request?.isForMainFrame == true)
                            .put("redirect", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request?.isRedirect == true else false)
                    )
                }
                return false
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                val reqUrl = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true || reqUrl.contains("/eams", ignoreCase = true)) {
                    diagSession.recordEvent(
                        "resource_error",
                        JSONObject()
                            .put("url", EamsImportLog.sanitizeUrl(reqUrl))
                            .put("mainFrame", request?.isForMainFrame == true)
                            .put("code", error?.errorCode ?: 0)
                            .put("desc", error?.description?.toString().orEmpty().take(200))
                    )
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (sessionOnly && request?.isForMainFrame == true) sessionHttpError = true
                val reqUrl = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true || reqUrl.contains("/eams", ignoreCase = true)) {
                    diagSession.recordEvent(
                        "http_error",
                        JSONObject()
                            .put("url", EamsImportLog.sanitizeUrl(reqUrl))
                            .put("mainFrame", request?.isForMainFrame == true)
                            .put("status", errorResponse?.statusCode ?: 0)
                            .put("reason", errorResponse?.reasonPhrase.orEmpty().take(120))
                    )
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                diagSession.recordEvent(
                    "ssl_error",
                    JSONObject()
                        .put("primaryError", error?.primaryError ?: -1)
                        .put("url", EamsImportLog.sanitizeUrl(error?.url.orEmpty()))
                )
                diagSession.recordOutcome("error", getString(R.string.eams_ssl_title))
                Ui.alert(
                    this@EamsWebActivity,
                    getString(R.string.eams_ssl_title),
                    getString(R.string.eams_ssl_blocked_message)
                )
            }
        }
        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (examMode && (examBusy || examTerm != null)) return
                binding.progress.progress = newProgress
                binding.progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val level = consoleMessage?.messageLevel()
                if (level == ConsoleMessage.MessageLevel.ERROR || level == ConsoleMessage.MessageLevel.WARNING) {
                    diagSession.recordEvent(
                        "console_${level.name.lowercase()}",
                        JSONObject()
                            .put("msg", consoleMessage.message().orEmpty().take(300))
                            .put("src", EamsImportLog.sanitizeUrl(consoleMessage.sourceId().orEmpty()))
                            .put("line", consoleMessage.lineNumber())
                    )
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    /** 根据当前网页地址高亮对应步骤，让用户随时清楚自己处于哪一步、何时点导入。 */
    private fun updateStepIndicator(url: String) {
        val lower = url.lowercase()
        val inEams = lower.contains("/eams") || lower.contains("jwgl") || lower.contains("jwxt") ||
            lower.contains("coursetable")
        val inLogin = !inEams && (lower.contains("login") || lower.contains("cas") ||
            lower.contains("auth") || lower.contains("sso") || lower.isBlank())
        val activeStep = when {
            inEams -> 3
            inLogin -> 1
            else -> 2
        }
        val activeBg = GradientDrawable().apply {
            cornerRadius = Rpx.dp(10f).toFloat()
            setColor(ContextCompat.getColor(this@EamsWebActivity, R.color.accent_soft))
        }
        fun styleStep(view: TextView, step: Int) {
            val active = step == activeStep
            val passed = step < activeStep
            view.background = if (active) activeBg else null
            view.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            view.setTextColor(
                ContextCompat.getColor(
                    this,
                    when {
                        active -> R.color.accent_strong
                        passed -> R.color.text_secondary
                        else -> R.color.text_tertiary
                    }
                )
            )
        }
        styleStep(binding.step1, 1)
        styleStep(binding.step2, 2)
        styleStep(binding.step3, 3)
        binding.guide.text = getString(
            when (activeStep) {
                1 -> R.string.eams_guide_step_1
                2 -> R.string.eams_guide_step_2
                else -> if (examMode) R.string.exam_web_step else R.string.eams_guide_step_3
            }
        )
        if (!examMode) binding.importActionBtn.alpha = if (inEams) 1f else 0.72f
    }

    private fun hostAllowed(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        val host = uri.host?.lowercase() ?: return false
        return host == allowedSuffix || host.endsWith(".$allowedSuffix")
    }

    /**
     * 底部「导入课表」：脚本没注入时先补注入再跑。
     */
    private fun manualRun() {
        val currentUrl = binding.webView.url.orEmpty()
        diagSession.recordEvent("manual_run", JSONObject().put("url", EamsImportLog.sanitizeUrl(currentUrl)))
        if (!hostAllowed(currentUrl)) {
            diagSession.recordOutcome("error", getString(R.string.eams_untrusted_page))
            Ui.toastError(this, getString(R.string.eams_untrusted_page))
            return
        }
        if (examMode) {
            requestExamData(examTerm)
            return
        }
        binding.webView.evaluateJavascript("!!(window.ZSJExport && window.ZSJExport.run)") { ready ->
            diagSession.recordEvent("script_ready_check", JSONObject().put("ready", ready.orEmpty()))
            if (ready == "true") {
                binding.webView.evaluateJavascript("window.ZSJExport.run()", null)
            } else {
                binding.webView.evaluateJavascript(exportScript) {
                    binding.webView.evaluateJavascript("window.ZSJExport && window.ZSJExport.run()", null)
                }
            }
        }
    }

    private fun isExamPage(url: String): Boolean = hostAllowed(url) && Uri.parse(url).pathSegments.contains("eams")

    private fun renderExamMode() {
        val term = examTerm
        val expected = expectedExamTerm
        val ready = term != null
        val mismatch = term != null && expected != null && !expected.matches(term)
        binding.examContent.visibility = if (ready) View.VISIBLE else View.GONE
        // 学期页覆盖在登录页上，保留 WebView 供同源取数。
        binding.webView.visibility = if (ready) View.INVISIBLE else View.VISIBLE
        binding.stepBar.visibility = if (ready) View.GONE else View.VISIBLE
        binding.guide.visibility = if (ready || examPageReady) View.GONE else View.VISIBLE
        modeToggle.visibility = if (ready) View.GONE else View.VISIBLE
        binding.examTermRow.isEnabled = ready && !examBusy
        binding.examTermValue.text = term?.label.orEmpty()
        val expectedVisibility = if (mismatch) View.VISIBLE else View.GONE
        binding.examExpectedTermRow.visibility = expectedVisibility
        binding.examTermDivider.visibility = expectedVisibility
        if (mismatch && expected != null) {
            binding.examExpectedTermValue.text = examTerms.find { it.matches(expected) }?.label
                ?: expected.label.ifBlank { getString(R.string.exam_term_id, expected.semesterId) }
        }
        binding.importActionBtn.isEnabled = examPageReady && !examBusy && !mismatch
        binding.importActionBtn.setText(when {
            examBusy && ready -> R.string.exam_loading
            examBusy -> R.string.exam_terms_loading
            mismatch -> R.string.exam_wrong_term
            ready -> R.string.exam_import
            examPageReady -> R.string.common_retry
            else -> R.string.exam_import
        })
        binding.progress.isIndeterminate = examBusy
        binding.progress.visibility = if (examBusy || (!ready && binding.webView.progress in 1..99)) View.VISIBLE else View.GONE
    }

    private fun showExamTerms() {
        val selected = examTerm ?: return
        ActionSheet(this, getString(R.string.exam_term), examTerms.map { term ->
            ActionSheet.Item(term.label, R.drawable.ic_calendar, selected = term.matches(selected)) {
                examTerm = term
                examSelection = term.semesterId
                renderExamMode()
            }
        }).show()
    }

    private fun requestExamData(term: EamsTerm? = null) {
        val page = binding.webView.url.orEmpty()
        if (examBusy || !isExamPage(page) || (term != null && expectedExamTerm?.matches(term) == false)) return
        val token = ++examToken
        examBusy = true
        renderExamMode()
        val timeout = Runnable { finishExamRequest(term, null) }
        examTimeout = timeout
        watchdog.postDelayed(timeout, WATCHDOG_MS)
        binding.webView.evaluateJavascript("$exportScript\nwindow.ZSJExport.requestExamData($token, ${term?.toJson()});") {
            pollExamRequest(token, page, term)
        }
    }

    private fun pollExamRequest(token: Int, page: String, term: EamsTerm?) {
        if (token != examToken || isFinishing || isDestroyed || binding.webView.url != page) return
        val probe = "window.ZSJExamRequest && window.ZSJExamRequest.token === $token ? window.ZSJExamRequest.result : null"
        binding.webView.evaluateJavascript(probe) { result ->
            if (token != examToken || isFinishing || isDestroyed || binding.webView.url != page) return@evaluateJavascript
            if (result.isNullOrBlank() || result == "null") {
                watchdog.postDelayed({ pollExamRequest(token, page, term) }, EXAM_POLL_MS)
                return@evaluateJavascript
            }
            val data = result.takeIf { it.length <= MAX_BRIDGE_CHARS }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            finishExamRequest(term, data)
        }
    }

    private fun finishExamRequest(term: EamsTerm?, data: JSONObject?) {
        cancelExamRequest()
        if (isFinishing || isDestroyed) return
        val error = data?.optString("error").orEmpty()
        if (error.isEmpty()) {
            if (term != null && data != null && EamsTerm.fromJson(data.optJSONObject("term"))?.matches(term) == true &&
                data.optJSONArray("exams") != null) {
                diagSession.recordOutcome("success")
                deliver(data.toString())
                return
            }
            if (term == null && installExamTerms(data)) return
        }
        diagSession.recordOutcome(
            if (data == null) "timeout" else "error",
            error.ifBlank { if (term == null) "exam_terms_failed" else "exam_read_failed" }
        )
        if (error == "session" && term != null) {
            examPageReady = false
            examTerms = emptyList()
            examTerm = null
            binding.webView.loadUrl(AppConfig.EAMS_PORTAL_URL)
        }
        renderExamMode()
        Ui.toastError(this, getString(when (error) {
            "session" -> R.string.exam_session_expired
            "busy" -> R.string.exam_server_busy
            else -> if (term == null) R.string.exam_terms_failed else R.string.exam_read_failed
        }))
    }

    private fun installExamTerms(data: JSONObject?): Boolean {
        val list = data?.optJSONArray("terms") ?: return false
        val terms = (0 until list.length()).mapNotNull { EamsTerm.fromJson(list.optJSONObject(it)) }
            .distinctBy { it.semesterId }
        val selected = terms.find { it.semesterId == examSelection }
            ?: expectedExamTerm?.let { expected -> terms.find { it.matches(expected) } }
            ?: terms.find { it.semesterId == data.optString("selected") } ?: return false
        examTerms = terms
        examTerm = selected
        renderExamMode()
        return true
    }

    private fun cancelExamRequest() {
        examToken++
        examBusy = false
        examTimeout?.let(watchdog::removeCallbacks)
        examTimeout = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (examMode) outState.putString(STATE_EXAM_SELECTION, examTerm?.semesterId ?: examSelection)
        super.onSaveInstanceState(outState)
    }

    private fun headerAction(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#287760"))
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(Rpx.dp(10f), Rpx.dp(6f), Rpx.dp(10f), Rpx.dp(6f))
        setBackgroundResource(R.drawable.bg_menu_row)
        isClickable = true
        isFocusable = true
    }

    /** 应用当前 UA 模式；教务页排版异常时可用右上角切到电脑模式。 */
    private fun applyMode() {
        binding.webView.settings.apply {
            userAgentString = if (desktopMode) DESKTOP_UA else defaultMobileUA
            layoutAlgorithm = if (desktopMode) WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            else WebSettings.LayoutAlgorithm.NORMAL
        }
        modeToggle.text = getString(if (desktopMode) R.string.eams_mode_mobile else R.string.eams_mode_desktop)
    }

    private fun injectDesktopViewportFix(view: WebView) {
        view.evaluateJavascript(
            """
            (function() {
                try {
                    var metas = document.getElementsByTagName('meta');
                    for (var i = metas.length - 1; i >= 0; i--) {
                        if (metas[i].getAttribute('name') === 'viewport') {
                            metas[i].parentNode.removeChild(metas[i]);
                        }
                    }
                    var meta = document.createElement('meta');
                    meta.name = 'viewport';
                    meta.content = 'width=1280, initial-scale=1.0, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes';
                    document.head.appendChild(meta);
                    window.dispatchEvent(new Event('resize'));
                } catch (e) {}
            })();
            """.trimIndent(), null
        )
    }

    private fun toggleMode() {
        desktopMode = !desktopMode
        diagSession.setDesktopMode(desktopMode)
        applyMode()
        binding.webView.reload()
        Ui.toast(this, getString(if (desktopMode) R.string.eams_mode_desktop else R.string.eams_mode_mobile))
    }

    private fun handleBack() {
        if ((examMode && examTerm != null) || !binding.webView.canGoBack()) finish()
        else binding.webView.goBack()
    }

    private fun deliver(json: String) {
        if (delivered) return
        delivered = true
        cancelWatchdog()
        AppToast.dismissLoading()
        // 解析成功后保留诊断日志，导入预览页发现数据异常时可以上报或导出。
        EamsImportLog.saveLastLocally(diagSession.buildPayload(webView = binding.webView))
        val result = Intent().putExtra(EXTRA_JSON, json)
        binding.webView.url?.let(EamsSchoolPages::coursePage)?.let { result.putExtra(EXTRA_COURSE_PAGE, it) }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun currentPageTrusted(): Boolean = hostAllowed(binding.webView.url.orEmpty())

    private fun startWatchdog() {
        cancelWatchdog()
        watchdog.postDelayed(watchdogRunnable, WATCHDOG_MS)
    }

    private fun cancelWatchdog() = watchdog.removeCallbacks(watchdogRunnable)

    /** 尝试从当前 WebView 补充抓取一份实时 DOM 快照与兜底 trace，超时 1.5s 直接用已有数据。 */
    private fun collectDiagnosticPayload(onReady: (JSONObject) -> Unit) {
        if (!currentPageTrusted()) {
            onReady(diagSession.buildPayload(webView = binding.webView))
            return
        }
        var done = false
        fun finishWith(snapshot: JSONObject?) {
            if (done || isFinishing || isDestroyed) return
            done = true
            onReady(diagSession.buildPayload(liveSnapshot = snapshot, webView = binding.webView))
        }
        val fallback = Runnable { finishWith(null) }
        watchdog.postDelayed(fallback, 1_500L)
        val probe = """
            (function(){
              try {
                var snap = window.ZSJExport && window.ZSJExport.captureSnapshot ? window.ZSJExport.captureSnapshot() : {
                  href: location.href,
                  title: document.title || '',
                  readyState: document.readyState || '',
                  documentHtml: (document.documentElement ? document.documentElement.outerHTML : '').slice(0, 200000)
                };
                var last = window.ZSJExport && window.ZSJExport.__lastTrace ? window.ZSJExport.__lastTrace : null;
                return { snapshot: snap, lastTrace: last };
              } catch (e) {
                return { captureError: String(e) };
              }
            })()
        """.trimIndent()
        binding.webView.evaluateJavascript(probe) { raw ->
            watchdog.removeCallbacks(fallback)
            val parsed = raw?.takeIf { it.isNotBlank() && it != "null" && it.length <= MAX_BRIDGE_CHARS }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            parsed?.optJSONObject("lastTrace")?.let { diagSession.setJsTrace(it.toString()) }
            finishWith(parsed?.optJSONObject("snapshot") ?: parsed)
        }
    }

    private data class CourseProject(val id: String, val name: String, val selected: Boolean)

    private fun showProjectChoice(projects: List<CourseProject>) {
        if (projects.size < 2 || isFinishing || isDestroyed) return
        val items = buildList {
            projects.forEach { project ->
                add(ActionSheet.Item(project.name, R.drawable.ic_nav_schedule, selected = project.selected) {
                    runWithProjects(listOf(project.id))
                })
            }
            add(ActionSheet.Item(projects.joinToString(" + ") { it.name }, R.drawable.ic_nav_schedule, group = 1) {
                runWithProjects(projects.map { it.id })
            })
        }
        ActionSheet(this, getString(R.string.eams_project_sheet_title), items).show()
    }

    private fun runWithProjects(projectIds: List<String>) {
        val currentUrl = binding.webView.url.orEmpty()
        if (!hostAllowed(currentUrl)) return
        val args = JSONObject().put("projectIds", JSONArray(projectIds)).toString()
        diagSession.recordEvent("projects_chosen", JSONObject().put("projectIds", JSONArray(projectIds)))
        binding.webView.evaluateJavascript("window.ZSJExport && window.ZSJExport.run($args)", null)
    }

    /** JS 桥：方法名需与注入脚本中的 window.ZSJBridge 调用一致（R8 已在 proguard 保留）。 */
    private inner class Bridge {
        @JavascriptInterface
        fun onSchedule(json: String) {
            runOnUiThread {
                if (examMode || !currentPageTrusted()) return@runOnUiThread
                cancelWatchdog()
                when {
                    json.isBlank() -> {
                        diagSession.recordOutcome("error", getString(R.string.eams_result_empty))
                        diagnosticFlow.showFailureDialog(
                            getString(R.string.eams_parse_failed_title),
                            getString(R.string.eams_result_empty)
                        )
                    }
                    json.length > MAX_BRIDGE_CHARS -> {
                        diagSession.recordOutcome("error", getString(R.string.eams_result_too_large))
                        diagnosticFlow.showFailureDialog(
                            getString(R.string.eams_parse_failed_title),
                            getString(R.string.eams_result_too_large)
                        )
                    }
                    else -> {
                        diagSession.recordOutcome("success")
                        deliver(json)
                    }
                }
            }
        }

        @JavascriptInterface
        fun onError(message: String) {
            runOnUiThread {
                if (examMode || !currentPageTrusted()) return@runOnUiThread
                cancelWatchdog()
                val reason = message.ifBlank { getString(R.string.eams_error_unknown) }
                diagSession.recordOutcome("error", reason)
                diagnosticFlow.showFailureDialog(
                    getString(R.string.eams_parse_failed_title),
                    getString(R.string.eams_parse_error, reason)
                )
            }
        }

        @JavascriptInterface
        fun onProjects(json: String) {
            runOnUiThread {
                if (examMode || !currentPageTrusted() || isFinishing || isDestroyed) return@runOnUiThread
                cancelWatchdog()
                AppToast.dismissLoading()
                val projects = runCatching {
                    val arr = JSONObject(json).optJSONArray("projects") ?: return@runCatching emptyList()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val id = obj.optString("id").trim()
                            val name = obj.optString("name").trim()
                            if (id.isNotBlank() && name.isNotBlank()) {
                                add(CourseProject(id, name, obj.optBoolean("selected", false)))
                            }
                        }
                    }
                }.getOrDefault(emptyList())
                if (projects.size < 2) return@runOnUiThread
                diagSession.recordEvent("projects_prompt", JSONObject().put("count", projects.size))
                showProjectChoice(projects)
            }
        }

        @JavascriptInterface
        fun onLog(message: String) {
            runOnUiThread {
                if (!currentPageTrusted()) return@runOnUiThread
                diagSession.recordEvent("js_log", JSONObject().put("message", message.take(200)))
                if (message == "start") {
                    Ui.toastLoading(this@EamsWebActivity, getString(R.string.eams_parsing))
                    startWatchdog()
                }
            }
        }

        @JavascriptInterface
        fun onDiagnostic(json: String) {
            runOnUiThread {
                if (!currentPageTrusted()) return@runOnUiThread
                if (json.isNotBlank() && json.length <= MAX_BRIDGE_CHARS) {
                    diagSession.setJsTrace(json)
                }
            }
        }
    }

    override fun onDestroy() {
        cancelWatchdog()
        cancelExamRequest()
        binding.webView.apply {
            stopLoading()
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_JSON = "json"
        internal const val EXTRA_COURSE_PAGE = "coursePage"
        internal const val EXTRA_SESSION_ONLY = "sessionOnly"
        const val EXTRA_EXAMS = "exams"
        const val EXTRA_EXAM_TERM = "examTerm"
        private const val STATE_EXAM_SELECTION = "examSelection"
        private const val EXAM_POLL_MS = 250L
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private const val MAX_BRIDGE_CHARS = 1_800_000
        private const val WATCHDOG_MS = 25_000L
    }
}
