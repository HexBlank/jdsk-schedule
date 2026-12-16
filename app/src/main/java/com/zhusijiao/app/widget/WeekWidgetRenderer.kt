package com.zhusijiao.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.domain.Leave
import com.zhusijiao.app.domain.Leaves
import com.zhusijiao.app.domain.PersonalEvent
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.domain.ScheduleOccurrences
import com.zhusijiao.app.domain.ScheduleTime
import com.zhusijiao.app.domain.ScheduleView
import com.zhusijiao.app.domain.WeekendDisplay
import com.zhusijiao.app.domain.WeekendDisplayMode
import com.zhusijiao.app.ui.common.BlockStyles
import com.zhusijiao.app.ui.common.TimetableView
import java.util.Calendar
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 大号桌面小部件「本周课表」全面焕新版：
 * 一体高清表头（第 N 周 + 日期微胶囊 + 课表名）、星期+日期双行表头（今天主绿圆徽章）、
 * 清透柔色大圆角课程块（与 App 首页美学 100% 同步）、午晚分组微线与当前时刻红点横线，
 * 完整支持纯白圆底 / 半透磨砂 / 透明底三种样式。
 */
object WeekWidgetRenderer {

    private const val DEFAULT_W_DP = 320
    private const val DEFAULT_H_DP = 320

    private class Cell(
        val title: String,
        val place: String,
        val startSection: Int,
        val endSection: Int,
        val fill: Int,
        val ink: Int,
        val stroke: Int?,
        val dashed: Boolean
    ) {
        var lane = 0
        var lanes = 1
    }

    fun render(
        context: Context,
        schedule: Schedule?,
        events: List<PersonalEvent>,
        leaves: List<Leave>,
        week: Int,
        blocker: Pair<String, String>?,
        style: Prefs.WidgetSurfaceStyle,
        widthDp: Int,
        heightDp: Int,
        nowMillis: Long
    ): Bitmap? {
        val frame = WidgetSurface.createFrame(context, widthDp, heightDp, DEFAULT_W_DP, DEFAULT_H_DP) ?: return null
        val canvas = frame.canvas
        val w = frame.width
        val h = frame.height
        val dp = frame.dp
        val theme = WidgetSurface.themeOf(context, style)
        WidgetSurface.drawBackground(canvas, w, h, dp, style)

        if (schedule == null || blocker != null) {
            val (title, hint) = blocker ?: (context.getString(R.string.widget_no_schedule_title) to "")
            WidgetSurface.drawEmptyCard(canvas, w, h, dp, theme, title, hint)
            return frame.bitmap
        }

        draw(canvas, context, schedule, events, leaves, week, w, h, dp, nowMillis, theme, style)
        return frame.bitmap
    }

    private fun draw(
        canvas: Canvas,
        context: Context,
        schedule: Schedule,
        events: List<PersonalEvent>,
        leaves: List<Leave>,
        week: Int,
        width: Float,
        height: Float,
        dp: Float,
        nowMillis: Long,
        theme: WidgetSurface.Theme,
        style: Prefs.WidgetSurfaceStyle
    ) {
        val padX = 11f * dp
        val padTop = 10f * dp
        val padBottom = 10f * dp

        // ===== 1. 顶部一体精致表头：第 N 周 + 日期胶囊 + 右侧课表名 =====
        val topBarH = 22f * dp
        val topCy = padTop + topBarH / 2f
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 13.5f * dp
            color = theme.primaryText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        WidgetSurface.applyTextShadow(titlePaint, theme.textShadow, dp)
        val weekTitle = context.getString(R.string.widget_week_title, week)
        val tFm = titlePaint.fontMetrics
        canvas.drawText(weekTitle, padX + 2f * dp, topCy - (tFm.ascent + tFm.descent) / 2f, titlePaint)
        val titleW = titlePaint.measureText(weekTitle)

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val dateChip = context.getString(
            R.string.widget_date_day,
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            Leaves.dayName(DateUtils.dayOfWeek(cal))
        )
        val chipTextPx = 9.5f * dp
        val chipLeft = padX + 2f * dp + titleW + 7f * dp
        val chipBg = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0x522F7D68 else theme.accentSoft
        val chipFg = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) Color.WHITE else theme.accent
        val chipW = WidgetSurface.drawPill(canvas, dateChip, chipLeft, topCy, chipBg, chipFg, chipTextPx, 7f * dp, 2.5f * dp)

