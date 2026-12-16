package com.zhusijiao.app.domain

/**
 * 教务系统课表更新差异对比引擎（纯领域算法，无 Android 依赖）。
 *
 * 先抵消完全一致的课程记录，再对剩余记录按同课程名做相似度最佳配对：
 * - 配对成功归为 [Entry.Changed]，细化到时间 / 地点 / 周次 / 教师字段级前后对照；
 * - 未配对的教务独有记录归为 [Entry.Added]；
 * - 未配对的本地独有记录归为 [Entry.Removed]。
 */
object EamsScheduleDiff {

    enum class Kind { CHANGED, ADDED, REMOVED }

    enum class Field { TIME, POSITION, WEEKS, TEACHER }

    data class FieldChange(
        val field: Field,
        val before: String,
        val after: String
    )

    sealed class Entry(val kind: Kind) {
        abstract val courseName: String
        abstract val sortDay: Int
        abstract val sortSection: Int

        data class Added(val course: Course) : Entry(Kind.ADDED) {
            override val courseName: String get() = course.name.trim()
            override val sortDay: Int get() = course.day
            override val sortSection: Int get() = course.startSection
        }

        data class Removed(val course: Course) : Entry(Kind.REMOVED) {
            override val courseName: String get() = course.name.trim()
            override val sortDay: Int get() = course.day
            override val sortSection: Int get() = course.startSection
        }

        data class Changed(
            val before: Course,
            val after: Course,
            val changes: List<FieldChange>
        ) : Entry(Kind.CHANGED) {
            override val courseName: String get() = after.name.trim().ifEmpty { before.name.trim() }
            override val sortDay: Int get() = after.day
            override val sortSection: Int get() = after.startSection
        }
    }

    data class Result(
        val isCrossTerm: Boolean,
        val oldTermLabel: String,
        val newTermLabel: String,
        val entries: List<Entry>,
        val unchangedCount: Int
    ) {
        val addedCount: Int = entries.count { it is Entry.Added }
        val changedCount: Int = entries.count { it is Entry.Changed }
        val removedCount: Int = entries.count { it is Entry.Removed }
        val hasChanges: Boolean get() = isCrossTerm || entries.isNotEmpty()
    }

    private data class NormKey(
        val name: String,
        val teacher: String,
        val position: String,
        val day: Int,
        val startSection: Int,
        val endSection: Int,
        val weeks: List<Int>
    )

    fun compare(current: Schedule, incoming: ParsedSchedule): Result {
        val oldTerm = current.eamsTerm
        val newTerm = incoming.eamsTerm
        val crossTerm = oldTerm != null && newTerm != null && !oldTerm.matches(newTerm)

        val remainingOld = current.courses.map(::normalize).toMutableList()
        val onlyNew = mutableListOf<Course>()
        var unchanged = 0

        for (raw in incoming.courses) {
            val item = normalize(raw)
            val key = keyOf(item)
            val exactIdx = remainingOld.indexOfFirst { keyOf(it) == key }
            if (exactIdx >= 0) {
                remainingOld.removeAt(exactIdx)
                unchanged++
            } else {
                onlyNew += item
            }
        }

        val entries = mutableListOf<Entry>()
        val oldByName = remainingOld.groupBy { it.name }.mapValues { it.value.toMutableList() }
        val newByName = onlyNew.groupBy { it.name }.mapValues { it.value.toMutableList() }

        val allNames = (oldByName.keys + newByName.keys).distinct()
        for (name in allNames) {
            val olds = oldByName[name] ?: mutableListOf()
            val news = newByName[name] ?: mutableListOf()
            while (olds.isNotEmpty() && news.isNotEmpty()) {
                var bestOld = 0
                var bestNew = 0
                var bestScore = -1
                for (i in olds.indices) {
                    for (j in news.indices) {
                        val score = similarity(olds[i], news[j])
                        if (score > bestScore) {
                            bestScore = score
                            bestOld = i
                            bestNew = j
                        }
                    }
                }
                val before = olds.removeAt(bestOld)
                val after = news.removeAt(bestNew)
                val fieldChanges = diffFields(before, after)
                if (fieldChanges.isNotEmpty()) {
                    entries += Entry.Changed(before, after, fieldChanges)
                }
            }
            news.forEach { entries += Entry.Added(it) }
            olds.forEach { entries += Entry.Removed(it) }
        }

        entries.sortWith(
            compareBy<Entry> {
                when (it.kind) {
                    Kind.CHANGED -> 0
                    Kind.ADDED -> 1
                    Kind.REMOVED -> 2
                }
            }.thenBy { it.sortDay }
                .thenBy { it.sortSection }
                .thenBy { it.courseName }
        )

        return Result(
            isCrossTerm = crossTerm,
            oldTermLabel = oldTerm?.label.orEmpty(),
            newTermLabel = newTerm?.label.orEmpty(),
            entries = entries,
            unchangedCount = unchanged
        )
    }

