package com.zhusijiao.app.ui.eams.automation

import android.content.Context
import android.os.SystemClock
import com.zhusijiao.app.AppConfig
import com.zhusijiao.app.BuildConfig
import com.zhusijiao.app.MainApplication
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** 教务工具独立授权。手动教务导入无需读取这里的配置。 */
internal object EamsAutomation {
    private const val LEASE_MS = 5 * 60_000L
    private const val AUTO_DEBOUNCE_MS = 8_000L
    private const val AUTO_REFRESH = "autoRefresh"
    private const val AUTO_LOGIN = "autoLogin"
    private const val FREE_ROOMS = "freeClassrooms"
    private const val LAST_CHECK = "lastCheck"
    private const val LAST_SYNC_AT = "lastSyncAt"
    private const val LOGIN_STATE = "loginState"
    private const val STUDENT_NAME = "studentName"
    private const val STUDENT_NUMBER = "studentNumber"
    private const val HIDE_STUDENT_INFO = "hideStudentInfo"

    enum class LoginState { NONE, LOGGED_IN, NEEDS_LOGIN }

    private val prefs by lazy {
        MainApplication.appContext.getSharedPreferences("eams_automation", Context.MODE_PRIVATE)
    }
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS).build()
    }
    private val policyLock = Mutex()
    private var policy = Policy()

    private data class Policy(
        val refresh: Boolean = false,
        val login: Boolean = false,
        val freeRooms: Boolean = false,
        val until: Long = 0
    ) {
        val live: Boolean get() = SystemClock.elapsedRealtime() < until
    }

    var autoRefresh: Boolean
        get() = prefs.getBoolean(AUTO_REFRESH, false)
        set(value) { prefs.edit().putBoolean(AUTO_REFRESH, value).remove(LAST_CHECK).apply() }

    var autoLogin: Boolean
        get() = prefs.getBoolean(AUTO_LOGIN, false)
        set(value) { prefs.edit().putBoolean(AUTO_LOGIN, value).apply() }

    var hideStudentInfo: Boolean
        get() = prefs.getBoolean(HIDE_STUDENT_INFO, false)
        set(value) { prefs.edit().putBoolean(HIDE_STUDENT_INFO, value).apply() }

    val studentName: String get() = prefs.getString(STUDENT_NAME, "").orEmpty()
    val studentNumber: String get() = prefs.getString(STUDENT_NUMBER, "").orEmpty()
    val hasStudentProfile: Boolean get() = studentName.isNotBlank() || studentNumber.isNotBlank()
    val lastSyncAt: Long get() = prefs.getLong(LAST_SYNC_AT, 0L)
    val loginState: LoginState
        get() = runCatching {
            LoginState.valueOf(prefs.getString(LOGIN_STATE, LoginState.NONE.name) ?: LoginState.NONE.name)
        }.getOrDefault(LoginState.NONE)

    fun recordStudentProfile(name: String, number: String) {
        prefs.edit()
            .putString(STUDENT_NAME, name.trim())
            .putString(STUDENT_NUMBER, number.trim())
            .putString(LOGIN_STATE, LoginState.LOGGED_IN.name)
            .apply()
    }

    fun clearStudentProfile() {
        prefs.edit()
            .remove(STUDENT_NAME)
            .remove(STUDENT_NUMBER)
            .putString(LOGIN_STATE, LoginState.NONE.name)
            .apply()
    }

    fun recordSyncSuccess() {
        prefs.edit()
            .putLong(LAST_SYNC_AT, System.currentTimeMillis())
            .putString(LOGIN_STATE, LoginState.LOGGED_IN.name)
            .apply()
    }

    fun recordNeedsLogin() {
        prefs.edit()
            .putString(LOGIN_STATE, LoginState.NEEDS_LOGIN.name)
            .apply()
    }

    val refreshAvailable: Boolean get() = policy.live && policy.refresh
    val loginAvailable: Boolean get() = policy.live && policy.login
    val freeRoomsAvailable: Boolean get() = policy.live && policy.freeRooms
    val canRefresh: Boolean get() = autoRefresh && refreshAvailable
    val canLogIn: Boolean get() = autoLogin && loginAvailable

    /** 每次打开首页均自动触发同步，仅做短时防抖避免同一次打开内切页反复触发。 */
    fun checkDue(): Boolean = autoRefresh &&
        System.currentTimeMillis() - prefs.getLong(LAST_CHECK, 0) !in 0 until AUTO_DEBOUNCE_MS

    fun recordCheck() = prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()

    fun clearLocalSettings() = prefs.edit().clear().apply()

    // 始终向安装包内置的分发服务器取开关。用户指定的数据服务器和更新通道不参与授权。
    suspend fun reloadPolicy(ifExpired: Boolean = false) = policyLock.withLock {
        if (ifExpired && policy.live) return@withLock
        val url = "${AppConfig.API_BASE_URL.trimEnd('/')}/app/eams-automation.json".toHttpUrlOrNull()
        if (url == null || !url.isHttps) {
            policy = Policy()
            return@withLock
        }
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
        val response = suspendCancellableCoroutine<Policy?> { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                override fun onResponse(call: Call, response: Response) {
                    val loaded = response.use {
                        try {
                            val flags = if (it.isSuccessful) {
                                val body = it.peekBody(2048).string()
                                runCatching { JSONObject(body) }.getOrNull()
                            } else null
                            // 仅在接口尚未上线时使用安装包内的短期测试授权，服务器显式关闭仍然生效。
                            val previewMs = if (it.code == 404) {
                                (BuildConfig.EAMS_PREVIEW_UNTIL - System.currentTimeMillis()).coerceAtLeast(0)
                            } else 0L
                            val preview = previewMs > 0L
                            val duration = if (preview) minOf(previewMs, LEASE_MS) else LEASE_MS
                            Policy(
                                refresh = flags?.opt(AUTO_REFRESH) == true || preview,
                                login = flags?.opt(AUTO_LOGIN) == true || preview,
                                freeRooms = flags?.opt(FREE_ROOMS) == true || preview,
                                until = SystemClock.elapsedRealtime() + duration
                            )
                        } catch (_: IOException) {
                            null
                        }
                    }
                    continuation.resume(loaded)
                }
            })
        }
        // 网络故障仅可沿用有效期内的开关。接口撤下、返回错误或数据异常立即停用。
        if (response != null) policy = response
    }
}
