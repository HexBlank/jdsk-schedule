package com.zhusijiao.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.domain.DayAgenda
import com.zhusijiao.app.domain.Leaves
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.domain.ScheduleView
import com.zhusijiao.app.ui.common.BlockStyles
import java.util.Calendar
import kotlin.math.max

/**
 * 中号桌面小部件「今日课程」高清渲染器（借鉴 Google Calendar / Outlook iOS 中号双栏设计）：
 * - 宽屏（≥230dp）：左栏超大日历日期 + 周次/课数微胶囊，右栏清透柔色圆角课程卡片流；
 * - 窄屏：自动切换顶栏精简日期 + 柔色卡片流；
 * - 放不下自动折叠已上完课程，留有余位自动展示之后最近有课那天的预告。
 */
internal object TodayWidgetRenderer {

    private const val DEFAULT_W_DP = 320
    private const val DEFAULT_H_DP = 152

    private sealed interface RowItem {
        data class Course(val item: DayAgenda.Item) : RowItem
        data class Section(val text: String) : RowItem
    }

    fun render(
        context: Context,
        schedule: Schedule?,
        snapshot: DayAgenda.Snapshot?,
        blocker: Pair<String, String>?,
        style: Prefs.WidgetSurfaceStyle,
        widthDp: Int,
        heightDp: Int,
        nowMillis: Long,
        dayLabelOf: (DayAgenda.Day) -> String
    ): Bitmap? {
        val frame = WidgetSurface.createFrame(context, widthDp, heightDp, DEFAULT_W_DP, DEFAULT_H_DP) ?: return null
        val canvas = frame.canvas
        val w = frame.width
        val h = frame.height
        val dp = frame.dp
        val theme = WidgetSurface.themeOf(context, style)
        WidgetSurface.drawBackground(canvas, w, h, dp, style)

        if (blocker != null || schedule == null || snapshot == null) {
            val (title, hint) = blocker ?: (context.getString(R.string.widget_no_schedule_title) to "")
            WidgetSurface.drawEmptyCard(canvas, w, h, dp, theme, title, hint)
            return frame.bitmap
        }

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val monthLabel = "${cal.get(Calendar.MONTH) + 1}月"
        val dayNum = cal.get(Calendar.DAY_OF_MONTH).toString()
        val weekday = Leaves.dayName(DateUtils.dayOfWeek(cal))
        val todayCount = snapshot.today?.attending?.size ?: 0
        val weekLabel = snapshot.today?.let { context.getString(R.string.widget_week_title, it.week) }
            ?: context.getString(R.string.widget_label_before_semester)
        val countLabel = if (todayCount > 0) context.getString(R.string.widget_today_count, todayCount)
        else context.getString(R.string.widget_today_none_short)

        val pad = 14f * dp
        val useSplitLayout = (w / dp) >= 225f

        val listLeft: Float
        val listTop: Float
        val listRight = w - pad
        val listBottom = h - pad

        if (useSplitLayout) {
            // ===== 经典 iOS 黄金双栏：左侧日期锚点栏 =====
            val leftColW = 78f * dp
            drawLeftDateColumn(canvas, pad, pad, leftColW, h - pad * 2f, dp, theme, monthLabel, weekday, dayNum, weekLabel, countLabel)

            // 精致竖向分隔线
            val divX = pad + leftColW + 10f * dp
            val divPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = theme.divider
                strokeWidth = max(1f, 0.8f * dp)
            }
            canvas.drawLine(divX, pad + 4f * dp, divX, h - pad - 4f * dp, divPaint)

            listLeft = divX + 12f * dp
            listTop = pad
        } else {
            // ===== 窄屏顶栏模式 =====
            val topPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 14f * dp
                color = theme.primaryText
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 11f * dp
                color = theme.accent
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            WidgetSurface.applyTextShadow(topPaint, theme.textShadow, dp)
            WidgetSurface.applyTextShadow(subPaint, theme.textShadow, dp)
            val headerH = 22f * dp
            val cy = pad + headerH / 2f
            val leftTitle = "$monthLabel${dayNum}日 $weekday"
            val fm = topPaint.fontMetrics
            canvas.drawText(leftTitle, pad, cy - (fm.ascent + fm.descent) / 2f, topPaint)
            val rightW = subPaint.measureText(weekLabel)
            val sFm = subPaint.fontMetrics
            canvas.drawText(weekLabel, w - pad - rightW, cy - (sFm.ascent + sFm.descent) / 2f, subPaint)

            listLeft = pad
            listTop = pad + headerH + 8f * dp
        }

        // ===== 右侧（或下方）清透柔色课程卡片流 =====
        val todayItems = snapshot.today?.items.orEmpty()
        val upcoming = snapshot.upcoming
        val areaW = (listRight - listLeft).coerceAtLeast(60f * dp)
        val areaH = (listBottom - listTop).coerceAtLeast(36f * dp)

