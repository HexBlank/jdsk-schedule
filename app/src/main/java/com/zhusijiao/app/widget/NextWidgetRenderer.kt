package com.zhusijiao.app.widget

import android.content.Context
import android.graphics.Bitmap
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
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 小号桌面小部件「下一节课」高清渲染器（借鉴 Apple Calendar / Structured / Breezy Weather）：
 * 顶部星期 + 大号日期 + 状态胶囊；底部课程专属清透柔色焦点卡（含时钟/定位微图标与上课中实时进度条）。
 */
internal object NextWidgetRenderer {

    private const val DEFAULT_W_DP = 172
    private const val DEFAULT_H_DP = 160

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
        val dayNum = cal.get(Calendar.DAY_OF_MONTH).toString()
        val weekday = Leaves.dayName(DateUtils.dayOfWeek(cal))

        val next = snapshot.next
        val upcoming = snapshot.upcoming
        val upcomingFirst = upcoming?.attending?.firstOrNull()

        val ongoing = next?.state == DayAgenda.State.ONGOING
        val badgeText = when {
            next != null -> context.getString(
                when {
                    next.occurrence.isEvent && ongoing -> R.string.widget_label_event_ongoing
                    next.occurrence.isEvent -> R.string.widget_label_event_next
                    ongoing -> R.string.widget_label_ongoing
                    else -> R.string.widget_label_next
                }
            )
            snapshot.today == null -> context.getString(R.string.widget_label_before_semester)
            snapshot.today.attending.isEmpty() -> context.getString(R.string.widget_label_today_free)
            else -> context.getString(R.string.widget_label_today_done)
        }
        val (badgeBg, badgeFg) = when {
            ongoing -> ContextCompat.getColor(context, R.color.couple_status_busy_bg) to
                ContextCompat.getColor(context, R.color.danger)
            next != null -> ContextCompat.getColor(context, R.color.pill_mint_bg) to
                ContextCompat.getColor(context, R.color.pill_mint_fg)
            else -> theme.mutedCardFill to theme.secondaryText
        }

        val pad = 13f * dp
        val headerTop = 12f * dp
        val headerH = 26f * dp
        val headerCy = headerTop + headerH / 2f

        // 顶部左：清晰星期 + 大号日期数字
        val dayPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 20f * dp
            color = theme.primaryText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val wkPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11.5f * dp
            color = theme.accent
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        WidgetSurface.applyTextShadow(dayPaint, theme.textShadow, dp)
        WidgetSurface.applyTextShadow(wkPaint, theme.textShadow, dp)

        val dayFm = dayPaint.fontMetrics
        val dayBaseline = headerCy - (dayFm.ascent + dayFm.descent) / 2f
        canvas.drawText(dayNum, pad, dayBaseline, dayPaint)
        val dayW = dayPaint.measureText(dayNum)
        canvas.drawText(weekday, pad + dayW + 5f * dp, dayBaseline - 1.5f * dp, wkPaint)

