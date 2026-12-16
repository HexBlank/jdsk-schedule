package com.zhusijiao.app.ui.eams.rooms

import android.view.ViewGroup
import android.webkit.WebView
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.data.SyncLog
import com.zhusijiao.app.ui.eams.automation.EamsAutoLogin
import com.zhusijiao.app.ui.eams.automation.EamsAutomation
import com.zhusijiao.app.ui.eams.automation.EamsHttpPage
import com.zhusijiao.app.ui.eams.automation.EamsSchoolPages
import com.zhusijiao.app.ui.eams.automation.EamsWebSession
import com.zhusijiao.app.ui.eams.automation.evaluate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class EamsFreeRoomReader(private val host: ViewGroup) {
    sealed interface Reading {
        data class Choices(val options: Map<FreeRoomField, List<FreeRoomOption>>) : Reading
        data class ChangedChoices(val options: Map<FreeRoomField, List<FreeRoomOption>>) : Reading
        data class Rooms(val snapshot: FreeRoomSnapshot) : Reading
        data class SessionExpired(val beforeQuery: Boolean) : Reading
        data class HttpFailure(val failure: EamsWebSession.Result.HttpFailure) : Reading
        data object Busy : Reading
        data object Failed : Reading
    }

    private val login = EamsAutoLogin(host.context)
    private val source by lazy { host.context.assets.open("eams-free-rooms.js").bufferedReader().use { it.readText() } }
    private val projectSource by lazy { host.context.assets.open("eams-export.js").bufferedReader().use { it.readText() } }

    suspend fun read(query: FreeRoomQuery?): EamsWebSession.Result<Reading>? {
        require(query == null || query.hasCampus)
        val session = EamsWebSession(host, { EamsAutomation.freeRoomsAvailable }) { view, page ->
            val submitted = login.submitIfReady(view, page) { EamsAutomation.freeRoomsAvailable }
            if (submitted == true) log("已提交网页登录")
            if (submitted == false) log("网页登录需要用户接手")
            submitted
        }
        val result = session.read(cachedTimeout = 24_000L, portalTimeout = 35_000L,
            fallbackAfterRead = query == null, trace = ::log,
            recoverAfterRead = { it is Reading.SessionExpired && it.beforeQuery }) { view, page ->
            readPage(view, page, query)
        }
        if (result is EamsWebSession.Result.Data &&
            (result.value is Reading.Choices || result.value is Reading.ChangedChoices || result.value is Reading.Rooms)) {
            Prefs.eamsCoursePage = EamsSchoolPages.coursePage(result.page)
        }
        return result
    }

    private suspend fun readPage(view: WebView, page: String, query: FreeRoomQuery?): Reading? {
        val expected = JSONObject.quote(page)
        view.evaluate("""
            (function () {
              if (location.href !== $expected) return;
              window.ZSJHeadless = true;
              $projectSource
              var state = {events: [], result: null};
              window.ZSJFreeRooms = state;
              ($source)($expected, ${query?.toJson()}, function (phase, status) {
                state.events.push({phase: phase, status: status});
              }, window.ZSJExport.prepareDefaultProject).then(function (result) {
                state.result = result;
              }, function () { state.result = {error: 'script'}; });
            })();
        """.trimIndent())
        var loggedEvents = 0
        while (EamsAutomation.freeRoomsAvailable && view.url == page) {
            delay(400)
            val state = view.evaluate("""
                (function () {
                  if (location.href !== $expected) return {result: {error: 'page_changed'}};
                  var state = window.ZSJFreeRooms;
                  if (!state || !state.result || JSON.stringify(state.result).length <= 1800000) return state;
                  return {events: state.events, result: {error: 'result_size'}};
                })();
            """.trimIndent()) as? JSONObject ?: continue
            val events = state.optJSONArray("events")
            if (events != null) {
                for (index in loggedEvents until events.length()) {
                    val event = events.optJSONObject(index) ?: continue
                    val phase = event.optString("phase")
                    val status = event.optInt("status")
                    if (status in 100..599) {
                        when (phase) {
                            "form_status" -> log("筛选接口 GET HTTP $status")
                            "results_status" -> log("查询接口 POST HTTP $status")
                        }
                    } else steps[phase]?.let(::log)
                }
                loggedEvents = events.length()
            }
            val result = state.optJSONObject("result") ?: continue
            val error = result.optString("error")
            if (error.isNotEmpty()) {
                val beforeQuery = result.optString("stage") == "form"
                return when (error) {
                    "http" -> {
                        val status = result.optInt("status")
                        val pageType = if (beforeQuery) EamsHttpPage.CLASSROOM_FORM else EamsHttpPage.CLASSROOM_RESULTS
                        if (status in 400..599) Reading.HttpFailure(EamsWebSession.Result.HttpFailure(pageType, status))
                        else Reading.Failed
                    }
                    "session" -> Reading.SessionExpired(beforeQuery)
                    "busy" -> Reading.Busy
                    "filter_changed" -> Reading.ChangedChoices(FreeRoomSnapshot.readChoices(result))
                    else -> {
                        log(errors[error] ?: "未识别的教务脚本错误")
                        if (query == null && error == "page_changed") null else Reading.Failed
                    }
                }
            }
            return withContext(Dispatchers.Default) {
                if (query == null) Reading.Choices(FreeRoomSnapshot.readChoices(result))
                else Reading.Rooms(FreeRoomSnapshot.fromJson(result))
            }
        }
        log("教务页面已跳转或权限已停止")
        return null
    }

    companion object {
        const val LOG_EVENT = "空闲教室"

        fun log(message: String) = SyncLog.log(LOG_EVENT, message)

        private val steps = mapOf(
            "requesting_form" to "正在请求学校筛选接口",
            "retrying_form" to "正在重试筛选接口",
            "project_missing" to "教务会话未选择培养项目",
            "project_ready" to "已初始化学校默认培养项目",
            "reading_options" to "正在读取学校筛选项",
            "requesting_results" to "正在提交所选条件",
            "next_page" to "正在读取教室结果下一页"
        )
        private val errors = mapOf(
            "page_changed" to "读取时教务页面已跳转",
            "network" to "教务接口连接失败",
            "project_unavailable" to "无法初始化学校默认培养项目",
            "form_action" to "学校查询表单地址或方法不匹配",
            "form_fields" to "学校查询表单字段不匹配",
            "campus_required" to "校区未选定，未提交学校查询",
            "campus_unavailable" to "学校表单没有可读的校区选项",
            "result_layout" to "学校教室结果表格格式不匹配",
            "pagination" to "学校结果分页数量不匹配",
            "result_size" to "学校返回结果超过读取上限",
            "script" to "教务脚本执行失败"
        )
    }
}
