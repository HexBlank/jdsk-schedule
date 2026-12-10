package com.zhusijiao.app.ui.eams.automation

import android.view.ViewGroup
import android.webkit.WebView
import com.zhusijiao.app.data.ApiClient
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.domain.Course
import com.zhusijiao.app.domain.EamsParser
import com.zhusijiao.app.domain.ParsedSchedule
import com.zhusijiao.app.domain.Schedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class EamsAutoRefresh(
    private val host: ViewGroup,
    private val loginWhenNeeded: (suspend (WebView, String) -> Boolean?)? = null
) {
    sealed interface Result {
        data object NeedsLogin : Result
        data class Preview(val schedule: ParsedSchedule, val target: Schedule?) : Result
    }

    suspend fun check(): Result? {
        if (!EamsAutomation.checkDue()) return null
        return try {
            EamsAutomation.reloadPolicy()
            if (!EamsAutomation.canRefresh) return null
            EamsAutomation.recordCheck()
            val activeId = Prefs.activeScheduleId
            val session = EamsWebSession(host, { EamsAutomation.canRefresh }, loginWhenNeeded)
            val result = session.read(cachedTimeout = 8_000L, portalTimeout = 25_000L, readPage = ::fetchSchedule)
            if (result != null && EamsAutomation.canRefresh) EamsAutomation.reloadPolicy()
            if (!EamsAutomation.canRefresh || activeId != Prefs.activeScheduleId) return null
            when (result) {
                EamsWebSession.Result.NeedsLogin -> Result.NeedsLogin
                is EamsWebSession.Result.Data -> {
                    Prefs.eamsCoursePage = EamsSchoolPages.coursePage(result.page)
                    compare(result.value, activeId)
                }
                is EamsWebSession.Result.HttpFailure, null -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 自动刷新失败时保留当前课表，手动导入仍由原入口处理。
            null
        }
    }

    private suspend fun compare(json: JSONObject, activeId: String): Result.Preview? {
        val imported = withContext(Dispatchers.Default) { EamsParser.normalizeJsonPackage(json) }
        val target = if (activeId.isBlank()) null else ApiClient.listSchedules()
            .firstOrNull { it.id == activeId && it.isOwner }
        if (activeId != Prefs.activeScheduleId || !EamsAutomation.canRefresh) return null
        return if (target == null || EamsScheduleChange.hasChanges(target, imported)) {
            Result.Preview(imported, target)
        } else null
    }

    private suspend fun fetchSchedule(view: WebView, page: String): JSONObject? {
        val source = host.context.assets.open("eams-export.js").bufferedReader().use { it.readText() }
        val expected = JSONObject.quote(page)
        if (!EamsAutomation.canRefresh || view.url != page) return null
        view.evaluate("""
            (function () {
              if (location.href !== $expected) return;
              window.ZSJAutoRefresh = true;
              $source
              window.ZSJExport.requestScheduleData();
            })();
        """.trimIndent())
        while (EamsAutomation.canRefresh && view.url == page) {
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
            return if (result.optBoolean("error")) null else result
        }
        return null
    }

    private companion object {
        const val POLL_MS = 400L
    }
}

/** 对比学校能提供的内容，个人作息、课程颜色和手动调课由本机独立管理。 */
internal object EamsScheduleChange {
    fun hasChanges(current: Schedule, incoming: ParsedSchedule): Boolean {
        val oldTerm = current.eamsTerm
        val newTerm = incoming.eamsTerm
        return (oldTerm != null && newTerm != null && !oldTerm.matches(newTerm)) ||
            snapshot(current.courses) != snapshot(incoming.courses)
    }

    private fun snapshot(courses: List<Course>) = courses.groupingBy {
        it.copy(name = it.name.trim(), teacher = it.teacher.trim(), position = it.position.trim(),
            weeks = it.weeks.distinct().sorted(), id = "")
    }.eachCount()
}