        // 顶部右：精致状态微胶囊
        val pillTextPx = 10f * dp
        val pillPadH = 7.5f * dp
        val pillPadV = 3f * dp
        val pillW = WidgetSurface.measurePillWidth(badgeText, pillTextPx, pillPadH)
        WidgetSurface.drawPill(
            canvas,
            badgeText,
            left = (w - pad - pillW).coerceAtLeast(pad + dayW + 30f * dp),
            centerY = headerCy,
            bgColor = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT && !ongoing && next == null) 0x58000000 else badgeBg,
            fgColor = if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT && !ongoing && next == null) 0xFFFFFFFF.toInt() else badgeFg,
            textSizePx = pillTextPx,
            padH = pillPadH,
            padV = pillPadV
        )

        // 下方课程焦点卡片区
        val cardTop = headerTop + headerH + 9f * dp
        val cardRect = RectF(pad, cardTop, w - pad, h - pad)
        if (cardRect.height() < 36f * dp) return frame.bitmap

        val targetItem = next ?: upcomingFirst
        if (targetItem == null) {
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.mutedCardFill }
            canvas.drawRoundRect(cardRect, 14f * dp, 14f * dp, fill)
            val emptyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 12.5f * dp
                color = theme.secondaryText
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            WidgetSurface.applyTextShadow(emptyPaint, theme.textShadow, dp)
            WidgetSurface.drawCenteredText(
                canvas,
                context.getString(R.string.widget_nothing_soon),
                cardRect.centerX(),
                cardRect.centerY(),
                emptyPaint
            )
            return frame.bitmap
        }

        val occ = targetItem.occurrence
        val palette = ScheduleView.buildCoursePaletteMap(
            schedule.courses + schedule.adjustments.map { it.courseSnapshot },
            schedule.courseColors
        )
        val baseColor = when {
            occ.isEvent -> BlockStyles.DEFAULT_EVENT_COLOR
            else -> palette[occ.title]?.background ?: ContextCompat.getColor(context, R.color.accent)
        }
        val softFill = WidgetSurface.withAlpha(BlockStyles.courseSoftFill(baseColor), theme.cardAlpha)
        val softText = BlockStyles.courseSoftText(baseColor)
        val softAccent = BlockStyles.courseSoftAccent(baseColor)

        val cardRadius = 15f * dp
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = softFill }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardPaint)

        // 透明底时加极细微白边提亮轮廓
        if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.style = Paint.Style.STROKE
                strokeWidth = max(1f, 0.8f * dp)
                color = 0x55FFFFFF
            }
            canvas.drawRoundRect(cardRect, cardRadius, cardRadius, stroke)
        }

        val contentLeft = cardRect.left + 12f * dp
        val contentRight = cardRect.right - 12f * dp
        val contentW = (contentRight - contentLeft).coerceAtLeast(24f * dp)

        // 若是之后某天的预告，在顶部给一行轻提示（如「明天 周四」）
        var cursorY = cardRect.top + 10f * dp
        if (next == null && upcoming != null) {
            val subDayPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 10f * dp
                color = softAccent
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val fm = subDayPaint.fontMetrics
            canvas.drawText(dayLabelOf(upcoming), contentLeft, cursorY - fm.ascent, subDayPaint)
            cursorY += (fm.descent - fm.ascent) + 3f * dp
        }

        // 课程标题（1~2行清晰粗体）
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 14.5f * dp
            color = softText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val compactCard = cardRect.height() < 86f * dp
        val titleLayout = WidgetSurface.staticLayout(occ.title, titlePaint, contentW.roundToInt(), if (compactCard) 1 else 2)
        canvas.save()
        canvas.translate(contentLeft, cursorY)
        titleLayout.draw(canvas)
        canvas.restore()

        // 底部元信息：时间 + 教室（带极简线性微图标）+ 上课中实时进度条
        val progressH = if (ongoing) 3.5f * dp else 0f
        val bottomPad = 10f * dp
        var metaBottom = cardRect.bottom - bottomPad
        if (ongoing) {
            val startMin = WidgetSurface.parseMinutes(occ.startTime)
            val endMin = WidgetSurface.parseMinutes(occ.endTime)
            val nowMin = WidgetSurface.nowMinutes(nowMillis)
            if (startMin != null && endMin != null && endMin > startMin) {
                val frac = ((nowMin - startMin).toFloat() / (endMin - startMin)).coerceIn(0.06f, 1f)
                val trackRect = RectF(contentLeft, metaBottom - progressH, contentRight, metaBottom)
                val trackBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = WidgetSurface.withAlpha(softAccent, 48) }
                val trackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = softAccent }
                canvas.drawRoundRect(trackRect, progressH / 2f, progressH / 2f, trackBg)
                val fillRect = RectF(trackRect.left, trackRect.top, trackRect.left + trackRect.width() * frac, trackRect.bottom)
                canvas.drawRoundRect(fillRect, progressH / 2f, progressH / 2f, trackFill)
                metaBottom -= progressH + 6f * dp
            }
        }

        val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * dp
            color = WidgetSurface.withAlpha(softText, 200)
        }
        val metaFm = metaPaint.fontMetrics
        val lineH = metaFm.descent - metaFm.ascent
        val iconR = 4.2f * dp
        val textStart = contentLeft + iconR * 2f + 5f * dp
        val textMaxW = (contentRight - textStart).coerceAtLeast(16f * dp)

        // 先画教室（最贴近底边），再在其上方画时间
        val place = occ.position.trim()
        if (place.isNotBlank() && metaBottom - lineH > cursorY + titleLayout.height + 2f * dp) {
            val cy = metaBottom - lineH / 2f
            WidgetSurface.drawPinIcon(canvas, contentLeft + iconR, cy, iconR, WidgetSurface.withAlpha(softText, 185), dp)
            val text = TextUtils.ellipsize(place, metaPaint, textMaxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(text, textStart, cy - (metaFm.ascent + metaFm.descent) / 2f, metaPaint)
            metaBottom -= lineH + 3.5f * dp
        }

        val timeText = context.getString(R.string.widget_time_range, occ.startTime, occ.endTime)
        if (timeText.isNotBlank() && metaBottom - lineH > cursorY + titleLayout.height) {
            val cy = metaBottom - lineH / 2f
            val timePaint = TextPaint(metaPaint).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            WidgetSurface.drawClockIcon(canvas, contentLeft + iconR, cy, iconR, WidgetSurface.withAlpha(softText, 195), dp)
            val text = TextUtils.ellipsize(timeText, timePaint, textMaxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(text, textStart, cy - (metaFm.ascent + metaFm.descent) / 2f, timePaint)
        }

        return frame.bitmap
    }
}