        if (todayItems.isEmpty() && upcoming == null) {
            val emptyCard = RectF(listLeft, listTop, listRight, listBottom)
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.mutedCardFill }
            canvas.drawRoundRect(emptyCard, 14f * dp, 14f * dp, bg)
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 12.5f * dp
                color = theme.secondaryText
                textAlign = Paint.Align.CENTER
            }
            WidgetSurface.applyTextShadow(tp, theme.textShadow, dp)
            val msg = if (snapshot.today == null) context.getString(R.string.widget_label_before_semester)
            else context.getString(R.string.widget_nothing_soon)
            WidgetSurface.drawCenteredText(canvas, msg, emptyCard.centerX(), emptyCard.centerY(), tp)
            return frame.bitmap
        }

        val cardH = 42f * dp
        val sectionH = 18f * dp
        val gap = 6f * dp

        val rows = buildRows(context, todayItems, upcoming, areaH, cardH, sectionH, gap, dayLabelOf)
        val palette = ScheduleView.buildCoursePaletteMap(
            schedule.courses + schedule.adjustments.map { it.courseSnapshot },
            schedule.courseColors
        )

        var y = listTop
        rows.forEachIndexed { idx, row ->
            if (idx > 0) y += gap
            when (row) {
                is RowItem.Section -> {
                    val sp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = 10.5f * dp
                        color = theme.tertiaryText
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    }
                    WidgetSurface.applyTextShadow(sp, theme.textShadow, dp)
                    val fm = sp.fontMetrics
                    canvas.drawText(row.text, listLeft + 2f * dp, y + sectionH / 2f - (fm.ascent + fm.descent) / 2f, sp)
                    y += sectionH
                }
                is RowItem.Course -> {
                    val rect = RectF(listLeft, y, listLeft + areaW, (y + cardH).coerceAtMost(listBottom))
                    drawCourseCard(context, canvas, rect, row.item, palette, theme, style, dp)
                    y += cardH
                }
            }
        }
        return frame.bitmap
    }

    private fun drawLeftDateColumn(
        canvas: Canvas,
        left: Float,
        top: Float,
        colW: Float,
        colH: Float,
        dp: Float,
        theme: WidgetSurface.Theme,
        monthLabel: String,
        weekday: String,
        dayNum: String,
        weekLabel: String,
        countLabel: String
    ) {
        val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * dp
            color = theme.accent
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val dayPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 34f * dp
            color = theme.primaryText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        WidgetSurface.applyTextShadow(metaPaint, theme.textShadow, dp)
        WidgetSurface.applyTextShadow(dayPaint, theme.textShadow, dp)

        val mFm = metaPaint.fontMetrics
        var y = top + 2f * dp
        canvas.drawText("$monthLabel $weekday", left, y - mFm.ascent, metaPaint)
        y += (mFm.descent - mFm.ascent) + 2f * dp

        val dFm = dayPaint.fontMetrics
        canvas.drawText(dayNum, left - 1f * dp, y - dFm.ascent, dayPaint)

        // 底部两枚精致微胶囊（贴底对齐，呼吸感拉满）
        val pillText = 9.8f * dp
        val padH = 7f * dp
        val padV = 2.6f * dp
        val pillH = pillText + padV * 2f + 2f * dp
        val bottomY = top + colH

        val countBg = if (theme.style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0x52000000 else theme.mutedCardFill
        val countFg = if (theme.style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0xEEFFFFFF.toInt() else theme.secondaryText
        WidgetSurface.drawPill(canvas, countLabel, left, bottomY - pillH / 2f, countBg, countFg, pillText, padH, padV, bold = false)

        val weekY = bottomY - pillH - 5f * dp - pillH / 2f
        if (weekY - pillH / 2f > y + (dFm.descent - dFm.ascent) + 2f * dp) {
            val weekBg = if (theme.style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0x5C2F7D68 else theme.accentSoft
            val weekFg = if (theme.style == Prefs.WidgetSurfaceStyle.TRANSPARENT) 0xFFFFFFFF.toInt() else theme.accent
            WidgetSurface.drawPill(canvas, weekLabel, left, weekY, weekBg, weekFg, pillText, padH, padV, bold = true)
        }
    }

    private fun buildRows(
        context: Context,
        todayItems: List<DayAgenda.Item>,
        upcoming: DayAgenda.Day?,
        areaH: Float,
        cardH: Float,
        sectionH: Float,
        gap: Float,
        dayLabelOf: (DayAgenda.Day) -> String
    ): List<RowItem> {
        val out = mutableListOf<RowItem>()
        var remaining = areaH

        fun canFit(height: Float): Boolean {
            val needed = if (out.isEmpty()) height else gap + height
            return remaining >= needed - 1f
        }

        fun add(item: RowItem, height: Float) {
            if (out.isNotEmpty()) remaining -= gap
            out += item
            remaining -= height
        }

        if (todayItems.isNotEmpty()) {
            val maxTodayCards = max(1, ((areaH + gap) / (cardH + gap)).toInt())
            var shown = todayItems
            while (shown.size > maxTodayCards && shown.first().state == DayAgenda.State.DONE) {
                shown = shown.drop(1)
            }
            if (shown.size > maxTodayCards) {
                val fitCount = max(1, ((areaH - sectionH) / (cardH + gap)).toInt())
                shown.take(fitCount).forEach { add(RowItem.Course(it), cardH) }
                if (canFit(sectionH)) {
                    add(RowItem.Section(context.getString(R.string.widget_more, shown.size - fitCount)), sectionH)
                }
                return out
            }
            shown.forEach { if (canFit(cardH)) add(RowItem.Course(it), cardH) }
        }

        if (upcoming != null && upcoming.attending.isNotEmpty()) {
            val minNeed = (if (out.isEmpty()) 0f else gap) + sectionH + gap + cardH
            if (remaining >= minNeed - 1f) {
                add(RowItem.Section(dayLabelOf(upcoming)), sectionH)
                upcoming.attending.forEach { item ->
                    if (canFit(cardH)) add(RowItem.Course(item), cardH)
                }
            }
        }
        return out
    }

    private fun drawCourseCard(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        item: DayAgenda.Item,
        palette: Map<String, ScheduleView.Palette>,
        theme: WidgetSurface.Theme,
        style: Prefs.WidgetSurfaceStyle,
        dp: Float
    ) {
        val occ = item.occurrence
        val faded = item.state == DayAgenda.State.DONE || item.leave != null
        val ongoing = item.state == DayAgenda.State.ONGOING && item.leave == null
        val baseColor = if (occ.isEvent) BlockStyles.DEFAULT_EVENT_COLOR
        else palette[occ.title]?.background ?: ContextCompat.getColor(context, R.color.accent)

        val fillAlpha = if (faded) (theme.cardAlpha * 0.62f).toInt() else theme.cardAlpha
        val softFill = WidgetSurface.withAlpha(BlockStyles.courseSoftFill(baseColor), fillAlpha)
        val softText = WidgetSurface.withAlpha(BlockStyles.courseSoftText(baseColor), if (faded) 140 else 255)
        val softAccent = WidgetSurface.withAlpha(BlockStyles.courseSoftAccent(baseColor), if (faded) 120 else 255)

        val r = 11f * dp
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = softFill }
        canvas.drawRoundRect(rect, r, r, bgPaint)

        if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.style = Paint.Style.STROKE
                strokeWidth = max(1f, 0.7f * dp)
                color = 0x45FFFFFF
            }
            canvas.drawRoundRect(rect, r, r, stroke)
        }

        val left = rect.left + 11f * dp
        val right = rect.right - 10f * dp

        // 第一行：左侧粗体课名 + 右侧时间
        val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * dp
            color = if (ongoing) ContextCompat.getColor(context, R.color.danger) else WidgetSurface.withAlpha(softText, 210)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12.5f * dp
            color = softText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val timeText = occ.startTime
        val timeW = timePaint.measureText(timeText)
        val titleMaxW = (right - left - timeW - 8f * dp).coerceAtLeast(24f * dp)
        val titleStr = TextUtils.ellipsize(occ.title, titlePaint, titleMaxW, TextUtils.TruncateAt.END).toString()

        val row1Cy = rect.top + rect.height() * 0.34f
        val tFm = titlePaint.fontMetrics
        canvas.drawText(titleStr, left, row1Cy - (tFm.ascent + tFm.descent) / 2f, titlePaint)
        val tmFm = timePaint.fontMetrics
        canvas.drawText(timeText, right - timeW, row1Cy - (tmFm.ascent + tmFm.descent) / 2f, timePaint)

        // 第二行：教室（或请假标签）+ 右侧「上课中」微章或下课时间
        val row2Cy = rect.top + rect.height() * 0.72f
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.2f * dp
            color = if (item.leave != null) ContextCompat.getColor(context, R.color.warn)
            else WidgetSurface.withAlpha(softText, 175)
        }
        val rightSub = when {
            ongoing -> context.getString(R.string.next_class_ongoing)
            occ.endTime.isNotBlank() -> occ.endTime
            else -> ""
        }
        val rightSubPaint = TextPaint(subPaint).apply {
            if (ongoing) {
                color = ContextCompat.getColor(context, R.color.danger)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
        }
        val rightSubW = if (rightSub.isNotBlank()) rightSubPaint.measureText(rightSub) else 0f
        val placeText = item.leave?.label ?: occ.position
        if (placeText.isNotBlank()) {
            val placeMaxW = (right - left - rightSubW - 8f * dp).coerceAtLeast(20f * dp)
            val shown = TextUtils.ellipsize(placeText, subPaint, placeMaxW, TextUtils.TruncateAt.END).toString()
            val sFm = subPaint.fontMetrics
            canvas.drawText(shown, left, row2Cy - (sFm.ascent + sFm.descent) / 2f, subPaint)
        }
        if (rightSub.isNotBlank()) {
            val rFm = rightSubPaint.fontMetrics
            canvas.drawText(rightSub, right - rightSubW, row2Cy - (rFm.ascent + rFm.descent) / 2f, rightSubPaint)
        }
    }
}
