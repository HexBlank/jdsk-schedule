package com.zhusijiao.app.ui.common

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.domain.EamsExam
import java.util.Calendar

/**
 * 考试详情底部抽屉：直接复用课程详情抽屉布局（[R.layout.dialog_course_detail]），
 * 保持与课程/日程抽屉一致的视觉语言和手势关闭体验。
 */
class ExamDetailSheet(
    context: Context,
    exam: EamsExam,
    tone: Int = ContextCompat.getColor(context, R.color.danger)
) : SheetDialog(context) {

    init {
        setContentView(R.layout.dialog_course_detail)
        setCanceledOnTouchOutside(true)

        val softFill = BlockStyles.courseSoftFill(tone)
        val softText = BlockStyles.courseSoftText(tone)

        findViewById<TextView>(R.id.sheetTitle).text = exam.courseName

        val roomPill = findViewById<View>(R.id.sheetRoomPill)
        roomPill.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(softFill)
        }
        findViewById<ImageView>(R.id.sheetRoomIcon).setColorFilter(softText)
        findViewById<TextView>(R.id.sheetRoom).apply {
            text = exam.position.ifBlank { context.getString(R.string.detail_room_pending) }
            setTextColor(softText)
        }

        val dateWithDay = formatDateWithWeekday(exam.date)
        findViewById<TextView>(R.id.sheetSubtitle).text = "$dateWithDay · ${exam.timeText}"

        val category = exam.category.ifBlank { context.getString(R.string.exam_badge) }
        findViewById<TextView>(R.id.sheetWeeks).text = category

        if (exam.seat.isNotBlank()) {
            findViewById<View>(R.id.sheetTeacherRow).visibility = View.VISIBLE
            findViewById<TextView>(R.id.sheetTeacher).apply {
                text = context.getString(R.string.exam_seat, exam.seat)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                typeface = Typeface.DEFAULT_BOLD
            }
        }
    }

    private fun formatDateWithWeekday(isoDate: String): String {
        val parts = isoDate.split("-").mapNotNull { it.toIntOrNull() }
        if (parts.size != 3) return isoDate
        val cal = Calendar.getInstance().apply {
            clear()
            set(parts[0], parts[1] - 1, parts[2], 12, 0, 0)
        }
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        val dayIndex = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
        return "$isoDate 周${names.getOrElse(dayIndex) { "" }}"
    }
}
