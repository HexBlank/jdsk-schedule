package com.zhusijiao.app.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.widget.RemoteViews
import com.zhusijiao.app.MainActivity
import com.zhusijiao.app.MainApplication
import com.zhusijiao.app.R
import com.zhusijiao.app.data.LeaveStore
import com.zhusijiao.app.data.PersonalEventStore
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.domain.DayAgenda
import com.zhusijiao.app.domain.Leave
import com.zhusijiao.app.domain.Leaves
import com.zhusijiao.app.domain.PersonalEvent
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.reminder.ClassReminders
import com.zhusijiao.app.reminder.ReminderPermissions
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * 桌面小部件调度器：三款尺寸（小号「下一节课」、中号「今日课程」、大号「本周课表」）全部采用
 * 高清自适应 Canvas 渲染，支持纯白圆底 / 半透磨砂 / 透明底三种风格实时切换。
 */
object ScheduleWidgets {

    private const val ACTION_REFRESH = "com.zhusijiao.app.action.WIDGET_REFRESH"
    private const val REQUEST_REFRESH = 3201
    private const val REQUEST_OPEN = 3202

    private const val INEXACT_WINDOW_MILLIS = 10 * 60_000L
    private const val MIN_REFRESH_GAP_MILLIS = 15_000L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "schedule-widgets").apply { isDaemon = true }
    }

    /** 数据或小部件样式变化时异步重画所有桌面小部件。 */
    fun requestUpdate(onDone: (() -> Unit)? = null) {
        executor.execute {
            try {
                runCatching { updateAll(MainApplication.appContext) }
            } finally {
                onDone?.invoke()
            }
        }
    }

    private enum class Kind(val provider: Class<*>) {
        NEXT(NextClassWidget::class.java),
        TODAY(TodayWidget::class.java),
        WEEK(WeekWidget::class.java)
    }

    private class Data(
        val schedule: Schedule?,
        val events: List<PersonalEvent>,
        val leaves: List<Leave>,
        val snapshot: DayAgenda.Snapshot?,
        val now: Long,
        val style: Prefs.WidgetSurfaceStyle
    )

    private fun updateAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = Kind.entries.associateWith { kind ->
            runCatching { manager.getAppWidgetIds(ComponentName(context, kind.provider)) }.getOrNull() ?: IntArray(0)
        }
        if (ids.values.all { it.isEmpty() }) {
            cancelRefresh(context)
            return
        }
        val now = System.currentTimeMillis()
        val schedule = ClassReminders.currentSchedule()
        val events = schedule?.let { PersonalEventStore.list(it.id) }.orEmpty()
        val leaves = LeaveStore.list()
        val data = Data(
            schedule = schedule,
            events = events,
            leaves = leaves,
            snapshot = schedule?.let { DayAgenda.snapshot(it, events, leaves, now) },
            now = now,
            style = Prefs.widgetSurfaceStyle
        )

        ids.getValue(Kind.NEXT).forEach { id ->
            runCatching {
                val (w, h) = sizeOf(context, manager, id)
                manager.updateAppWidget(id, nextViews(context, data, w, h))
            }
        }
        ids.getValue(Kind.TODAY).forEach { id ->
            runCatching {
                val (w, h) = sizeOf(context, manager, id)
                manager.updateAppWidget(id, todayViews(context, data, w, h))
            }
        }
        ids.getValue(Kind.WEEK).forEach { id ->
            runCatching {
                val (w, h) = sizeOf(context, manager, id)
                manager.updateAppWidget(id, weekViews(context, data, w, h))
            }
        }
        scheduleRefresh(context, data.snapshot?.refreshAtMillis ?: nextMidnight(now), now)
    }

    private fun sizeOf(context: Context, manager: AppWidgetManager, id: Int): Pair<Int, Int> {
        val options = manager.getAppWidgetOptions(id) ?: return 0 to 0
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (landscape) {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) to
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        } else {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) to
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        }
    }

    private fun scheduleRefresh(context: Context, refreshAtMillis: Long, nowMillis: Long) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val trigger = maxOf(refreshAtMillis + 1_000L, nowMillis + MIN_REFRESH_GAP_MILLIS)
        val operation = refreshIntent(context)
        if (ReminderPermissions.exactAlarmAllowed(context)) {
            try {
                manager.setExact(AlarmManager.RTC, trigger, operation)
                return
            } catch (_: SecurityException) {
            }
        }
        manager.setWindow(AlarmManager.RTC, trigger, INEXACT_WINDOW_MILLIS, operation)
    }

    private fun cancelRefresh(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(refreshIntent(context))
    }

    private fun refreshIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_REFRESH,
        Intent(context, WidgetRefreshReceiver::class.java).setAction(ACTION_REFRESH),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun nextMidnight(nowMillis: Long): Long = Calendar.getInstance().apply {
        timeInMillis = nowMillis
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN,
        Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_SCHEDULE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun blockerText(context: Context, data: Data): Pair<String, String>? = when {
        data.schedule == null ->
            context.getString(R.string.widget_no_schedule_title) to context.getString(R.string.widget_no_schedule_hint)
        data.snapshot?.blocker == DayAgenda.Blocker.NO_SEMESTER_START ->
            context.getString(R.string.widget_no_semester_title) to context.getString(R.string.widget_no_semester_hint)
        data.snapshot?.blocker == DayAgenda.Blocker.SEMESTER_OVER ->
            context.getString(R.string.widget_semester_over_title) to context.getString(R.string.widget_semester_over_hint)
        else -> null
    }

    private fun nextViews(context: Context, data: Data, widthDp: Int, heightDp: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_next)
        views.setOnClickPendingIntent(android.R.id.background, openApp(context))
        val bitmap = NextWidgetRenderer.render(
            context = context,
            schedule = data.schedule,
            snapshot = data.snapshot,
            blocker = blockerText(context, data),
            style = data.style,
            widthDp = widthDp,
            heightDp = heightDp,
            nowMillis = data.now,
            dayLabelOf = { dayLabel(context, it) }
        )
        if (bitmap != null) views.setImageViewBitmap(R.id.widgetNextImage, bitmap)
        val desc = data.snapshot?.next?.occurrence?.let { "${it.title} ${it.startTime} ${it.position}" }
            ?: context.getString(R.string.widget_next_name)
        views.setContentDescription(R.id.widgetNextImage, desc)
        return views
    }

    private fun todayViews(context: Context, data: Data, widthDp: Int, heightDp: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_today)
        views.setOnClickPendingIntent(android.R.id.background, openApp(context))
        val bitmap = TodayWidgetRenderer.render(
            context = context,
            schedule = data.schedule,
            snapshot = data.snapshot,
            blocker = blockerText(context, data),
            style = data.style,
            widthDp = widthDp,
            heightDp = heightDp,
            nowMillis = data.now,
            dayLabelOf = { dayLabel(context, it) }
        )
        if (bitmap != null) views.setImageViewBitmap(R.id.widgetTodayImage, bitmap)
        val count = data.snapshot?.today?.attending?.size ?: 0
        views.setContentDescription(
            R.id.widgetTodayImage,
            if (count > 0) context.getString(R.string.widget_today_count, count)
            else context.getString(R.string.widget_today_name)
        )
        return views
    }

    private fun weekViews(context: Context, data: Data, widthDp: Int, heightDp: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_week)
        views.setOnClickPendingIntent(android.R.id.background, openApp(context))
        val schedule = data.schedule
        val blocker = if (schedule == null || data.snapshot?.blocker == DayAgenda.Blocker.NO_SEMESTER_START) {
            blockerText(context, data)
        } else null
        val week = schedule?.let { DateUtils.currentWeek(it.semesterStart, it.totalWeeks, data.now) } ?: 1
        val bitmap = WeekWidgetRenderer.render(
            context = context,
            schedule = schedule,
            events = data.events,
            leaves = data.leaves,
            week = week,
            blocker = blocker,
            style = data.style,
            widthDp = widthDp,
            heightDp = heightDp,
            nowMillis = data.now
        )
        if (bitmap != null) views.setImageViewBitmap(R.id.widgetWeekImage, bitmap)
        views.setContentDescription(R.id.widgetWeekImage, context.getString(R.string.widget_week_title, week))
        return views
    }

    private fun dayLabel(context: Context, day: DayAgenda.Day): String {
        val name = Leaves.dayName(day.day)
        return when {
            day.offsetDays == 1 -> context.getString(R.string.widget_section_day, context.getString(R.string.widget_tomorrow), name)
            day.offsetDays == 2 -> context.getString(R.string.widget_section_day, context.getString(R.string.widget_day_after), name)
            day.offsetDays < 7 -> name
            else -> {
                val parts = day.dateIso.split("-").mapNotNull { it.toIntOrNull() }
                if (parts.size == 3) context.getString(R.string.widget_date_day, parts[1], parts[2], name) else name
            }
        }
    }
}
