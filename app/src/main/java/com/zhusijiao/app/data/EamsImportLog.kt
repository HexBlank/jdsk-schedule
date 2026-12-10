package com.zhusijiao.app.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.WebView
import androidx.core.content.FileProvider
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.BuildConfig
import com.zhusijiao.app.MainApplication
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 教务导入诊断日志：
 * - 采集单次导入期间的原生 WebView 导航/错误事件 + JS 侧请求/原始 HTML/解析中间状态；
 * - 绝不采集账号密码、Cookie 值、JWT；
 * - 支持上报后端（返回唯一编号，且记录已上报编号以便用户随时删除）与本地导出分享（断网可用）。
 */
object EamsImportLog {

    data class UploadedRecord(
        val id: String,
        val createdAt: String,
        val errorMessage: String
    )

    private const val MAX_EVENTS = 120
    private const val MAX_UPLOADED = 20
    private const val MAX_JSON_CHARS = 1_650_000

    private val fileLock = Any()

    class Session(private val examMode: Boolean) {
        private val lock = Any()
        private val startedAt = isoNow()
        private val events = mutableListOf<JSONObject>()
        private var desktopMode = false
        private var currentUrl = ""
        private var lastStatus = "manual"
        private var lastError = ""
        private var jsTrace: JSONObject? = null

        fun setDesktopMode(enabled: Boolean) = synchronized(lock) {
            desktopMode = enabled
            addEventLocked("mode_changed", JSONObject().put("desktopMode", enabled))
        }

        fun setCurrentUrl(url: String) = synchronized(lock) {
            currentUrl = sanitizeUrl(url)
        }

        fun recordEvent(type: String, detail: JSONObject? = null) = synchronized(lock) {
            addEventLocked(type, detail)
        }

        fun recordOutcome(status: String, errorMessage: String = "") = synchronized(lock) {
            lastStatus = status
            lastError = errorMessage
            addEventLocked(
                "outcome",
                JSONObject().put("status", status).put("error", errorMessage)
            )
        }

        fun setJsTrace(rawJson: String) {
            val parsed = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
            synchronized(lock) {
                jsTrace = parsed
                val st = parsed.optString("status")
                if (st.isNotBlank()) lastStatus = st
                val err = parsed.optString("errorMessage")
                if (err.isNotBlank()) lastError = err
                addEventLocked(
                    "js_trace_received",
                    JSONObject()
                        .put("kind", parsed.optString("kind"))
                        .put("status", st)
                        .put("requests", parsed.optJSONArray("requests")?.length() ?: 0)
                        .put("error", err)
                )
            }
        }

