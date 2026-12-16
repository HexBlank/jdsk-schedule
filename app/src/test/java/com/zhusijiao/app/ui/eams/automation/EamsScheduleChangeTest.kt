package com.zhusijiao.app.ui.eams.automation

import com.zhusijiao.app.domain.Course
import com.zhusijiao.app.domain.EamsTerm
import com.zhusijiao.app.domain.ParsedSchedule
import com.zhusijiao.app.domain.Schedule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EamsScheduleChangeTest {
    private val first = Course("高等数学", "张老师", "A101", 1, 1, 2, listOf(1, 2))
    private val second = Course("大学英语", "李老师", "B202", 3, 5, 5, listOf(2, 4))
    private val term = EamsTerm("1", "2", "秋季学期")
    private val current = Schedule(
        id = "local", name = "当前课表", school = "", semesterStart = "2026-09-07", totalWeeks = 20,
        shareCode = null, revision = 1, createdAt = "", updatedAt = "", subscriberCount = 0,
        role = "owner", courseCount = 2, timeSlots = emptyList(), courses = listOf(first, second), eamsTerm = term
    )
    private val imported = ParsedSchedule("我的课表", "", 20, emptyList(), listOf(first, second), eamsTerm = term)

    @Test
    fun `课程顺序、内部编号和显示名称变化不触发预览`() {
        assertFalse(EamsScheduleChange.hasChanges(current, imported.copy(
            courses = listOf(second.copy(id = "new"), first.copy(weeks = listOf(2, 1))),
            eamsTerm = term.copy(label = "第一学期")
        )))
    }

    @Test
    fun `新增删除和改动课程都触发预览`() {
        assertTrue(EamsScheduleChange.hasChanges(current, imported.copy(courses = listOf(first))))
        assertTrue(EamsScheduleChange.hasChanges(current, imported.copy(courses = imported.courses + first.copy(day = 4))))
        assertTrue(EamsScheduleChange.hasChanges(current, imported.copy(courses = listOf(first, second.copy(position = "B301")))))
    }

    @Test
    fun `新区分学期且兼容没有学期标识的旧课表`() {
        assertTrue(EamsScheduleChange.hasChanges(current, imported.copy(eamsTerm = term.copy(semesterId = "3"))))
        assertFalse(EamsScheduleChange.hasChanges(current.copy(eamsTerm = null), imported))
    }
}
