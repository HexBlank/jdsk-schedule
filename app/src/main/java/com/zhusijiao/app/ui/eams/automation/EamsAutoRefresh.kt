package com.zhusijiao.app.ui.eams.automation

import android.view.ViewGroup
import android.webkit.WebView
import com.zhusijiao.app.data.ApiClient
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.data.SyncLog
import com.zhusijiao.app.domain.Course
import com.zhusijiao.app.domain.EamsParser
import com.zhusijiao.app.domain.ParsedSchedule
import com.zhusijiao.app.domain.Schedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class EamsAutoRefresh(private val host: ViewGroup) {
    enum class Stage { CONNECTING, LOGGING_IN, READING, COMPARING }

    sealed interface Result {
        data object NeedsLogin : Result
        data object ChooseProjects : Result
        data object Unchanged : Result
        data object Unavailable : Result
        data object Failed : Result
        data class Preview(val schedule: ParsedSchedule, val target: Schedule?) : Result
    }

    suspend fun check(
        manual: Boolean = false,
        targetScheduleId: String? = null,
        onStage: ((Stage) -> Unit)? = null
    ): Result? = checkLock.withLock {
        if (!manual && !EamsAutomation.checkDue()) return@withLock null
        val allowed = { if (manual) EamsAutomation.refreshAvailable else EamsAutomation.canRefresh }
        log(if (manual) "立即同步" else "开始自动刷新")
        onStage?.invoke(Stage.CONNECTING)
        val result = try {
            read(
                allowed = allowed,
                portalTimeout = if (manual) 40_000L else 25_000L,
                targetScheduleId = targetScheduleId,
                onStage = onStage
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.Failed
        }
        when (result) {
            Result.NeedsLogin -> EamsAutomation.recordNeedsLogin()
            Result.Unchanged, is Result.Preview -> EamsAutomation.recordSyncSuccess()
            else -> Unit
        }
        log(when (result) {
            Result.NeedsLogin -> "需要登录教务"
            Result.ChooseProjects -> "需要选择培养项目"
            Result.Unchanged -> "课表无变化"
            Result.Unavailable -> "教务同步未开放"
            Result.Failed -> "课表读取失败"
            is Result.Preview -> "已读取课表，等待预览"
        })
        result
    }

    private suspend fun read(
        allowed: () -> Boolean,
        portalTimeout: Long,
        targetScheduleId: String?,
        onStage: ((Stage) -> Unit)?
    ): Result {
        EamsAutomation.reloadPolicy()
        if (!allowed()) return Result.Unavailable
        EamsAutomation.recordCheck()
        val pinnedTarget = targetScheduleId?.takeIf { it.isNotBlank() }
        val activeId = pinnedTarget ?: Prefs.activeScheduleId
        val login = EamsAutoLogin(host.context)
        val session = EamsWebSession(host, allowed) { view, page ->
            onStage?.invoke(Stage.LOGGING_IN)
            login.submitIfReady(view, page, allowed)
        }
        val result = session.read(cachedTimeout = 8_000L, portalTimeout = portalTimeout, trace = ::log) { view, page ->
            onStage?.invoke(Stage.READING)
            if (login.submitted || !EamsAutomation.hasStudentProfile) {
                runCatching {
                    EamsStudentProfileReader.read(host.context, view, page, allowed, timeoutMs = 4_500L)
                }.getOrNull()?.let { EamsAutomation.recordStudentProfile(it.name, it.number) }
            }
            fetchSchedule(view, page, allowed)
        }
        if (result != null && allowed()) EamsAutomation.reloadPolicy()
        if (!allowed()) return Result.Unavailable
        if (pinnedTarget == null && activeId != Prefs.activeScheduleId) return Result.Failed
        return when (result) {
            EamsWebSession.Result.NeedsLogin -> Result.NeedsLogin
            is EamsWebSession.Result.Data -> {
                Prefs.eamsCoursePage = EamsSchoolPages.coursePage(result.page)
                if (result.value.optString("code") == "multiple_projects") Result.ChooseProjects
                else {
                    onStage?.invoke(Stage.COMPARING)
                    compare(result.value, activeId, followActive = pinnedTarget == null, allowed = allowed)
                }
            }
            is EamsWebSession.Result.HttpFailure, null -> Result.Failed
        }
    }

    private suspend fun compare(
        json: JSONObject,
        targetId: String,
        followActive: Boolean,
        allowed: () -> Boolean
    ): Result {
        val imported = withContext(Dispatchers.Default) { EamsParser.normalizeJsonPackage(json) }
        val target = if (targetId.isBlank()) null else ApiClient.listSchedules()
            .firstOrNull { it.id == targetId && it.isOwner }
        if (!allowed()) return Result.Unavailable
        if (followActive && targetId != Prefs.activeScheduleId) return Result.Failed
        return if (target == null || EamsScheduleChange.hasChanges(target, imported)) {
            Result.Preview(imported, target)
        } else Result.Unchanged
    }

    private suspend fun fetchSchedule(view: WebView, page: String, allowed: () -> Boolean): JSONObject? {
        val source = host.context.assets.open("eams-export.js").bufferedReader().use { it.readText() }
        val expected = JSONObject.quote(page)
        if (!allowed() || view.url != page) return null
        view.evaluate("""
            (function () {
              if (location.href !== $expected) return;
              window.ZSJAutoRefresh = true;
              $source
              window.ZSJExport.requestScheduleData();
            })();
        """.trimIndent())
        while (allowed() && view.url == page) {
            delay(POLL_MS)
            val result = view.evaluate("""
                (function () {
                  if (location.href !== $expected) return {error: true};
                  var result = window.ZSJScheduleRequest && window.ZSJScheduleRequest.result;
                  if (!result) return null;
                  var text = JSON.stringify(result);
                  return text.length <= 1800000 ? result : {error: true};
                })();
            """.trimIndent()) as? JSONObject ?: continue
            return result.takeIf { !it.optBoolean("error") || it.optString("code") == "multiple_projects" }
        }
        return null
    }

    private fun log(message: String) = SyncLog.log("教务同步", message)

    private companion object {
        const val POLL_MS = 400L
        val checkLock = Mutex()
    }
}

/** 对比学校能提供的内容（含多位教师顺序无关归一化），与差异对比抽屉共享单一判定逻辑。 */
internal object EamsScheduleChange {
    fun hasChanges(current: Schedule, incoming: ParsedSchedule): Boolean =
        com.zhusijiao.app.domain.EamsScheduleDiff.compare(current, incoming).hasChanges
}

