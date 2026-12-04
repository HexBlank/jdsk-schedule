package com.zhusijiao.app.domain

import com.zhusijiao.app.data.LocalScheduleStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EamsExamsTest {
    private val term = EamsTerm("1", "261", "2026-2027学年1学期")
    private val exam = EamsExam(
        "期末", "10", "高等数学", "期末考试", "2027-01-09", "09:00", "11:00", "一号楼", "007"
    )
    private val snapshot = EamsExamSnapshot(term, listOf(exam))
    private val input = ParsedSchedule("课表", "2026-09-12", 16, emptyList(), emptyList(), eamsTerm = term)

    @Test
    fun `座位号保留前导零且考试不进共享课表数据`() {
        val stored = EamsExamSnapshot.fromJson(JSONObject(snapshot.toJson().toString()))
        val schedule = LocalScheduleStore.buildSavedSchedule(input, null, "").copy(examSnapshot = stored)

        assertEquals("007", schedule.exams.single().seat)
        assertFalse(schedule.toJson().has("examSnapshot"))
        assertFalse(schedule.toJson().has("eamsTerm"))
    }

    @Test
    fun `考试周从开学所在周算起并能超出教学周`() {
        val schedule = LocalScheduleStore.buildSavedSchedule(input, null, "").copy(examSnapshot = snapshot)

        assertEquals(16, schedule.totalWeeks)
        assertEquals(18, schedule.examDisplayWeeks)
        assertEquals(exam.date, DateUtils.datesForWeek(schedule.semesterStart, 18)[5].iso)
        assertNull(DateUtils.weekOfDate(schedule.semesterStart, "2027-02-29"))
    }

    @Test
    fun `覆盖同学期课表保留考试且换学期时解除原快照`() {
        val existing = LocalScheduleStore.buildSavedSchedule(input, null, "").copy(examSnapshot = snapshot)
        val same = LocalScheduleStore.buildSavedSchedule(input.copy(eamsTerm = term.copy(label = "")), existing, "")
        val different = LocalScheduleStore.buildSavedSchedule(
            input.copy(eamsTerm = term.copy(semesterId = "301")), existing, ""
        )

        assertEquals(snapshot, same.examSnapshot)
        assertNull(different.examSnapshot)
        assertFalse(term.matches(term.copy(projectId = "2")))
    }

    @Test
    fun `空考试快照属于特定学期`() {
        val empty = EamsExamSnapshot.fromJson(EamsExamSnapshot(term, emptyList()).toJson())

        assertTrue(empty.exams.isEmpty())
        assertTrue(term.matches(empty.term))
    }
}
