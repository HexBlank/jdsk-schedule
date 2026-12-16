package com.zhusijiao.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EamsScheduleDiffTest {

    private fun scheduleOf(courses: List<Course>, term: EamsTerm? = null) = Schedule(
        id = "s1",
        name = "大三上",
        school = "",
        semesterStart = "2026-09-07",
        totalWeeks = 20,
        shareCode = null,
        revision = 1,
        createdAt = "",
        updatedAt = "",
        subscriberCount = 0,
        role = "owner",
        courseCount = courses.size,
        timeSlots = emptyList(),
        courses = courses,
        eamsTerm = term
    )

    private fun parsedOf(courses: List<Course>, term: EamsTerm? = null) = ParsedSchedule(
        name = "大三上",
        semesterStart = "2026-09-07",
        totalWeeks = 20,
        timeSlots = emptyList(),
        courses = courses,
        eamsTerm = term
    )

    @Test
    fun `无变化时返回空差异并保留未变计数`() {
        val c1 = Course("操作系统", "商惠华", "南区202", day = 3, startSection = 1, endSection = 2, weeks = (1..16).toList())
        val diff = EamsScheduleDiff.compare(
            scheduleOf(listOf(c1)),
            parsedOf(listOf(c1.copy(name = " 操作系统 ", weeks = (1..16).toList().reversed())))
        )
        assertFalse(diff.hasChanges)
        assertEquals(0, diff.entries.size)
        assertEquals(1, diff.unchangedCount)
    }

    @Test
    fun `同名课程变更教室与周次精准识别为变更而非删除加新增`() {
        val oldOs = Course("操作系统", "商惠华", "南区202", day = 3, startSection = 1, endSection = 2, weeks = (1..16).toList())
        val newOs = oldOs.copy(position = "文科楼301机房", weeks = (1..12).toList() + listOf(14, 15, 16))
        val added = Course("算法设计与分析", "田小霞", "南区210", day = 5, startSection = 6, endSection = 7, weeks = listOf(1, 3, 5, 7))
        val removed = Course("专业英语", "杨妍玲", "南区106", day = 4, startSection = 3, endSection = 4, weeks = (2..16 step 2).toList())

        val diff = EamsScheduleDiff.compare(
            scheduleOf(listOf(oldOs, removed)),
            parsedOf(listOf(newOs, added))
        )

        assertTrue(diff.hasChanges)
        assertEquals(1, diff.changedCount)
        assertEquals(1, diff.addedCount)
        assertEquals(1, diff.removedCount)

        val changed = diff.entries.first() as EamsScheduleDiff.Entry.Changed
        assertEquals("操作系统", changed.courseName)
        assertEquals(2, changed.changes.size)
        assertEquals(EamsScheduleDiff.Field.POSITION, changed.changes[0].field)
        assertEquals("南区202", changed.changes[0].before)
        assertEquals("文科楼301机房", changed.changes[0].after)
        assertEquals(EamsScheduleDiff.Field.WEEKS, changed.changes[1].field)
        assertEquals("1-16周", changed.changes[1].before)
        assertEquals("1-12、14-16周", changed.changes[1].after)
    }

    @Test
    fun `单双周与跨学期检测准确`() {
        assertEquals("1-15单周", EamsScheduleDiff.formatWeeks((1..15 step 2).toList()))
        assertEquals("2-16双周", EamsScheduleDiff.formatWeeks((2..16 step 2).toList()))

        val diff = EamsScheduleDiff.compare(
            scheduleOf(emptyList(), EamsTerm("1", "101", "2026-2027-1")),
            parsedOf(emptyList(), EamsTerm("1", "102", "2026-2027-2"))
        )
        assertTrue(diff.isCrossTerm)
        assertTrue(diff.hasChanges)
        assertEquals("2026-2027-1", diff.oldTermLabel)
        assertEquals("2026-2027-2", diff.newTermLabel)
    }

    @Test
    fun `多位教师仅顺序变化不视为更新，真实增删更换教师才报告变更`() {
        val base = Course("面向对象分析与UML", "李旅军,林泽航", "韩师慕课学习通", day = 1, startSection = 3, endSection = 4, weeks = (1..16).toList())
        val reordered = base.copy(teacher = "林泽航, 李旅军")
        val sameDiff = EamsScheduleDiff.compare(scheduleOf(listOf(base)), parsedOf(listOf(reordered)))
        assertFalse(sameDiff.hasChanges)
        assertEquals(0, sameDiff.entries.size)
        assertEquals(1, sameDiff.unchangedCount)

        val reallyChanged = base.copy(teacher = "林泽航,王五")
        val changedDiff = EamsScheduleDiff.compare(scheduleOf(listOf(base)), parsedOf(listOf(reallyChanged)))
        assertTrue(changedDiff.hasChanges)
        assertEquals(1, changedDiff.changedCount)
        val entry = changedDiff.entries.single() as EamsScheduleDiff.Entry.Changed
        assertEquals(EamsScheduleDiff.Field.TEACHER, entry.changes.single().field)
    }
}
