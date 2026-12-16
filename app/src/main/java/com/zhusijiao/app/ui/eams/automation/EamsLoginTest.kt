package com.zhusijiao.app.ui.eams.automation

import android.view.ViewGroup
import com.zhusijiao.app.data.Prefs

internal class EamsLoginTest(private val host: ViewGroup) {
    enum class Stage { CONNECTING, LOGGING_IN, READING_PROFILE }

    sealed interface Result {
        data class Profile(val name: String, val number: String, val submitted: Boolean) : Result
        data object Disabled : Result
        data object Failed : Result
        data object DifferentAccount : Result
        data object ProfileUnavailable : Result
    }

    suspend fun check(account: EamsCredentials.Account, onStage: ((Stage) -> Unit)? = null): Result {
        onStage?.invoke(Stage.CONNECTING)
        EamsAutomation.reloadPolicy()
        if (!EamsAutomation.loginAvailable) return Result.Disabled
        val login = EamsAutoLogin(host.context, account)
        val session = EamsWebSession(host, { EamsAutomation.loginAvailable }) { view, page ->
            onStage?.invoke(Stage.LOGGING_IN)
            login.submitIfReady(view, page) { EamsAutomation.loginAvailable }
        }
        val result = session.testLogin { view, page ->
            onStage?.invoke(Stage.READING_PROFILE)
            EamsStudentProfileReader.read(host.context, view, page, { EamsAutomation.loginAvailable }, timeoutMs = 15_000L)
        }
        if (!EamsAutomation.loginAvailable) return Result.Disabled
        if (result !is EamsWebSession.Result.Data) return Result.Failed
        val profile = result.value
        val number = profile.number
        if (number.isBlank()) return Result.ProfileUnavailable
        if (!number.equals(account.username, ignoreCase = true)) return Result.DifferentAccount
        Prefs.eamsCoursePage = EamsSchoolPages.coursePage(result.page)
        EamsAutomation.recordStudentProfile(profile.name, number)
        return Result.Profile(profile.name, number, login.submitted)
    }
}
