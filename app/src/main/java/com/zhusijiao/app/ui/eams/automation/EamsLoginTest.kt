package com.zhusijiao.app.ui.eams.automation

import android.view.ViewGroup
import android.webkit.WebView
import com.zhusijiao.app.data.Prefs
import kotlinx.coroutines.delay
import org.json.JSONObject

internal class EamsLoginTest(private val host: ViewGroup) {
    sealed interface Result {
        data class Profile(val name: String, val number: String, val submitted: Boolean) : Result
        data object Disabled : Result
        data object Failed : Result
        data object DifferentAccount : Result
        data object ProfileUnavailable : Result
    }

    suspend fun check(account: EamsCredentials.Account): Result {
        EamsAutomation.reloadPolicy()
        if (!EamsAutomation.loginAvailable) return Result.Disabled
        val login = EamsAutoLogin(host.context, account)
        val session = EamsWebSession(host, { EamsAutomation.loginAvailable }) { view, page ->
            login.submitIfReady(view, page) { EamsAutomation.loginAvailable }
        }
        val result = session.testLogin(::readProfile)
        if (!EamsAutomation.loginAvailable) return Result.Disabled
        if (result !is EamsWebSession.Result.Data) return Result.Failed
        val data = result.value
        val number = data.optString("number")
        if (number.isBlank()) return Result.ProfileUnavailable
        if (!number.equals(account.username, ignoreCase = true)) return Result.DifferentAccount
        Prefs.eamsCoursePage = EamsSchoolPages.coursePage(result.page)
        return Result.Profile(data.getString("name"), number, login.submitted)
    }

    private suspend fun readProfile(view: WebView, page: String): JSONObject? {
        val script = host.context.assets.open("eams-student-profile.js").bufferedReader().use { it.readText() }
        val expected = JSONObject.quote(page)
        view.evaluate("""
            (function () {
              if (location.href !== $expected) return;
              window.ZSJEamsProfile = null;
              ($script)($expected).then(function (profile) {
                window.ZSJEamsProfile = profile || {};
              }, function () { window.ZSJEamsProfile = {}; });
            })();
        """.trimIndent())
        while (EamsAutomation.loginAvailable && view.url == page) {
            delay(400)
            val answer = view.evaluate("location.href === $expected ? window.ZSJEamsProfile : null") as? JSONObject
            if (answer != null) return answer
        }
        return null
    }
}
