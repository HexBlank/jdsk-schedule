package com.zhusijiao.app.ui.eams.automation

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 从当前已登录的教务页面读取学生姓名与学号（只读，失败静默返回 null）。 */
internal object EamsStudentProfileReader {
    data class Profile(val name: String, val number: String)

    suspend fun read(
        context: Context,
        view: WebView,
        page: String,
        allowed: () -> Boolean,
        timeoutMs: Long = 6_000L
    ): Profile? = withTimeoutOrNull(timeoutMs) {
        val script = context.assets.open("eams-student-profile.js").bufferedReader().use { it.readText() }
        val expected = JSONObject.quote(page)
        if (!allowed() || view.url != page) return@withTimeoutOrNull null
        view.evaluate("""
            (function () {
              if (location.href !== $expected) return;
              window.ZSJEamsProfile = null;
              ($script)($expected).then(function (profile) {
                window.ZSJEamsProfile = profile || {};
              }, function () { window.ZSJEamsProfile = {}; });
            })();
        """.trimIndent())
        while (allowed() && view.url == page) {
            delay(350)
            val answer = view.evaluate("location.href === $expected ? window.ZSJEamsProfile : null") as? JSONObject
            if (answer != null) {
                val number = answer.optString("number").trim()
                val name = answer.optString("name").trim()
                return@withTimeoutOrNull if (number.isNotBlank() || name.isNotBlank()) Profile(name, number) else null
            }
        }
        null
    }
}