        fun buildPayload(
            liveSnapshot: JSONObject? = null,
            webView: WebView? = null
        ): JSONObject {
            val env = JSONObject()
                .put("appVersion", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                .put("android", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("webView", webViewVersion(webView))
                .put("apiBase", if (AppConfig.isLocalMode) "local" else AppConfig.apiBase)
                .put("portalUrl", AppConfig.EAMS_PORTAL_URL)
                .put("examMode", examMode)
                .put("desktopMode", synchronized(lock) { desktopMode })

            val payload = synchronized(lock) {
                val arr = JSONArray()
                events.forEach { arr.put(it) }
                JSONObject()
                    .put("format", "zhusijiao-eams-diagnostic")
                    .put("version", 1)
                    .put("kind", if (examMode) "exam" else "course")
                    .put("status", lastStatus)
                    .put("errorMessage", lastError)
                    .put("startedAt", startedAt)
                    .put("exportedAt", isoNow())
                    .put("currentUrl", currentUrl)
                    .put("env", env)
                    .put("nativeEvents", arr)
                    .apply {
                        jsTrace?.let { put("jsTrace", it) }
                        liveSnapshot?.let { put("liveSnapshot", it) }
                    }
            }
            return fitSizeLimit(payload)
        }

        private fun addEventLocked(type: String, detail: JSONObject?) {
            if (events.size >= MAX_EVENTS) events.removeAt(0)
            val obj = JSONObject()
                .put("time", isoNow())
                .put("type", type)
            if (detail != null) obj.put("detail", detail)
            events.add(obj)
        }
    }

    /** 保存最近一次导出的原始日志到本机（覆盖写，不堆积）。 */
    fun saveLastLocally(payload: JSONObject) = synchronized(fileLock) {
        runCatching {
            val f = lastLogFile()
            f.parentFile?.mkdirs()
            f.writeText(payload.toString(2), Charsets.UTF_8)
        }
    }

    fun hasLastLog(): Boolean = synchronized(fileLock) { lastLogFile().exists() }

    /** 读取最近一次落盘的教务导入诊断日志；不存在或损坏返回 null。 */
    fun loadLastLocally(): JSONObject? = synchronized(fileLock) {
        val f = lastLogFile()
        if (!f.exists()) return null
        runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /** 写入缓存目录并调起系统分享（复用 FileProvider 的 export/ 路径，断网也可用）。 */
    fun shareAsFile(context: Context, payload: JSONObject) {
        saveLastLocally(payload)
        val dir = File(context.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.filter { it.name.startsWith("eams-import-log-") }?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "eams-import-log-$stamp.json")
        file.writeText(payload.toString(2), Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }

    fun listUploaded(): List<UploadedRecord> = synchronized(fileLock) {
        val file = uploadedFile()
        if (!file.exists()) return emptyList()
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                val id = obj.optString("id")
                if (id.isBlank()) null
                else UploadedRecord(
                    id = id,
                    createdAt = obj.optString("createdAt"),
                    errorMessage = obj.optString("errorMessage")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveUploaded(record: UploadedRecord) = synchronized(fileLock) {
        val current = listUploaded().filterNot { it.id == record.id }
        val next = (listOf(record) + current).take(MAX_UPLOADED)
        writeUploadedLocked(next)
    }

    fun removeUploaded(id: String) = synchronized(fileLock) {
        val next = listUploaded().filterNot { it.id == id }
        writeUploadedLocked(next)
    }

    /** 去除 URL 查询串中的常见敏感凭据参数（ticket/token/password），保留路径与普通查询参数。 */
    fun sanitizeUrl(raw: String): String {
        if (raw.isBlank()) return ""
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return raw.take(300)
        val query = uri.encodedQuery ?: return raw
        val sensitive = setOf("password", "pwd", "passwd", "token", "ticket", "st", "access_token", "session", "jsessionid")
        val cleaned = query.split("&").joinToString("&") { part ->
            val eq = part.indexOf('=')
            val key = (if (eq >= 0) part.substring(0, eq) else part).lowercase(Locale.US)
            if (key in sensitive) "${if (eq >= 0) part.substring(0, eq) else part}=***" else part
        }
        return uri.buildUpon().encodedQuery(cleaned).build().toString()
    }

    private fun writeUploadedLocked(items: List<UploadedRecord>) {
        runCatching {
            val arr = JSONArray()
            items.forEach { r ->
                arr.put(
                    JSONObject()
                        .put("id", r.id)
                        .put("createdAt", r.createdAt)
                        .put("errorMessage", r.errorMessage)
                )
            }
            val f = uploadedFile()
            f.parentFile?.mkdirs()
            f.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    /** 若整份诊断 JSON 接近上传上限，按优先级裁减页面大 HTML，尽量保留请求响应体。 */
    private fun fitSizeLimit(payload: JSONObject): JSONObject {
        if (payload.toString().length <= MAX_JSON_CHARS) return payload
        val copy = JSONObject(payload.toString())
        copy.optJSONObject("liveSnapshot")?.let { trimSnapshotHtml(it, 60_000) }
        copy.optJSONObject("jsTrace")?.optJSONObject("page")?.let { trimSnapshotHtml(it, 60_000) }
        if (copy.toString().length <= MAX_JSON_CHARS) return copy
        copy.optJSONObject("jsTrace")?.optJSONArray("requests")?.let { reqs ->
            for (i in 0 until reqs.length()) {
                val r = reqs.optJSONObject(i) ?: continue
                val text = r.optString("responseText")
                if (text.length > 200_000) {
                    r.put("responseText", text.take(200_000))
                    r.put("responseTruncated", true)
                }
            }
        }
        return copy
    }

    private fun trimSnapshotHtml(snapshot: JSONObject, maxChars: Int) {
        val html = snapshot.optString("documentHtml")
        if (html.length > maxChars) {
            snapshot.put("documentHtml", html.take(maxChars))
            snapshot.put("documentHtmlTruncated", true)
        }
        val frames = snapshot.optJSONArray("frames") ?: return
        for (i in 0 until frames.length()) {
            val f = frames.optJSONObject(i) ?: continue
            val fHtml = f.optString("html")
            if (fHtml.length > maxChars / 2) {
                f.put("html", fHtml.take(maxChars / 2))
                f.put("htmlTruncated", true)
            }
        }
    }

    private fun webViewVersion(webView: WebView?): String {
        val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
        } else null
        return if (pkg != null) "${pkg.packageName} ${pkg.versionName}"
        else webView?.settings?.userAgentString?.take(120).orEmpty()
    }

    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    private fun lastLogFile() = File(MainApplication.appContext.filesDir, "diagnostics/eams_import_last.json")
    private fun uploadedFile() = File(MainApplication.appContext.filesDir, "diagnostics/uploaded_ids.json")
}