        if (schedule.name.isNotBlank()) {
            val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 10.5f * dp
                color = theme.tertiaryText
            }
            WidgetSurface.applyTextShadow(namePaint, theme.textShadow, dp)
            val avail = width - padX - (chipLeft + chipW + 8f * dp)
            if (avail > 28f * dp) {
                val shown = TextUtils.ellipsize(schedule.name, namePaint, avail, TextUtils.TruncateAt.END).toString()
                val nw = namePaint.measureText(shown)
                val nFm = namePaint.fontMetrics
                canvas.drawText(shown, width - padX - nw, topCy - (nFm.ascent + nFm.descent) / 2f, namePaint)
            }
        }

        // ===== 2. 周课表主体网格 =====
        val sections = TimetableView.visibleSections(schedule, events)
        val dayCount = WeekendDisplay.dayCount(schedule, week, WeekendDisplayMode.AUTO, events)
        val dates = DateUtils.datesForWeek(schedule.semesterStart, week)
        val todayIso = DateUtils.formatDate(cal)
        val dense = dayCount > WeekendDisplay.WEEKDAY_COUNT

        val gridLeft = padX
        val gridTop = padTop + topBarH + 5f * dp
        val gridRight = width - padX
        val gridBottom = height - padBottom
        val gridW = (gridRight - gridLeft).coerceAtLeast(80f * dp)
        val gridH = (gridBottom - gridTop).coerceAtLeast(80f * dp)

        val timeCol = 15f * dp
        val dayHeaderH = 26f * dp
        val colWidth = (gridW - timeCol) / dayCount
        val rowHeight = (gridH - dayHeaderH) / max(1, sections.size)
        val gap = 1.6f * dp
        val radius = 6.5f * dp

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
        val dayNamePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 9f * dp
        }
        val dayDatePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 9.5f * dp
        }
        val secPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 8.5f * dp
            color = theme.tertiaryText
        }
        WidgetSurface.applyTextShadow(dayNamePaint, theme.textShadow, dp)
        WidgetSurface.applyTextShadow(dayDatePaint, theme.textShadow, dp)
        WidgetSurface.applyTextShadow(secPaint, theme.textShadow, dp)

        val accent = ContextCompat.getColor(context, R.color.accent)
        val todayColumn = (1..dayCount).firstOrNull { dates.getOrNull(it - 1)?.iso == todayIso }

        // 今天整列柔和淡光晕
        if (todayColumn != null) {
            fill.color = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0x268BE2C6
            else ContextCompat.getColor(context, R.color.tt_today_col)
            val left = gridLeft + timeCol + (todayColumn - 1) * colWidth
            canvas.drawRoundRect(RectF(left, gridTop, left + colWidth, gridBottom), radius, radius, fill)
        }

        // 横向极淡分隔线（第 4/8 节午晚分界略清晰一点）
        for (row in 0..sections.size) {
            val y = gridTop + dayHeaderH + row * rowHeight
            val isBreak = row == 4 || row == 8
            line.color = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) {
                if (isBreak) 0x45FFFFFF else 0x22FFFFFF
            } else {
                ContextCompat.getColor(context, if (isBreak) R.color.tt_period_divider else R.color.tt_grid_h)
            }
            line.strokeWidth = max(1f, (if (isBreak) 0.9f else 0.5f) * dp)
            canvas.drawLine(gridLeft + timeCol, y, gridRight, y, line)
        }

        // 星期 + 日期双行表头，今天用实心主绿圆形徽章
        val shortWeekdays = listOf("一", "二", "三", "四", "五", "六", "日")
        for (day in 1..dayCount) {
            val cx = gridLeft + timeCol + (day - 0.5f) * colWidth
            val isToday = day == todayColumn
            dayNamePaint.color = if (isToday) theme.accent else theme.tertiaryText
            dayNamePaint.typeface = if (isToday) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            WidgetSurface.drawCenteredText(canvas, shortWeekdays[day - 1], cx, gridTop + 6.5f * dp, dayNamePaint)

            val dateNum = dates.getOrNull(day - 1)?.day?.toString().orEmpty()
            if (dateNum.isNotEmpty()) {
                val dateCy = gridTop + 18.5f * dp
                if (isToday) {
                    fill.color = accent
                    canvas.drawCircle(cx, dateCy, 7.2f * dp, fill)
                    dayDatePaint.color = Color.WHITE
                    dayDatePaint.typeface = Typeface.DEFAULT_BOLD
                    dayDatePaint.clearShadowLayer()
                    WidgetSurface.drawCenteredText(canvas, dateNum, cx, dateCy, dayDatePaint)
                    WidgetSurface.applyTextShadow(dayDatePaint, theme.textShadow, dp)
                } else {
                    dayDatePaint.color = theme.secondaryText
                    dayDatePaint.typeface = Typeface.DEFAULT
                    WidgetSurface.drawCenteredText(canvas, dateNum, cx, dateCy, dayDatePaint)
                }
            }
        }

        // 左侧节次
        sections.forEachIndexed { index, slot ->
            WidgetSurface.drawCenteredText(
                canvas,
                slot.number.toString(),
                gridLeft + timeCol / 2f,
                gridTop + dayHeaderH + (index + 0.5f) * rowHeight,
                secPaint
            )
        }

        // ===== 3. 清透柔色圆角课程块（与 App 首页清透柔色 100% 同步） =====
        val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (if (dense) 8.3f else 9.3f) * dp
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val placePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (if (dense) 7.2f else 8f) * dp
        }
        val palette = ScheduleView.buildCoursePaletteMap(
            schedule.courses + schedule.adjustments.map { it.courseSnapshot },
            schedule.courseColors
        )
        val lastSection = sections.lastOrNull()?.number ?: 0
        val dash = DashPathEffect(floatArrayOf(3.5f * dp, 2.5f * dp), 0f)

        for (day in 1..dayCount) {
            val dateIso = dates.getOrNull(day - 1)?.iso
            val cells = mutableListOf<Cell>()
            ScheduleOccurrences.coursesOn(schedule, week, day).forEach { course ->
                val colors = palette[course.name] ?: ScheduleView.COURSE_PALETTES[0]
                val onLeave = Leaves.leaveFor(leaves, schedule, dateIso, course) != null
                cells += if (onLeave) {
                    Cell(
                        course.name, course.position, course.startSection, course.endSection,
                        fill = WidgetSurface.withAlpha(Color.WHITE, if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 190 else 235),
                        ink = BlockStyles.ghostText(colors.background),
                        stroke = BlockStyles.ghostStroke(colors.background),
                        dashed = true
                    )
                } else {
                    Cell(
                        course.name, course.position, course.startSection, course.endSection,
                        fill = WidgetSurface.withAlpha(BlockStyles.courseSoftFill(colors.background), theme.cardAlpha),
                        ink = BlockStyles.courseSoftText(colors.background),
                        stroke = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0x45FFFFFF else null,
                        dashed = false
                    )
                }
            }
            events.filter { it.day == day && it.occursIn(week) }.forEach { event ->
                val tone = ScheduleView.manualPalette(event.color)?.background ?: BlockStyles.DEFAULT_EVENT_COLOR
                cells += Cell(
                    event.title, event.position, event.startSection, event.endSection,
                    fill = WidgetSurface.withAlpha(BlockStyles.eventFill(tone), theme.cardAlpha),
                    ink = BlockStyles.eventText(tone),
                    stroke = BlockStyles.eventStroke(tone),
                    dashed = false
                )
            }
            assignLanes(cells)
            cells.forEach { cell ->
                val start = cell.startSection.coerceIn(1, max(1, lastSection))
                val end = cell.endSection.coerceIn(start, max(start, lastSection))
                val laneWidth = (colWidth - gap * 2f) / cell.lanes
                val left = gridLeft + timeCol + (day - 1) * colWidth + gap + cell.lane * laneWidth
                val rect = RectF(
                    left + (if (cell.lane > 0) gap / 2f else 0f),
                    gridTop + dayHeaderH + (start - 1) * rowHeight + gap,
                    left + laneWidth - (if (cell.lane < cell.lanes - 1) gap / 2f else 0f),
                    gridTop + dayHeaderH + end * rowHeight - gap
                )
                fill.color = cell.fill
                canvas.drawRoundRect(rect, radius, radius, fill)
                cell.stroke?.let { color ->
                    line.color = color
                    line.strokeWidth = max(1f, 0.85f * dp)
                    line.pathEffect = if (cell.dashed) dash else null
                    val inset = line.strokeWidth / 2f
                    canvas.drawRoundRect(
                        RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset),
                        radius, radius, line
                    )
                    line.pathEffect = null
                }
                drawCellText(canvas, cell, rect, namePaint, placePaint, dp)
            }
        }

        // ===== 4. 当前时刻红点横线（仅本周在授课时间段内出现） =====
        if (todayColumn != null) {
            val nowMin = WidgetSurface.nowMinutes(nowMillis)
            val rowPos = ScheduleTime.rowPosition(sections, nowMin)
            if (rowPos != null) {
                val y = gridTop + dayHeaderH + rowPos * rowHeight
                val colLeft = gridLeft + timeCol + (todayColumn - 1) * colWidth
                val nowColor = ContextCompat.getColor(context, R.color.couple_now_line)
                line.color = nowColor
                line.strokeWidth = 1.4f * dp
                canvas.drawLine(colLeft + 1f * dp, y, colLeft + colWidth - 1f * dp, y, line)
                fill.color = nowColor
                canvas.drawCircle(colLeft + 2.5f * dp, y, 2.5f * dp, fill)
            }
        }
    }

    private fun assignLanes(cells: MutableList<Cell>) {
        cells.sortWith(compareBy({ it.startSection }, { it.endSection }))
        var cluster = mutableListOf<Cell>()
        var clusterEnd = -1
        fun close() {
            val lanes = (cluster.maxOfOrNull { it.lane } ?: 0) + 1
            cluster.forEach { it.lanes = lanes }
        }
        cells.forEach { cell ->
            if (cell.startSection > clusterEnd) {
                close()
                cluster = mutableListOf()
            }
            val used = cluster.filter { it.endSection >= cell.startSection }.map { it.lane }.toSet()
            cell.lane = generateSequence(0) { it + 1 }.first { it !in used }
            cluster += cell
            clusterEnd = max(clusterEnd, cell.endSection)
        }
        close()
    }

    private fun drawCellText(canvas: Canvas, cell: Cell, rect: RectF, name: TextPaint, place: TextPaint, dp: Float) {
        val pad = 3f * dp
        val textWidth = (rect.width() - pad * 2f).roundToInt()
        val textHeight = rect.height() - pad * 2f
        if (textWidth <= 0 || textHeight < name.textSize) return
        name.color = cell.ink
        place.color = WidgetSurface.withAlpha(cell.ink, 195)
        val nameLines = max(1, min(3, (textHeight / name.fontSpacing).toInt()))
        val nameLayout = WidgetSurface.staticLayout(cell.title, name, textWidth, nameLines)
        canvas.save()
        canvas.clipRect(rect)
        canvas.translate(rect.left + pad, rect.top + pad)
        nameLayout.draw(canvas)
        val remaining = textHeight - nameLayout.height - 1.5f * dp
        if (cell.place.isNotBlank() && remaining >= place.fontSpacing) {
            val placeLayout = WidgetSurface.staticLayout(
                cell.place,
                place,
                textWidth,
                max(1, min(2, (remaining / place.fontSpacing).toInt()))
            )
            canvas.translate(0f, nameLayout.height + 1.5f * dp)
            placeLayout.draw(canvas)
        }
        canvas.restore()
    }
}