    fun formatSlot(course: Course): String {
        val dayName = DAY_NAMES.getOrElse(course.day - 1) { "${course.day}" }
        val sec = if (course.startSection == course.endSection) {
            "第${course.startSection}节"
        } else {
            "第${course.startSection}-${course.endSection}节"
        }
        return "周$dayName $sec"
    }

    fun formatWeeks(weeks: List<Int>): String {
        val sorted = weeks.distinct().sorted()
        if (sorted.isEmpty()) return ""
        if (sorted.size == 1) return "第${sorted.first()}周"
        val min = sorted.first()
        val max = sorted.last()
        val allOdd = sorted.size >= 3 && sorted.all { it % 2 == 1 } && sorted == (min..max step 2).toList()
        if (allOdd) return "${min}-${max}单周"
        val allEven = sorted.size >= 3 && sorted.all { it % 2 == 0 } && sorted == (min..max step 2).toList()
        if (allEven) return "${min}-${max}双周"

        val ranges = mutableListOf<String>()
        var start = sorted.first()
        var prev = start
        for (i in 1 until sorted.size) {
            val cur = sorted[i]
            if (cur == prev + 1) {
                prev = cur
            } else {
                ranges += if (start == prev) "$start" else "$start-$prev"
                start = cur
                prev = cur
            }
        }
        ranges += if (start == prev) "$start" else "$start-$prev"
        return "${ranges.joinToString("、")}周"
    }

    private fun diffFields(before: Course, after: Course): List<FieldChange> {
        val out = mutableListOf<FieldChange>()
        val oldSlot = formatSlot(before)
        val newSlot = formatSlot(after)
        if (oldSlot != newSlot) {
            out += FieldChange(Field.TIME, oldSlot, newSlot)
        }
        if (before.position != after.position) {
            out += FieldChange(
                Field.POSITION,
                before.position.ifBlank { "未设地点" },
                after.position.ifBlank { "未设地点" }
            )
        }
        if (before.weeks != after.weeks) {
            out += FieldChange(Field.WEEKS, formatWeeks(before.weeks), formatWeeks(after.weeks))
        }
        val oldTeacher = canonicalTeacher(before.teacher)
        val newTeacher = canonicalTeacher(after.teacher)
        if (oldTeacher != newTeacher) {
            out += FieldChange(
                Field.TEACHER,
                before.teacher.ifBlank { "未设教师" },
                after.teacher.ifBlank { "未设教师" }
            )
        }
        return out
    }

    private fun similarity(a: Course, b: Course): Int {
        var score = 0
        if (a.day == b.day) score += 30
        if (a.startSection == b.startSection && a.endSection == b.endSection) score += 30
        else if (a.startSection <= b.endSection && b.startSection <= a.endSection) score += 15
        if (a.position.isNotEmpty() && a.position == b.position) score += 20
        if (a.teacher.isNotEmpty() && canonicalTeacher(a.teacher) == canonicalTeacher(b.teacher)) score += 10
        if (a.weeks.isNotEmpty() && b.weeks.isNotEmpty()) {
            val common = a.weeks.intersect(b.weeks.toSet()).size
            val union = (a.weeks + b.weeks).distinct().size
            if (union > 0) score += (common * 20) / union
        }
        return score
    }

    private fun normalize(c: Course): Course = c.copy(
        name = c.name.trim(),
        teacher = c.teacher.trim(),
        position = c.position.trim(),
        weeks = c.weeks.distinct().sorted()
    )

    private fun keyOf(c: Course) = NormKey(
        name = c.name,
        teacher = canonicalTeacher(c.teacher),
        position = c.position,
        day = c.day,
        startSection = c.startSection,
        endSection = c.endSection,
        weeks = c.weeks
    )

    /** 树维教务系统返回多位教师时顺序不固定，按教师集合去重排序后再比对，避免误报更新。 */
    fun canonicalTeacher(raw: String): String = raw
        .split(',', '，', '、', ';', '；', '/')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .joinToString(",")

    private val DAY_NAMES = listOf("一", "二", "三", "四", "五", "六", "日")
}
