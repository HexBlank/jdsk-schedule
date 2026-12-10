package com.zhusijiao.app.ui.eams.automation

internal enum class EamsHttpPage(val label: String) {
    LOGIN("学校登录页"),
    PORTAL("学校门户"),
    ENTRY("教务入口"),
    HOME("教务主页"),
    CLASSROOM_FORM("空闲教室表单"),
    CLASSROOM_RESULTS("空闲教室结果"),
    EAMS("教务页面"),
    SCHOOL("学校页面");

    fun canRetryHome(method: String, status: Int): Boolean =
        (this == ENTRY || this == HOME) && method == "GET" &&
            status in 500..504 && status != 501

    companion object {
        fun fromPath(path: String): EamsHttpPage {
            if (path.endsWith("/cas/login")) return LOGIN
            val eamsIndex = path.indexOf("/eams/")
            if (path.endsWith("/eams")) return ENTRY
            if (eamsIndex < 0) return PORTAL
            val action = path.substring(eamsIndex + "/eams/".length)
            return when (action) {
                "" -> ENTRY
                "homeExt.action", "homeExt!main.action" -> HOME
                "classroom/apply/free.action" -> CLASSROOM_FORM
                "classroom/apply/free!search.action" -> CLASSROOM_RESULTS
                else -> if (action.substringAfterLast('/').startsWith("login", ignoreCase = true)) ENTRY else EAMS
            }
        }
    }
}
