package com.zhusijiao.app.domain

import org.json.JSONArray
import org.json.JSONObject

/** 学年和第几学期是显示值，项目和学期的数字 ID 才能用于匹配。 */
data class EamsTerm(val projectId: String, val semesterId: String, val label: String = "") {
    fun matches(other: EamsTerm): Boolean = projectId == other.projectId && semesterId == other.semesterId

    fun toJson(): JSONObject = JSONObject()
        .put("projectId", projectId)
        .put("semesterId", semesterId)
        .put("label", label)

    companion object {
        private val idPattern = Regex("[0-9]{1,12}")

        fun fromJson(json: JSONObject?): EamsTerm? {
            json ?: return null
            val project = json.optString("projectId")
            val semester = json.optString("semesterId")
            if (!idPattern.matches(project) || !idPattern.matches(semester)) return null
            return EamsTerm(project, semester, json.optString("label").take(40))
        }
    }
}

data class EamsExam(
    val batch: String,
    val courseNumber: String,
    val courseName: String,
    val category: String,
    val date: String,
    val startTime: String,
    val endTime: String,
    val position: String,
    val seat: String
) {
    val timeText: String get() = "$startTime–$endTime"

    fun toJson(): JSONObject = JSONObject()
        .put("batch", batch)
        .put("courseNumber", courseNumber)
        .put("courseName", courseName)
        .put("category", category)
        .put("date", date)
        .put("startTime", startTime)
        .put("endTime", endTime)
        .put("position", position)
        .put("seat", seat)

    companion object {
        private val timePattern = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

        fun fromJson(json: JSONObject): EamsExam {
            val date = json.getString("date")
            val start = json.getString("startTime")
            val end = json.getString("endTime")
            val name = json.getString("courseName").trim()
            require(name.isNotEmpty() && DateUtils.isValidLocalDate(date) &&
                timePattern.matches(start) && timePattern.matches(end) && start < end) { "考试时间或课程无效" }
            return EamsExam(
                json.optString("batch").take(100), json.optString("courseNumber").take(60), name.take(120),
                json.optString("category").take(40), date, start, end,
                json.optString("position").take(160), json.optString("seat").take(40)
            )
        }
    }
}

data class EamsExamSnapshot(val term: EamsTerm, val exams: List<EamsExam>) {
    fun toJson(): JSONObject = JSONObject()
        .put("term", term.toJson())
        .put("exams", JSONArray(exams.map(EamsExam::toJson)))

    companion object {
        fun fromJson(json: JSONObject): EamsExamSnapshot {
            val term = requireNotNull(EamsTerm.fromJson(json.optJSONObject("term"))) { "缺少教务学期" }
            val rows = json.getJSONArray("exams")
            require(rows.length() <= 300) { "考试数量超过上限" }
            val exams = List(rows.length()) { EamsExam.fromJson(rows.getJSONObject(it)) }
                .distinct().sortedWith(compareBy(EamsExam::date, EamsExam::startTime, EamsExam::courseName))
            return EamsExamSnapshot(term, exams)
        }
    }
}

/** 只扩展浏览周数，课程的教学周数仍用于编辑、同步和提醒。 */
val Schedule.examDisplayWeeks: Int
    get() = maxOf(totalWeeks, exams.maxOfOrNull { DateUtils.weekOfDate(semesterStart, it.date) ?: 0 } ?: 0)

val Schedule.exams: List<EamsExam>
    get() = examSnapshot?.exams.orEmpty()
