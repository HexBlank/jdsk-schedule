package com.zhusijiao.app.ui.eams.automation

import android.content.Context
import android.os.SystemClock
import com.zhusijiao.app.AppConfig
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

/** 教务辅助功能远程策略：默认全部开启，仅当服务端明确返回 false 时关闭。 */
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
        val refresh: Boolean = true,
        val login: Boolean = true,
        val freeRooms: Boolean = true,
        val checkedUntil: Long = 0L
    ) {
        val fresh: Boolean get() = SystemClock.elapsedRealtime() < checkedUntil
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

    val refreshAvailable: Boolean get() = policy.refresh
    val loginAvailable: Boolean get() = policy.login
    val freeRoomsAvailable: Boolean get() = policy.freeRooms
    val canRefresh: Boolean get() = autoRefresh && refreshAvailable
    val canLogIn: Boolean get() = autoLogin && loginAvailable

    /** 每次打开首页均自动触发同步，仅做短时防抖避免同一次打开内切页反复触发。 */
    fun checkDue(): Boolean = autoRefresh &&
        System.currentTimeMillis() - prefs.getLong(LAST_CHECK, 0) !in 0 until AUTO_DEBOUNCE_MS

    fun recordCheck() = prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()

    fun clearLocalSettings() = prefs.edit().clear().apply()

    // 向内置分发服务器拉取远程关闭开关：默认全部开启，仅当服务端明确返回 false 时关闭。
    suspend fun reloadPolicy(ifExpired: Boolean = false) = policyLock.withLock {
        if (ifExpired && policy.fresh) return@withLock
        val url = "${AppConfig.API_BASE_URL.trimEnd('/')}/app/eams-automation.json".toHttpUrlOrNull()
        if (url == null || !url.isHttps) {
            policy = Policy(checkedUntil = SystemClock.elapsedRealtime() + LEASE_MS)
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
                            Policy(
                                refresh = flags?.opt(AUTO_REFRESH) != false,
                                login = flags?.opt(AUTO_LOGIN) != false,
                                freeRooms = flags?.opt(FREE_ROOMS) != false,
                                checkedUntil = SystemClock.elapsedRealtime() + LEASE_MS
                            )
                        } catch (_: IOException) {
                            null
                        }
                    }
                    continuation.resume(loaded)
                }
            })
        }
        // 网络失败时保持当前策略（默认开启）；仅服务端明确返回 false 才关闭对应功能。
        if (response != null) policy = response
    }
}
