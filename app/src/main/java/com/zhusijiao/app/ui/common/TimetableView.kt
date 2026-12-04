package com.zhusijiao.app.ui.common

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.zhusijiao.app.R
import com.zhusijiao.app.domain.CellColumns
import com.zhusijiao.app.domain.CoupleDay
import com.zhusijiao.app.domain.CoupleFreeTime
import com.zhusijiao.app.domain.Course
import com.zhusijiao.app.domain.CourseAdjustment
import com.zhusijiao.app.domain.DayHoliday
import com.zhusijiao.app.domain.Leave
import com.zhusijiao.app.domain.Leaves
import com.zhusijiao.app.domain.DayMakeup
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.domain.EamsExam
import com.zhusijiao.app.domain.examDisplayWeeks
import com.zhusijiao.app.domain.exams
import com.zhusijiao.app.domain.PersonalEvent
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.domain.ScheduleTime
import com.zhusijiao.app.domain.ScheduleView
import com.zhusijiao.app.domain.TimeSlot
import com.zhusijiao.app.domain.TimetableAppearance
import com.zhusijiao.app.domain.WeekendDisplay
import com.zhusijiao.app.domain.WeekendDisplayMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 周课表视图：
 * 顶部星期/日期（今天深色圆角标记）、左侧节次与上下课时间、课程块（圆角、配色、单双周角标、课程名/教师/地点）。
 * 整周一屏、列宽以 750 设计稿宽度为基准按视图宽度等比换算。
 *
 * 行高、课程块留白与字号由 [TimetableAppearance] 决定（见 [setAppearance]），列宽不可调：
 * 整周一屏是硬约束，列宽恒为「视图宽度减时间列后平分给各天」。
 *
 * 周次切换采用「连续横向分页」：相邻周作为独立页面并排绘制，跟随手指整体平移，
 * 松手后平滑吸附到最近一页（类似拾光课程表的连贯翻页），而非淡入淡出闪现。
 */
class TimetableView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class CourseClick(
        val course: Course,
        val week: Int,
        val adjustment: CourseAdjustment?,
        val occurrence: Occurrence,
        val orphaned: Boolean,
        val backgroundColor: Int,
        val dayName: String,
        val timeText: String,
        val weekSummary: String,
        val holiday: DayHoliday? = null,
        val makeup: DayMakeup? = null,
        val madeUpNote: String? = null,
        /** 情侣周视图里 TA 的课（只读）。 */
        val partner: Boolean = false,
        /** 这节课落在哪条请假里（本机记录，只标自己的课）。 */
        val leave: Leave? = null,
        /** 块所在列的日期（YYYY-MM-DD）；课表没有开学日期时为 null。「这节课请假」用它预填时间。 */
        val dateIso: String? = null
    )

    /** 点击表头某一天（用于查看/设置停课与补课）。 */
    data class DayClick(
        val week: Int,
        val day: Int,
        val date: DateUtils.DayInfo,
        val holiday: DayHoliday?,
        val makeup: DayMakeup?
    )

    /** 点击自定义日程块（本机私有安排，订阅课表同样可编辑）。 */
    data class EventClick(
        val event: PersonalEvent,
        val week: Int,
        val dayName: String,
        val backgroundColor: Int
    )

    enum class Occurrence { NORMAL, MOVED_IN, MOVED_OUT }

    /**
     * 情侣周视图：在基准课表上叠加另一个人的课，按人上色，同一时段都有课时按人分栏
     * （谁在左跟随对换设置，见 [CellColumns.Item.owner]）。
     * 基准课表（[setSchedule] 传入的那份，决定周次与日期）是我的；我还没有课表时基准就是 TA 的，
     * 此时 [baseIsMine] = false。两个人的开学日期可能不同，TA 的周次按同一个周一换算。
     */
    data class CoupleLayer(
        val partner: Schedule?,
        val baseIsMine: Boolean,
        val myName: String,
        val partnerName: String,
        val myFill: Int,
        val myInk: Int,
        val partnerFill: Int,
        val partnerInk: Int,
        /** true：TA 排在左边。 */
        val swapped: Boolean,
        /** false：只看 TA。 */
        val showMine: Boolean,
        /** 给两个人都没课的节次铺底色。 */
        val highlightFree: Boolean,
        val freeColor: Int
    )

    var onCourseClick: ((CourseClick) -> Unit)? = null

    /** 点击日程块：查看/编辑/删除。 */
    var onEventClick: ((EventClick) -> Unit)? = null
    var onExamClick: ((EamsExam) -> Unit)? = null
    private var displayWeekCount = 1

    /** 点击或长按空格子：在该时段新建日程，参数为 (周次, 星期, 节次)。 */
    var onEmptySlotClick: ((week: Int, day: Int, section: Int) -> Unit)? = null

    /** 长按课程块：手动选择课程颜色（仅发布者）。 */
    var onCourseLongClick: ((CourseClick) -> Unit)? = null

    /** 这门课长按有没有事可做；返回 false 时长按既不震动也不回调（如订阅者不能改课表自带课的颜色）。 */
    var canLongClickCourse: (Course) -> Boolean = { true }
    var onDayClick: ((DayClick) -> Unit)? = null
    var onWeekChanged: ((week: Int, isFirst: Boolean, isLast: Boolean) -> Unit)? = null

    /**
     * 翻页过程中逐帧回调：[shownWeek] 是此刻露出更多的那一页，[local] 是它偏离居中的比例
     * （-0.5..0.5，负数表示往左移）。页头的「第 N 周」据此跟着页面一起滑动、渐隐、换字。
     */
    var onPageScroll: ((shownWeek: Int, local: Float) -> Unit)? = null

    private var schedule: Schedule? = null
    private var events: List<PersonalEvent> = emptyList()
    /** 本机的请假记录：请假时段内自己的课画成「今天不上」的样式并标「请假 / 公假」。 */
    private var leaves: List<Leave> = emptyList()
    private var couple: CoupleLayer? = null
    private var paletteMap: Map<String, ScheduleView.Palette> = emptyMap()
    private var week = 1
    private var currentWeekNumber = 1
    private var weekendDisplayMode = WeekendDisplayMode.AUTO

    private var dayCount = WEEKDAY_COUNT
    private var dense = false
    private var sectionsList: List<TimeSlot> = emptyList()

    // 本机外观偏好（格子高度/留白/文字大小、铺满一屏），不随课表同步
    private var appearance = TimetableAppearance.DEFAULT
    /** 课表在页面里的可视高度（px），由外层滚动容器告知，只有「铺满一屏」用得到。 */
    private var viewportHeightPx = 0
    /** 外层滚动容器的竖向滚动偏移（px），用于让星期/日期表头始终吸顶固定。 */
    private var stickyHeaderTop = 0f
    private val headerBottom get() = stickyHeaderTop + headerHeightPx

    // 分页状态：pageOffset 为当前页的水平平移量；secondaryWeek 为并排显示的相邻页。
    // 松手后的吸附、箭头跳转、碰壁回弹都由同一根弹簧驱动，随时可以被手指接住。
    private var pageOffset = 0f
    private var secondaryWeek: Int? = null
    private val pageSpring = Spring(0f, 0.5f)
    private val pageDriver = SpringDriver(this, arrayOf(pageSpring)) {
        pageOffset = pageSpring.value
        dispatchPageScroll()
        invalidate()
    }.also {
        it.onSettled = {
            secondaryWeek = null
            dispatchPageScroll()
            invalidate()
        }
    }

    // 按压反馈：按下的课程块轻轻缩小，松手弹回（0 = 原样，1 = 按到底）
    private var pressedBlock: Block? = null
    private val pressSpring = Spring(0f, 0.002f)
    private val pressDriver = SpringDriver(this, arrayOf(pressSpring)) { invalidate() }.also {
        it.onSettled = { if (pressSpring.value == 0f) pressedBlock = null }
    }

    // 每周渲染缓存（日期、课程块及其文本排版）
    private val weekCache = object : LinkedHashMap<Int, WeekRender>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, WeekRender>?) = size > 6
    }

    // 像素几何
    private var unit = 1f
    private var timeColPx = 0f
    private var dayColPx = 0f
    private var rowHeightPx = 0f
    private var headerHeightPx = 0f
    private var bodyHeightPx = 0f

    private class WeekRender(val week: Int) {
        var dates: List<DateUtils.DayInfo> = emptyList()
        var monthLabel = ""
        var marks: List<Int> = emptyList()
        val blocks = mutableListOf<Block>()
        /** 情侣周视图：TA 这一周对应的周次，与两个人都有空的节次段（星期 → 节次）。 */
        var partnerWeek = 0
        var freeRuns: List<Pair<Int, IntRange>> = emptyList()
    }

    private class Block(
        val course: Course,
        val background: Int,
        val foreground: Int,
        val badge: String,
        val compact: Boolean,
        val col: Int,
        val startSection: Int,
        val span: Int,
        val adjustment: CourseAdjustment? = null,
        val occurrence: Occurrence = Occurrence.NORMAL,
        val displayNote: String? = null,
        val orphaned: Boolean = false,
        val holiday: DayHoliday? = null,
        val makeup: DayMakeup? = null,
        val madeUpNote: String? = null,
        val event: PersonalEvent? = null,
        val exam: EamsExam? = null,
        /** 这节课落在请假时段内：课照常开，只是我不去。 */
        val leave: Leave? = null,
        /** 情侣周视图里块属于谁：[OWNER_ME] / [OWNER_PARTNER]；单人课表恒为 [OWNER_ME]。 */
        val owner: Int = OWNER_ME,
        /** 「是哪一门」的身份色：新版状态样式里停课块、日程块都按它上色（见 [BlockStyles]）。 */
        val tone: Int = background,
        /** 单行精确时间等副信息（如考试起止时间），强制单行显示避免断行和节次误导。 */
        val singleLineSub: String = "",
        /** 卡片固定底栏第一段（如考试地点），不限 2 行优先保证完整显示。 */
        val footerPlace: String = "",
        /** 卡片固定底栏第二段（如座位号），独立成行加粗展示。 */
        val footerHighlight: String = ""
    ) {
        var left = 0f; var top = 0f; var right = 0f; var bottom = 0f
        var nameLayout: StaticLayout? = null
        var teacherLayout: StaticLayout? = null
        var placeLayout: StaticLayout? = null
        var singleLineSubText: String = ""
        var singleLineSubSize: Float = 0f
        var footerPlaceLayout: StaticLayout? = null
        var footerHighlightLayout: StaticLayout? = null
        var footerDividerY: Float = 0f
        var footerContentY: Float = 0f
        var badgeWidth = 0f
        /** 同格分栏时本块所在的栏（0 起，从左到右）与该格的总栏数（1 表示独占整格）。 */
        var column = 0
        var columnCount = 1
        /** 鬼影块的每一节都被当天真要上的块占满：画出来只会从分栏缝里漏出一道灰边，不画也不响应点击。 */
        var buried = false

        /** 「已上」起算时刻（毫秒），只有当天真要上的课才有；日程与鬼影块恒为 [Long.MAX_VALUE]。 */
        var finishedAt = Long.MAX_VALUE
        /** 已经下课（需开「显示已上状态」）：画成鬼影并标「已上」，但仍参与分栏，免得下课那一刻格子跳动。 */
        var finished = false

        /** 「鬼影」块：已调出、整日停课、补课来源日、请假——当天都不上，不参与冲突分栏。 */
        val ghosted: Boolean
            get() = occurrence == Occurrence.MOVED_OUT || holiday != null || madeUpNote != null || leave != null

        /** 画成灰色鬼影样式：当天不上的，或已经上完的。 */
        val faded: Boolean get() = ghosted || finished

        val shownBadge: String get() = if (finished) "已上" else badge
    }

    // ===== 画笔 =====
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val dayNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val timeNumberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val timeClockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val teacherPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val placePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val singleSubPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val footerPlacePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val footerHighlightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 分栏块（同格冲突时左右等分）专用画笔：字号降一档。
    // 必须与常规块分开——StaticLayout 持有 TextPaint 引用，排版与绘制得用同一支笔，
    // 若在循环里反复改同一支笔的字号，先排好的块会被按最后一次的字号画出来。
    private val splitNamePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val splitTeacherPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val splitPlacePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val splitFooterPlacePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val splitFooterHighlightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }

    private val c = { id: Int -> ContextCompat.getColor(context, id) }
    private val colBgWhite = c(R.color.surface)
    private val colCornerBg = c(R.color.tt_corner_bg)
    private val colCornerBorder = c(R.color.tt_corner_border)
    private val colHeadBorder = c(R.color.tt_head_border)
    private val colDayText = c(R.color.tt_day_text)
    private val colTodayText = c(R.color.tt_today_text)
    private val colTodayBg = c(R.color.tt_today_bg)
    private val colSectionBg = c(R.color.tt_section_bg)
    private val colTimeBorder = c(R.color.tt_border)
    private val colTimeNumber = c(R.color.tt_time_number)
    private val colTimeClock = c(R.color.tt_time_clock)
    private val colGridV = c(R.color.tt_grid_v)
    private val colGridH = c(R.color.tt_grid_h)
    private val colPeriodDivider = c(R.color.tt_period_divider)
    private val colEmpty = c(R.color.text_disabled)
    private val colBadgeBg = c(R.color.tt_badge_bg)
    // 默认日程色：冷灰蓝，刻意与 20 色课程色板拉开，一眼能分出「这不是课」
    private val colEventBg = Color.rgb(74, 90, 114)
    private val colEventText = Color.WHITE
    private val colSuspendedBg = Color.rgb(238, 240, 243)
    private val colSuspendedText = Color.rgb(105, 112, 124)
    private val colMarkMakeupText = c(R.color.tt_mark_makeup_text)
    private val colMarkMakeupBg = c(R.color.tt_mark_makeup_bg)
    private val colMarkOffText = c(R.color.tt_mark_off_text)
    private val colMarkOffBg = c(R.color.tt_mark_off_bg)
    private val colTodayColumn = c(R.color.tt_today_col)
    private val colNowLine = c(R.color.couple_now_line)
    private val colAccent = c(R.color.accent)

    /**
     * 点空格子先在那一格画一个虚线「+」占位（周、星期、节次），再点它才真的新建：
     * 课表是天天看的页面，手指碰到空白就弹面板太容易误触。点别处、翻周、刷新都会取消。
     */
    private var pendingSlot: IntArray? = null
    private val pendingRect = RectF()
    private val pendingPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 手势
    private var downX = 0f; private var downY = 0f
    private var dragging = false
    /** 按下时页面已有的平移量（接住滑动中的页面时非 0）与当时露出更多的那一页。 */
    private var dragBase = 0f
    private var anchorWeek = 1
    /** 本次拖动是否已越过翻页阈值（只在越过的那一刻震一下）。 */
    private var pastCommit = false
    private var velocityTracker: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    // 接近拾光 HorizontalPager 的轻扫手感：短距离甩动也翻页，慢拖约 12% 即提交。
    private val flingThresholdPx = 300f * resources.displayMetrics.density

    private val accessibilityHelper = object : ExploreByTouchHelper(this) {
        /** 表头某一天对应的虚拟视图 id：1000 + day - 1（课程块沿用 0..n-1）。 */
        private fun headerDayAt(x: Float): Int? {
            if (dayColPx <= 0f || x <= timeColPx || x >= width) return null
            val day = ((x - timeColPx) / dayColPx).toInt() + 1
            return day.takeIf { it in 1..dayCount }
        }

        private fun headerDescription(day: Int): String {
            val date = renderFor(week).dates.getOrNull(day - 1) ?: return "第 $day 列"
            val s = schedule ?: return "${date.month}月${date.day}日 周${date.name}"
            val makeup = s.makeups.find { it.targetWeek == week && it.targetDay == day }
            val madeUp = s.makeups.find { it.sourceWeek == week && it.sourceDay == day }
            val holiday = s.holidays.find { it.week == week && it.day == day }
            val status = when {
                makeup != null -> "，补第${makeup.sourceWeek}周周${dayName(makeup.sourceDay)}的课"
                madeUp != null -> "，当天课程已补到${madeUpDateText(s, madeUp)}（周${dayName(madeUp.targetDay)}）"
                holiday != null -> "，停课"
                else -> ""
            }
            return "${date.month}月${date.day}日 周${date.name}$status"
        }

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            if (y in stickyHeaderTop..headerBottom) {
                headerDayAt(x)?.let { return DAY_VIEW_BASE + it - 1 }
                return INVALID_ID
            }
            val blocks = renderFor(week).blocks
            return blocks.indexOfLast { !it.buried && x in it.left..it.right && y in it.top..it.bottom }
                .takeIf { it >= 0 } ?: INVALID_ID
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            renderFor(week).blocks.forEachIndexed { i, b -> if (!b.buried) virtualViewIds.add(i) }
            for (day in 1..dayCount) virtualViewIds.add(DAY_VIEW_BASE + day - 1)
        }

        override fun onPopulateEventForVirtualView(virtualViewId: Int, event: AccessibilityEvent) {
            event.contentDescription = when {
                virtualViewId >= DAY_VIEW_BASE -> headerDescription(virtualViewId - DAY_VIEW_BASE + 1)
                else -> renderFor(week).blocks.getOrNull(virtualViewId)?.let { blockDescription(it) }
            }
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            if (virtualViewId >= DAY_VIEW_BASE) {
                val day = virtualViewId - DAY_VIEW_BASE + 1
                val left = timeColPx + (day - 1) * dayColPx
                node.contentDescription = headerDescription(day)
                node.className = android.widget.Button::class.java.name
                node.isClickable = true
                node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
                node.setBoundsInParent(
                    Rect(left.toInt(), stickyHeaderTop.roundToInt(), (left + dayColPx).toInt(), headerBottom.roundToInt())
                )
                return
            }
            val block = renderFor(week).blocks.getOrNull(virtualViewId) ?: return
            node.contentDescription = blockDescription(block)
            node.className = android.widget.Button::class.java.name
            node.isClickable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            node.setBoundsInParent(Rect(block.left.toInt(), block.top.toInt(), block.right.toInt(), block.bottom.toInt()))
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
            if (virtualViewId >= DAY_VIEW_BASE) {
                openDay(virtualViewId - DAY_VIEW_BASE + 1)
                return true
            }
            val block = renderFor(week).blocks.getOrNull(virtualViewId) ?: return false
            openBlock(renderFor(week), block)
            return true
        }
    }

    init {
        setBackgroundColor(colBgWhite)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        ViewCompat.setAccessibilityDelegate(this, accessibilityHelper)
    }

    // ===== 对外接口 =====

    fun setSchedule(
        schedule: Schedule?,
        events: List<PersonalEvent> = emptyList(),
        jumpToCurrent: Boolean = true,
        weekendMode: WeekendDisplayMode = WeekendDisplayMode.AUTO,
        leaves: List<Leave> = emptyList()
    ) {
        // 同一份课表重建（调课、停课保存后）时，留住旧的这一页，重建后对比出变化播过渡
        val previous = this.schedule
        val previousWeek = week
        val oldRender = if (previous != null && schedule != null && previous.id == schedule.id) weekCache[week] else null
        cancelStateEffects()
        cancelIntro()
        this.schedule = schedule
        val exams = if (onExamClick != null) schedule?.exams.orEmpty() else emptyList()
        displayWeekCount = if (onExamClick != null) schedule?.examDisplayWeeks ?: 1 else schedule?.totalWeeks ?: 1
        this.events = events
        this.leaves = leaves
        weekendDisplayMode = weekendMode
        stopPaging()
        weekCache.clear()
        accessibilityHelper.invalidateRoot()
        if (schedule == null) {
            invalidate(); return
        }
        // 调课快照中的课程名也纳入配色，孤儿课（原课程已删除）不会回退到他人颜色
        paletteMap = ScheduleView.buildCoursePaletteMap(
            schedule.courses + schedule.adjustments.map { it.courseSnapshot },
            schedule.courseColors
        )
        sectionsList = visibleSections(schedule, events, exams).let { mine ->
            // 情侣周视图按两个人里用到的最多节次显示
            val partner = couple?.partner?.let { visibleSections(it) }
            if (partner != null && partner.size > mine.size) partner else mine
        }
        currentWeekNumber = DateUtils.currentWeek(schedule.semesterStart, displayWeekCount)
        if (jumpToCurrent) week = currentWeekNumber
        week = week.coerceIn(1, max(1, displayWeekCount))
        dayCount = dayCountFor(week)
        dense = dayCount > WEEKDAY_COUNT
        val fresh = renderFor(week)
        if (oldRender != null && previous != null && week == previousWeek) startStateEffects(previous, schedule, oldRender, fresh)
        requestLayout()
        invalidate()
        notifyWeek()
    }

    /**
     * 开关情侣周视图（null 为普通单人课表）。必须在 [setSchedule] 之前调用：
     * 节次、周末列数、分栏都要按两个人一起算，由随后的 setSchedule 统一重算。
     */
    fun setCouple(layer: CoupleLayer?) {
        couple = layer
        weekCache.clear()
    }

    /** 切换周末显示模式，不改变当前周次。 */
    fun setWeekendDisplayMode(mode: WeekendDisplayMode) {
        weekendDisplayMode = mode
        if (applyDayCountForWeek(week)) renderFor(week)
        invalidate()
    }

    /** 应用本机课表外观偏好：立刻重新测量、重排已缓存的各周并重绘，不改变当前周次。 */
    fun setAppearance(value: TimetableAppearance) {
        if (value == appearance) return
        appearance = value
        refreshMetrics()
    }

    /** 当前行高（px），供外层在改档位后按比例换算滚动位置，保持用户正在看的节次不跳。 */
    fun currentRowHeightPx(): Float = rowHeightPx

    /**
     * 由外层滚动容器告知课表的可视高度（px），供「铺满一屏」平分行高。
     * 容器高度变化（如系统字体缩放、分屏）时再调一次即可。
     */
    fun setViewportHeight(px: Int) {
        if (px == viewportHeightPx) return
        viewportHeightPx = px
        if (appearance.fitScreen) refreshMetrics()
    }

    /** 由外层滚动容器在竖向滚动时告知当前 scrollY，让星期/日期表头始终吸顶固定。 */
    fun setScrollOffset(scrollY: Int) {
        val next = max(0f, scrollY.toFloat())
        if (next == stickyHeaderTop) return
        stickyHeaderTop = next
        accessibilityHelper.invalidateRoot()
        invalidate()
    }

    /** 几何参数变化后的统一收尾：重算尺寸、重排缓存、刷新无障碍节点。 */
    private fun refreshMetrics() {
        if (width > 0) {
            applyMetrics(width)
            weekCache.values.forEach { layoutBlocks(it) }
        }
        accessibilityHelper.invalidateRoot()
        requestLayout()
        invalidate()
    }

    /** 当前这一周有没有样式受「停课与日程的样式」影响的块（停课、已调出、调入、补课、日程）。 */
    fun currentWeekHasStateBlocks(): Boolean {
        if (schedule == null) return false
        return renderFor(week).blocks.any {
            it.ghosted || it.event != null || it.occurrence == Occurrence.MOVED_IN || it.makeup != null
        }
    }

    /**
     * 打开本页第 [day] 列上某节课或日程的详情，与直接点那个块一样；课表页的「下一节课」提示条用它。
     * 同名的块有多个时按开始时间 [startTime] 挑；找不到返回 false。
     */
    fun openBlockAt(day: Int, title: String, isEvent: Boolean, startTime: String): Boolean {
        if (schedule == null) return false
        val render = renderFor(week)
        val candidates = render.blocks.filter { b ->
            !b.buried && b.exam == null && b.col == day && b.holiday == null && b.madeUpNote == null && b.leave == null &&
                b.occurrence != Occurrence.MOVED_OUT &&
                if (isEvent) b.event?.title?.trim() == title else b.event == null && b.course.name.trim() == title
        }
        val hit = candidates.firstOrNull { blockStartTime(it) == startTime } ?: candidates.firstOrNull() ?: return false
        openBlock(render, hit)
        return true
    }

    /**
     * 首页「今日视图」点击课程或日程卡片时调用：直接复用周课表同源的详情打开逻辑（含请假、调课、补课、停课）。
     */
    fun openDayItem(day: Int, title: String, isEvent: Boolean, startSection: Int): Boolean {
        if (schedule == null) return false
        val render = renderFor(week)
        val candidates = render.blocks.filter { b ->
            !b.buried && b.exam == null && b.col == day &&
                if (isEvent) b.event?.title?.trim() == title else b.event == null && b.course.name.trim() == title
        }
        val hit = candidates.firstOrNull { it.startSection == startSection } ?: candidates.firstOrNull() ?: return false
        openBlock(render, hit)
        return true
    }

    private fun blockStartTime(b: Block): String? {
        b.event?.startTime?.let { return it }
        val section = b.event?.startSection ?: b.course.startSection
        return sectionsList.find { it.number == section }?.startTime
    }

    fun goToWeek(target: Int) {
        if (schedule == null) return
        val clamped = target.coerceIn(1, max(1, displayWeekCount))
        if (clamped == week) return
        jumpTo(clamped)
    }

    fun previousWeek() {
        if (week > 1) jumpTo(week - 1) else edgeBounce(-1)
    }

    fun nextWeek() {
        if (schedule == null) return
        if (week < displayWeekCount) jumpTo(week + 1) else edgeBounce(1)
    }

    // ===== 分页动画 =====

    /**
     * 非拖拽式跳转（箭头 / 周次面板）：旧页作为相邻页一起滑出，新页滑入，保持连贯。
     * 上一次翻页还没落定时从当前位置接着走，不先跳回原位。
     */
    private fun jumpTo(target: Int) {
        val old = week
        val w = width.toFloat()
        pageDriver.stop()
        applyDayCountForWeek(target)
        secondaryWeek = old
        week = target
        pageOffset = (pageOffset + if (target > old) w else -w).coerceIn(-w, w)
        notifyWeek()
        settleTo(0f, pageSpring.velocity, PAGE_JUMP)
    }

    /** 首/末周再点箭头：给页面一个朝外的初速，弹簧自己推出去一小段再拉回来。 */
    private fun edgeBounce(direction: Int) {
        if (!Motion.enabled() || width == 0) return
        pageDriver.stop()
        // 临界阻尼弹簧从 0 出发的最远位移 = v / (ω·e)，据此反推出走到 6% 页宽所需的初速
        val omega = sqrt(PAGE_EDGE.stiffness)
        val push = width * EDGE_BOUNCE_FRACTION * omega * Math.E.toFloat()
        settleTo(0f, if (direction > 0) -push else push, PAGE_EDGE)
    }

    /**
     * 松手：以按下时露出更多的那一页为起点，按位移或甩动方向决定落到哪一页；
     * 手指的速度原样交给弹簧，甩得快落得快，慢慢拖就柔和落位。
     */
    private fun settleAfterDrag(velocityX: Float) {
        val w = width.toFloat()
        val sec = secondaryWeek
        val distanceCommit = commitDistance()
        val delta = pageOffset - restOffsetOf(anchorWeek)
        val flingNext = velocityX < -flingThresholdPx
        val flingPrev = velocityX > flingThresholdPx
        val goNext = flingNext || (delta <= -distanceCommit && !flingPrev)
        val goPrev = flingPrev || (delta >= distanceCommit && !flingNext)
        val wanted = when {
            goNext -> anchorWeek + 1
            goPrev -> anchorWeek - 1
            else -> anchorWeek
        }
        val target = if (wanted == week || wanted == sec) wanted else anchorWeek
        if (target != week && sec != null) {
            // 换「当前页」：把坐标系挪到目标页上，画面不动，接着弹到 0
            val old = week
            applyDayCountForWeek(target)
            pageOffset += if (target > old) w else -w
            secondaryWeek = old
            week = target
            notifyWeek()
        }
        settleTo(0f, velocityX, PAGE_SETTLE)
    }

    /**
     * 从 [pageOffset] 弹向 [target]。朝目标的速度只保留「不会冲过头」的那部分：
     * 冲过 0 会露出另一侧没有画的空白（碰壁回弹本来就是朝外推，不受此限）。
     */
    private fun settleTo(target: Float, velocity: Float, spec: SpringSpec) {
        if (!Motion.enabled()) {
            stopPaging()
            dispatchPageScroll()
            invalidate()
            return
        }
        val distance = target - pageOffset
        val v = if (velocity * distance <= 0f) {
            velocity
        } else {
            val limit = sqrt(spec.stiffness) * abs(distance)
            velocity.coerceIn(-limit, limit)
        }
        pageSpring.jumpTo(pageOffset)
        pageSpring.springTo(target, spec, v)
        pageDriver.start()
    }

    /** 停下所有翻页动画并回到静止状态（换课表、关掉动画时用）。 */
    private fun stopPaging() {
        pageDriver.stop()
        pageSpring.jumpTo(0f)
        pageOffset = 0f
        secondaryWeek = null
    }

    /** 某一页落定时 [pageOffset] 的值：当前页在 0，相邻页在 ±页宽。 */
    private fun restOffsetOf(page: Int): Float = when {
        page == week -> 0f
        page > week -> -width.toFloat()
        else -> width.toFloat()
    }

    /** 此刻露出更多的那一页。 */
    private fun shownWeek(): Int {
        val sec = secondaryWeek ?: return week
        return if (abs(pageOffset) > width / 2f) sec else week
    }

    private fun commitDistance(): Float = min(width * 0.12f, 48f * resources.displayMetrics.density)

    private fun dispatchPageScroll() {
        val cb = onPageScroll ?: return
        val w = width.toFloat()
        if (w <= 0f || schedule == null) return
        val shown = shownWeek()
        cb(shown, (pageOffset - restOffsetOf(shown)) / w)
    }

    private fun notifyWeek() {
        if (schedule == null) return
        pendingSlot?.let { if (it[0] != week) pendingSlot = null }
        onWeekChanged?.invoke(week, week <= 1, week >= displayWeekCount)
        // 页头文字跟随的是「露出更多的那一页」，可能还不是刚提交的这一周
        dispatchPageScroll()
        accessibilityHelper.invalidateRoot()
    }

    /** 自动模式下切周可能在 5/7 列之间变化；列数变化时统一清空与列宽有关的缓存。 */
    private fun applyDayCountForWeek(targetWeek: Int): Boolean {
        if (schedule == null) return false
        val target = dayCountFor(targetWeek)
        if (target == dayCount) return false
        dayCount = target
        dense = dayCount > WEEKDAY_COUNT
        weekCache.clear()
        accessibilityHelper.invalidateRoot()
        requestLayout()
        return true
    }

    // ===== 每周渲染缓存 =====

    private fun renderFor(w: Int): WeekRender = weekCache.getOrPut(w) { buildRender(w) }

    /** 这一周要画的「我的」课表：普通模式就是基准课表；情侣周视图里只看 TA、或我还没有课表时为 null。 */
    private fun mineFor(): Schedule? {
        val layer = couple ?: return schedule
        return if (layer.baseIsMine && layer.showMine) schedule else null
    }

    /** 情侣周视图里 TA 的课表与它在基准第 [w] 周对应的周次（按同一个周一换算）；普通模式为 null。 */
    private fun partnerFor(w: Int): Pair<Schedule, Int>? {
        val layer = couple ?: return null
        val base = schedule ?: return null
        if (!layer.baseIsMine) return base to w
        val partner = layer.partner ?: return null
        val monday = DateUtils.datesForWeek(base.semesterStart, w).firstOrNull()?.iso ?: return null
        return partner to (CoupleDay.weekOf(partner, monday) ?: return null)
    }

    /** 第 [w] 周显示几列：两个人任何一方周末有安排就展开。 */
    private fun dayCountFor(w: Int): Int {
        val base = schedule
        if (onExamClick != null && base != null && base.exams.isNotEmpty()) {
            val weekend = DateUtils.datesForWeek(base.semesterStart, w).drop(WEEKDAY_COUNT).map { it.iso }
            if (base.exams.any { it.date in weekend }) return WeekendDisplay.FULL_WEEK_COUNT
        }
        val mine = mineFor()?.let { WeekendDisplay.dayCount(it, w, weekendDisplayMode, events) } ?: WEEKDAY_COUNT
        val partner = partnerFor(w)?.let { (p, pw) -> WeekendDisplay.dayCount(p, pw, weekendDisplayMode) } ?: WEEKDAY_COUNT
        return max(mine, partner)
    }

    private fun buildRender(w: Int): WeekRender {
        val s = schedule ?: return WeekRender(w)
        val r = WeekRender(w)
        val all = DateUtils.datesForWeek(s.semesterStart, w)
        r.dates = all.take(dayCount)
        r.monthLabel = if (r.dates.isNotEmpty()) "${r.dates[0].month}月" else ""
        val layer = couple
        // 表头「补/休」角标只标我自己课表的调休；只看 TA 时不标
        r.marks = if (layer == null || (layer.baseIsMine && layer.showMine)) marksFor(s, w) else List(dayCount) { 0 }
        val mine = mineFor()
        if (mine != null) {
            addScheduleBlocks(r, mine, w, OWNER_ME) { course ->
                if (layer != null) ScheduleView.Palette(layer.myFill, layer.myInk)
                else paletteMap[course.name] ?: ScheduleView.COURSE_PALETTES[0]
            }
            addEventBlocks(r, w, layer)
            if (onExamClick != null) addExamBlocks(r, mine.exams, w)
        }
        val partner = partnerFor(w)
        if (partner != null && layer != null) {
            r.partnerWeek = partner.second
            addScheduleBlocks(r, partner.first, partner.second, OWNER_PARTNER) {
                ScheduleView.Palette(layer.partnerFill, layer.partnerInk)
            }
        }
        // 「已上」起算时刻：块所在列的日期 + 末节下课时间（补课块在目标日，所以按列取日期）
        r.blocks.forEach { b ->
            if (b.event != null || b.exam != null || b.ghosted) return@forEach
            val endTime = sectionsList.find { it.number == b.startSection + b.span - 1 }?.endTime
            b.finishedAt = ScheduleTime.finishedAtMillis(r.dates.getOrNull(b.col - 1)?.iso, endTime) ?: Long.MAX_VALUE
        }
        refreshFinished(r)
        // 鬼影块垫底：绘制、点击命中、无障碍命中都按列表顺序后者优先，
        // 否则排在后面的「已调出」灰块会盖住同一格里当天真正要上的课。
        r.blocks.sortBy { if (it.ghosted) 0 else 1 }
        // 情侣周视图：两个人都有课表时，给两个人都没课的节次铺底色（停课的课不算占用）
        if (layer != null && layer.highlightFree && mine != null && partner != null) {
            r.freeRuns = (1..dayCount).flatMap { day ->
                val busy = r.blocks
                    .filter { !it.ghosted && it.col == day }
                    .flatMap { it.startSection until it.startSection + it.span }
                    .toSet()
                CoupleFreeTime.freeSectionRuns(busy, sectionsList.size).map { day to it }
            }
        }
        layoutBlocks(r)
        return r
    }

    /** 表头日历角标：补课日、补课来源日（已补）、停课日。 */
    private fun marksFor(s: Schedule, w: Int): List<Int> {
        val holidayDays = s.holidays.filter { it.week == w }.map { it.day }.toSet()
        val madeUpDays = s.makeups.filter { it.sourceWeek == w }.map { it.sourceDay }.toSet()
        return (1..dayCount).map { day ->
            when {
                s.makeups.any { it.targetWeek == w && it.targetDay == day } -> MARK_MAKEUP
                day in madeUpDays -> MARK_MADE_UP
                day in holidayDays -> MARK_OFF
                else -> 0
            }
        }
    }

    /**
     * 一份课表第 [w] 周的课：正常课（已调出、停课、补课来源日画成鬼影）、调入的课、补课日搬来的课。
     * 普通课表与情侣周视图的两个人共用，[paletteOf] 决定颜色，[owner] 标明属于谁。
     */
    private fun addScheduleBlocks(
        r: WeekRender,
        s: Schedule,
        w: Int,
        owner: Int,
        paletteOf: (Course) -> ScheduleView.Palette
    ) {
        val movedOut = s.adjustments.associateBy { it.courseId to it.sourceWeek }
        val holidayByDay = s.holidays.filter { it.week == w }.associateBy { it.day }
        // 双向关联：来源日（课被移走的那天）也要标出「已补」并指向补课日
        val madeUpByDay = s.makeups
            .filter { it.sourceWeek == w }
            .sortedWith(compareBy({ it.targetWeek }, { it.targetDay }))
            .associateBy { it.sourceDay }
        s.courses.forEach { course ->
            if (!course.weeks.contains(w) || course.day > dayCount) return@forEach
            val palette = paletteOf(course)
            val span = course.endSection - course.startSection + 1
            val adjustment = movedOut[course.id to w]
            val holiday = holidayByDay[course.day]
            val madeUp = madeUpByDay[course.day]
            // 已调出的单课 / 补课来源日 / 整日停课都用「鬼影」样式：不再是正常的课上。
            val ghosted = adjustment != null || holiday != null || madeUp != null
            // 本来就不上的课不用再标请假
            val leave = if (ghosted) null else leaveOf(r, s, owner, course.day, course)
            val madeUpDate = madeUp?.let { madeUpDateText(s, it) }
            r.blocks += Block(
                course = course,
                // 停课、已调出、已补的块也保留课程色：新版样式按课程色画虚线，经典样式在绘制时换成灰色
                background = palette.background,
                foreground = palette.foreground,
                badge = when {
                    adjustment != null -> "已调出"
                    madeUp != null -> "已补"
                    holiday != null -> "停课"
                    leave != null -> leave.type.label
                    else -> ScheduleView.alternatingWeekBadge(course.weeks)
                },
                compact = span == 1,
                col = course.day,
                startSection = course.startSection,
                span = span,
                adjustment = adjustment,
                occurrence = if (adjustment == null) Occurrence.NORMAL else Occurrence.MOVED_OUT,
                displayNote = adjustment?.let {
                    "→ 第 ${it.targetWeek} 周周${dayName(it.targetDay)} ${it.targetStartSection}–${it.targetEndSection} 节"
                } ?: madeUp?.let { "→ ${madeUpDate}（周${dayName(it.targetDay)}）补课" },
                holiday = holiday.takeIf { madeUp == null },
                madeUpNote = madeUp?.let {
                    "该日课表已整体调整到 $madeUpDate（周${dayName(it.targetDay)}）补课，当天不上课。"
                },
                leave = leave,
                owner = owner
            )
        }
        s.adjustments.filter { it.targetWeek == w && it.targetDay <= dayCount }.forEach { adjustment ->
            val base = s.courses.find { it.id == adjustment.courseId }
            val course = adjustment.targetCourse(base)
            val palette = paletteOf(course)
            val leave = leaveOf(r, s, owner, course.day, course)
            r.blocks += Block(
                course = course,
                background = palette.background,
                foreground = palette.foreground,
                badge = leave?.type?.label ?: "调课",
                compact = course.startSection == course.endSection,
                col = course.day,
                startSection = course.startSection,
                span = course.endSection - course.startSection + 1,
                adjustment = adjustment,
                occurrence = Occurrence.MOVED_IN,
                orphaned = base == null,
                leave = leave,
                owner = owner
            )
        }
        // 补课日：在目标日完整补上来源日当天的课（已被手动调离来源日的单课除外）。
        s.makeups.filter { it.targetWeek == w && it.targetDay <= dayCount }.forEach { makeup ->
            s.courses.forEach { course ->
                if (!course.weeks.contains(makeup.sourceWeek) || course.day != makeup.sourceDay ||
                    course.day > dayCount || movedOut.containsKey(course.id to makeup.sourceWeek)
                ) return@forEach
                val palette = paletteOf(course)
                val leave = leaveOf(r, s, owner, makeup.targetDay, course)
                r.blocks += Block(
                    course = course,
                    background = palette.background,
                    foreground = palette.foreground,
                    badge = leave?.type?.label ?: "补课",
                    compact = course.startSection == course.endSection,
                    col = makeup.targetDay,
                    startSection = course.startSection,
                    span = course.endSection - course.startSection + 1,
                    makeup = makeup,
                    leave = leave,
                    owner = owner
                )
            }
            s.adjustments.filter {
                it.targetWeek == makeup.sourceWeek && it.targetDay == makeup.sourceDay
            }.forEach { adjustment ->
                val base = s.courses.find { it.id == adjustment.courseId }
                val course = adjustment.targetCourse(base)
                if (course.day > dayCount) return@forEach
                val palette = paletteOf(course)
                val leave = leaveOf(r, s, owner, makeup.targetDay, course)
                r.blocks += Block(
                    course = course,
                    background = palette.background,
                    foreground = palette.foreground,
                    badge = leave?.type?.label ?: "补课",
                    compact = course.startSection == course.endSection,
                    col = makeup.targetDay,
                    startSection = course.startSection,
                    span = course.endSection - course.startSection + 1,
                    makeup = makeup,
                    orphaned = base == null,
                    leave = leave,
                    owner = owner
                )
            }
        }
    }

    /**
     * 第 [col] 列的这节课是否落在我的请假时段内。只标我自己的课（TA 的请假这台手机上没有），
     * 课表没有开学日期时推不出日期，也不标。
     */
    private fun leaveOf(r: WeekRender, s: Schedule, owner: Int, col: Int, course: Course): Leave? {
        if (owner != OWNER_ME || leaves.isEmpty()) return null
        return Leaves.leaveFor(leaves, s, r.dates.getOrNull(col - 1)?.iso, course)
    }

    /**
     * 自定义日程：本机私有安排，与课程重叠时由 assignColumns 左右分栏（左课右程）。
     * 停课/补课不影响日程——停的是课，社团活动照常，所以这里不做任何鬼影处理。
     * 情侣周视图里日程用本人颜色的浅色版，和自己的课有关联又一眼分得开。
     */
    private fun addEventBlocks(r: WeekRender, w: Int, layer: CoupleLayer?) {
        events.forEach { event ->
            if (!event.occursIn(w) || event.day > dayCount) return@forEach
            val manual = ScheduleView.manualPalette(event.color)
            r.blocks += Block(
                course = Course(
                    id = event.id,
                    name = event.title,
                    // 复用课程块的「教师」槽位放自定义时间行，「地点」槽位仍放地点
                    teacher = event.blockTimeText(sectionsList).orEmpty(),
                    position = event.position,
                    day = event.day,
                    startSection = event.startSection,
                    endSection = event.endSection,
                    weeks = event.weeks
                ),
                background = when {
                    layer != null -> blend(layer.myFill, Color.WHITE, 0.55f)
                    else -> manual?.background ?: colEventBg
                },
                foreground = when {
                    layer != null -> layer.myInk
                    else -> manual?.foreground ?: colEventText
                },
                badge = context.getString(R.string.event_badge),
                compact = event.span == 1,
                col = event.day,
                startSection = event.startSection,
                span = event.span,
                event = event,
                tone = manual?.background ?: layer?.myFill ?: BlockStyles.DEFAULT_EVENT_COLOR
            )
        }
    }

    private fun addExamBlocks(render: WeekRender, exams: List<EamsExam>, week: Int) {
        val manualColors = schedule?.courseColors.orEmpty()
        val fallbackBg = c(R.color.danger)
        for (exam in exams) {
            val column = render.dates.indexOfFirst { it.iso == exam.date } + 1
            if (column == 0) continue
            val span = ScheduleTime.sectionSpanFor(exam.startTime, exam.endTime, sectionsList)
            val seat = exam.seat.takeIf { it.isNotBlank() }?.let { context.getString(R.string.exam_seat, it) }.orEmpty()
            val palette = paletteMap[exam.courseName] ?: ScheduleView.manualPalette(manualColors[exam.courseName])
            val bg = palette?.background ?: fallbackBg
            val fg = palette?.foreground ?: Color.WHITE
            render.blocks += Block(
                course = Course(
                    name = exam.courseName,
                    teacher = "",
                    position = exam.position,
                    day = column,
                    startSection = span.first,
                    endSection = span.last,
                    weeks = listOf(week)
                ),
                background = bg,
                foreground = fg,
                badge = context.getString(R.string.exam_badge),
                compact = span.first == span.last,
                col = column,
                startSection = span.first,
                span = span.last - span.first + 1,
                exam = exam,
                tone = bg,
                singleLineSub = "${exam.startTime}-${exam.endTime}",
                footerPlace = exam.position,
                footerHighlight = seat
            )
        }
    }

    private fun blend(color: Int, toward: Int, amount: Float): Int {
        fun mix(shift: Int) = ((color shr shift and 0xff) * (1f - amount) + (toward shr shift and 0xff) * amount)
            .roundToInt().coerceIn(0, 255)
        return (0xff shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    /** 按当前时间刷新各块的「已上」状态；有变化返回 true（角标文字变了，调用方需重排）。 */
    private fun refreshFinished(render: WeekRender, now: Long = System.currentTimeMillis()): Boolean {
        var changed = false
        render.blocks.forEach { b ->
            val finished = appearance.showFinished && now >= b.finishedAt
            if (finished != b.finished) {
                b.finished = finished
                changed = true
            }
        }
        return changed
    }

    /** 当前页下一节课下课的那一刻重绘一次，课表开着也能按分钟变成「已上」。 */
    private fun scheduleFinishedTick(render: WeekRender) {
        removeCallbacks(finishedTick)
        if (!appearance.showFinished) return
        val now = System.currentTimeMillis()
        val next = render.blocks.filter { it.finishedAt != Long.MAX_VALUE && it.finishedAt > now }
            .minOfOrNull { it.finishedAt } ?: return
        postDelayed(finishedTick, next - now + FINISHED_TICK_SLACK_MS)
    }

    private val finishedTick = Runnable { invalidate() }

    // ===== 测量与几何 =====

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        applyMetrics(if (width > 0) width else resources.displayMetrics.widthPixels)
        setMeasuredDimension(width, (headerHeightPx + bodyHeightPx).roundToInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            applyMetrics(w)
            weekCache.values.forEach { layoutBlocks(it) }
        }
    }

    /** 按视图宽度算出等比单位、表头高度、行高与表体高度。 */
    private fun applyMetrics(widthPx: Int) {
        unit = widthPx / 750f
        headerHeightPx = rpx(HEADER_HEIGHT_RPX)
        val rows = if (sectionsList.isNotEmpty()) sectionsList.size else MIN_SECTIONS
        rowHeightPx = rpx(rowHeightRpx(rows))
        bodyHeightPx = rows * rowHeightPx
    }

    /**
     * 当前行高（设计稿单位）：开启「铺满一屏」时把可视高度减去表头后平分给各节次，
     * 拿不到可视高度（容器还没布局）时退回高度档位，不会出现 0 高度的空白课表。
     */
    private fun rowHeightRpx(rows: Int): Float {
        if (!appearance.fitScreen || viewportHeightPx <= 0 || unit <= 0f) return appearance.rowHeightRpx
        return TimetableAppearance.fitRowHeightRpx(viewportHeightPx / unit - HEADER_HEIGHT_RPX, rows)
    }

    private fun rpx(v: Float) = v * unit

    /** 课程块四周留白：越大块越瘦，格线露出越多。 */
    private fun blockMarginPx() = rpx(appearance.blockMarginRpx)

    /** 课程块内左右、顶部内边距；七列时收窄一档，分栏块再减半把宽度让给文字。 */
    private fun blockPadH(split: Boolean = false): Float {
        val base = if (dense) rpx(7f) else rpx(10f)
        return if (split) base * 0.5f else base
    }

    private fun blockPadTop(split: Boolean = false): Float {
        val base = if (dense) rpx(9f) else rpx(11f)
        return if (split) base * 0.8f else base
    }

    /** 单双周角标行高；字号随文字档位缩放，排版与绘制共用同一份计算。 */
    private fun badgeHeightPx() = badgePaint.textSize * 1.3f + rpx(4f)

    /**
     * 分栏：同一格里当周真要上的块（课与课、课与日程）重叠时左右等分，栏间留 [SPLIT_GAP_RPX] 的缝。
     * 栏号由 [CellColumns] 计算：课在左、日程在右，重修课与原班课撞在一起时两门都看得见、点得到。
     *
     * 鬼影块（停课/已调出/补课来源日）当天不上课，不参与分栏，垫在底下；
     * 若它每一节都被真要上的块占满，就标记为 [Block.buried] 不再绘制。
     */
    private fun assignColumns(blocks: List<Block>) {
        val live = blocks.filterNot { it.ghosted }
        val slots = CellColumns.assign(live.map {
            CellColumns.Item(it.col, it.startSection, it.startSection + it.span - 1, it.event != null, laneOf(it))
        })
        blocks.forEach { it.column = 0; it.columnCount = 1; it.buried = false }
        live.forEachIndexed { i, b ->
            b.column = slots[i].column
            b.columnCount = slots[i].columnCount
        }
        blocks.forEach { ghost ->
            if (!ghost.ghosted) return@forEach
            ghost.buried = (ghost.startSection until ghost.startSection + ghost.span).all { section ->
                live.any { it.col == ghost.col && section in it.startSection until it.startSection + it.span }
            }
        }
    }

    /** 情侣周视图的分道：排在左边的人为 0。普通课表恒为 0。 */
    private fun laneOf(block: Block): Int {
        val layer = couple ?: return 0
        return if ((block.owner == OWNER_PARTNER) == layer.swapped) 0 else 1
    }

    private fun layoutBlocks(render: WeekRender) {
        if (width <= 0) return
        timeColPx = rpx(timeColumnRpx(dayCount))
        dayColPx = (width - timeColPx) / dayCount
        // 文字档位（小/标准/大）统一缩放四个字号；七列的降档系数保留，两者相乘
        val scale = appearance.textScale
        namePaint.textSize = rpx((if (dense) 21.5f else 24f) * scale)
        // 次行 1（教室地点 / 日程时间 / 调课摘要）提高可读性，保证赶课一眼看清教室
        teacherPaint.textSize = rpx((if (dense) 17.5f else 19.5f) * scale)
        // 次行 2（教师名或日程地点）略小一档形成清晰层级
        placePaint.textSize = rpx((if (dense) 15.5f else 17f) * scale)
        // 卡片固定底栏（考试地点与座位号）
        footerPlacePaint.textSize = rpx((if (dense) 16.5f else 18f) * scale)
        footerHighlightPaint.textSize = rpx((if (dense) 17f else 18.5f) * scale)
        badgePaint.textSize = rpx(BADGE_TEXT_RPX * scale)
        // 分栏块最多只有半格宽，字号统一降到七列档；七列本就窄，再乘一档收缩系数
        val splitScale = scale * if (dense) SPLIT_DENSE_SCALE else 1f
        splitNamePaint.textSize = rpx(21f * splitScale)
        splitTeacherPaint.textSize = rpx(17f * splitScale)
        splitPlacePaint.textSize = rpx(15f * splitScale)
        splitFooterPlacePaint.textSize = rpx(15.5f * splitScale)
        splitFooterHighlightPaint.textSize = rpx(16f * splitScale)

        assignColumns(render.blocks)
        val margin = blockMarginPx()
        val gap = rpx(SPLIT_GAP_RPX)
        render.blocks.forEach { b ->
            val split = b.columnCount > 1
            val colLeft = timeColPx + (b.col - 1) * dayColPx
            if (split) {
                val count = b.columnCount
                val each = max(1f, (dayColPx - margin * 2f - gap * (count - 1)) / count)
                b.left = colLeft + margin + b.column * (each + gap)
                b.right = b.left + each
            } else {
                b.left = colLeft + margin
                b.right = colLeft + dayColPx - margin
            }
            b.top = headerHeightPx + (b.startSection - 1) * rowHeightPx + margin
            b.bottom = headerHeightPx + (b.startSection - 1 + b.span) * rowHeightPx - margin
            val padH = blockPadH(split)
            val padTop = blockPadTop(split)
            val contentWidth = max(1, (b.right - b.left - padH * 2).roundToInt())
            // 分栏块窄到放不下角标，一律省掉只留标题；详情抽屉里给全。
            b.badgeWidth = if (!split && b.shownBadge.isNotEmpty() && !b.compact) {
                badgePaint.measureText(b.shownBadge) + rpx(14f)
            } else {
                0f
            }
            val badgeUsed = if (b.badgeWidth > 0f) badgeHeightPx() + rpx(5f) else 0f
            val innerH = (b.bottom - b.top) - padTop * 2f
            val currentNamePaint = if (split) splitNamePaint else namePaint

            // 1. 若启用固定底栏（考试时间、地点与座位号）：自底向上优先排满底栏，同排卡片底栏水平对齐
            b.footerPlaceLayout = null
            b.footerHighlightLayout = null
            b.footerDividerY = 0f
            b.footerContentY = 0f
            b.singleLineSubText = ""
            b.singleLineSubSize = 0f

            val hasFooter = b.singleLineSub.isNotBlank() || b.footerPlace.isNotBlank() || b.footerHighlight.isNotBlank()
            var footerTotalH = 0f
            if (hasFooter) {
                val fPlacePaint = if (split) splitFooterPlacePaint else footerPlacePaint
                val fHighPaint = if (split) splitFooterHighlightPaint else footerHighlightPaint
                val minNameH = buildLayout(b.course.name, currentNamePaint, contentWidth, 1, 1.15f).height.toFloat()
                val dividerPadTop = rpx(3f)
                val dividerThickness = max(1f, rpx(1.2f))
                val dividerPadBottom = rpx(3.5f)
                val dividerTotal = dividerPadTop + dividerThickness + dividerPadBottom
                val itemGap = rpx(2f)
                // 底栏最大可用高度：至少给顶部角标和 1 行课程名留出空间
                var footerAvailH = max(0f, innerH - badgeUsed - minNameH - dividerTotal)

                val highLayout = if (b.footerHighlight.isNotBlank() && footerAvailH > rpx(14f)) {
                    fitLayout(b.footerHighlight, fHighPaint, contentWidth, 2, 1.12f, footerAvailH).also {
                        footerAvailH -= it.height
                    }
                } else null

                var timeH = 0f
                if (b.singleLineSub.isNotBlank()) {
                    val baseSize = rpx((if (dense) 16.5f else 18f) * (if (split) splitScale else scale))
                    singleSubPaint.textSize = baseSize
                    val measured = singleSubPaint.measureText(b.singleLineSub)
                    val fittedSize = if (measured > contentWidth && measured > 0f) {
                        max(rpx(11.5f), baseSize * (contentWidth / measured) * 0.99f)
                    } else {
                        baseSize
                    }
                    singleSubPaint.textSize = fittedSize
                    val fm = singleSubPaint.fontMetrics
                    val needed = (fm.descent - fm.ascent) + (if (highLayout != null) itemGap else 0f)
                    if (footerAvailH >= needed) {
                        b.singleLineSubText = b.singleLineSub
                        b.singleLineSubSize = fittedSize
                        timeH = fm.descent - fm.ascent
                        footerAvailH -= needed
                    }
                }

                val placeGap = (if (highLayout != null) itemGap else 0f) + (if (timeH > 0f) itemGap else 0f) -
                    (if (highLayout != null && timeH > 0f) itemGap else 0f)
                val placeLayout = if (b.footerPlace.isNotBlank() && footerAvailH - placeGap > rpx(14f)) {
                    // 允许最多 8 行自动换行，2 行不够排 3 行、3 行不够排 4 行，保证楼栋门牌号完整显示
                    fitLayout(b.footerPlace, fPlacePaint, contentWidth, 8, 1.12f, footerAvailH - placeGap)
                } else null

                if (timeH > 0f || placeLayout != null || highLayout != null) {
                    var contentH = 0f
                    if (timeH > 0f) contentH += timeH
                    if (placeLayout != null) {
                        if (contentH > 0f) contentH += itemGap
                        contentH += placeLayout.height
                    }
                    if (highLayout != null) {
                        if (contentH > 0f) contentH += itemGap
                        contentH += highLayout.height
                    }
                    footerTotalH = dividerTotal + contentH
                    b.footerPlaceLayout = placeLayout
                    b.footerHighlightLayout = highLayout
                    b.footerContentY = b.bottom - padTop - contentH
                    b.footerDividerY = b.footerContentY - dividerPadBottom - dividerThickness
                }
            }

            var availH = innerH - badgeUsed - footerTotalH

            val nameLayout = fitLayout(
                b.course.name,
                currentNamePaint,
                contentWidth,
                if (b.compact) 2 else 4,
                1.16f,
                max(1f, availH)
            )
            b.nameLayout = nameLayout
            availH -= nameLayout.height

            // 块内信息优先级重排：
            // - 启用固定底栏的卡片（如考试）：地点与座位号已在底栏固定展示，主区不再重复排 teacher/position
            // - 普通课：课程名 → 教室地点（@开头，优先保证不截断）→ 教师（按外观开关决定）
            // - 调课/已调出等带 displayNote：课程名 → 去向摘要
            // - 自定义日程：标题 → 自定义时间（若有）→ 地点
            val primarySub: String
            val secondarySub: String
            if (hasFooter || b.exam != null) {
                primarySub = ""
                secondarySub = ""
            } else if (b.event != null) {
                primarySub = b.course.teacher
                secondarySub = b.course.position
            } else if (b.displayNote != null) {
                primarySub = b.displayNote
                secondarySub = ""
            } else {
                primarySub = b.course.position.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
                secondarySub = if (appearance.showTeacher && !split) b.course.teacher else ""
            }

            if (primarySub.isNotBlank() && availH > rpx(18f)) {
                availH -= if (b.compact) rpx(3f) else rpx(6f)
                val sub1Layout = fitLayout(
                    primarySub,
                    if (split) splitTeacherPaint else teacherPaint,
                    contentWidth,
                    if (b.compact) 1 else PLACE_MAX_LINES,
                    1.2f,
                    availH
                )
                b.teacherLayout = sub1Layout
                availH -= sub1Layout.height
            } else {
                b.teacherLayout = null
            }

            if (secondarySub.isNotBlank() && !b.compact && !split && availH > rpx(18f)) {
                availH -= rpx(3f)
                b.placeLayout = fitLayout(
                    secondarySub,
                    placePaint,
                    contentWidth,
                    2,
                    1.2f,
                    availH
                )
            } else {
                b.placeLayout = null
            }
        }
    }

    /**
     * 先按 [maxLines] 排版；若总高度超过 [availPx] 则逐行收缩，
     * 保证文字完整落在课程块内，只有空间实在不足时才会被省略号截断。
     */
    private fun fitLayout(text: String, paint: TextPaint, widthPx: Int, maxLines: Int, lineMul: Float, availPx: Float): StaticLayout {
        var lines = maxLines
        var layout = buildLayout(text, paint, widthPx, lines, lineMul)
        while (lines > 1 && layout.height > availPx) {
            lines -= 1
            layout = buildLayout(text, paint, widthPx, lines, lineMul)
        }
        return layout
    }

    private fun buildLayout(text: String, paint: TextPaint, widthPx: Int, maxLines: Int, lineMul: Float): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setLineSpacing(0f, lineMul)
            .setIncludePad(false)
            .build()

    // ===== 绘制 =====

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0) return
        canvas.drawColor(colBgWhite)
        if (schedule == null) return
        val w = width.toFloat()
        val sec = secondaryWeek
        if (sec != null) {
            val secLeft = pageOffset + if (sec > week) w else -w
            drawPage(canvas, renderFor(sec), secLeft)
        }
        val current = renderFor(week)
        if (introPending) startIntro(current)
        drawPage(canvas, current, pageOffset)
        scheduleFinishedTick(current)
        scheduleNowTick(current)
    }

    /** 今天那一列铺一层浅主色底，往下看课程时也找得到今天。 */
    private fun drawTodayColumn(canvas: Canvas, render: WeekRender) {
        val col = render.dates.indexOfFirst { it.today }
        if (col < 0) return
        val left = timeColPx + col * dayColPx
        fillPaint.color = colTodayColumn
        canvas.drawRect(left, headerHeightPx, left + dayColPx, headerHeightPx + sectionsList.size * rowHeightPx, fillPaint)
    }

    /**
     * 「现在」时间线：只在今天那一列画红线，左端一个圆点；与情侣日视图的当前时间线同色。
     * 早于第一节、晚于最后一节不画。不在节次栏标时刻：胶囊会盖住那一节的上下课时间，
     * 想知道几点直接看系统状态栏。可在课表外观里关掉（[TimetableAppearance.showNowLine]）。
     */
    private fun drawNowLine(canvas: Canvas, render: WeekRender) {
        if (!appearance.showNowLine) return
        val col = render.dates.indexOfFirst { it.today }
        if (col < 0) return
        val now = nowMinutes()
        val row = ScheduleTime.rowPosition(sectionsList, now) ?: return
        val y = headerHeightPx + row * rowHeightPx
        val left = timeColPx + col * dayColPx
        val thickness = max(2f, rpx(2.6f))
        fillPaint.color = colNowLine
        canvas.drawRoundRect(
            RectF(left + rpx(6f), y - thickness / 2f, left + dayColPx - rpx(3f), y + thickness / 2f),
            thickness / 2f, thickness / 2f, fillPaint
        )
        fillPaint.color = Color.WHITE
        canvas.drawCircle(left + rpx(6f), y, rpx(7.5f), fillPaint)
        fillPaint.color = colNowLine
        canvas.drawCircle(left + rpx(6f), y, rpx(5.2f), fillPaint)
    }

    private fun drawPendingSlot(canvas: Canvas, render: WeekRender) {
        val slot = pendingSlot ?: return
        if (slot[0] != render.week || slot[1] > dayCount || slot[2] > sectionsList.size) return
        val inset = rpx(4f)
        val left = timeColPx + (slot[1] - 1) * dayColPx
        val top = headerHeightPx + (slot[2] - 1) * rowHeightPx
        pendingRect.set(left + inset, top + inset, left + dayColPx - inset, top + rowHeightPx - inset)
        val radius = rpx(10f)
        pendingPaint.pathEffect = null
        pendingPaint.style = Paint.Style.FILL
        pendingPaint.color = colAccent
        pendingPaint.alpha = 26
        canvas.drawRoundRect(pendingRect, radius, radius, pendingPaint)
        pendingPaint.style = Paint.Style.STROKE
        pendingPaint.strokeWidth = max(2f, rpx(2.4f))
        pendingPaint.alpha = 255
        pendingPaint.pathEffect = DashPathEffect(floatArrayOf(rpx(9f), rpx(7f)), 0f)
        canvas.drawRoundRect(pendingRect, radius, radius, pendingPaint)
        pendingPaint.pathEffect = null
        val arm = rpx(13f)
        val cx = pendingRect.centerX()
        val cy = pendingRect.centerY()
        canvas.drawLine(cx - arm, cy, cx + arm, cy, pendingPaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, pendingPaint)
    }

    private fun clearPendingSlot() {
        if (pendingSlot == null) return
        pendingSlot = null
        invalidate()
    }

    private fun nowMinutes(): Int {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    }

    /** 当前页是本周（有今天）时，每到整分钟重绘一次，让时间线走起来。 */
    private fun scheduleNowTick(render: WeekRender) {
        removeCallbacks(nowTick)
        if (!appearance.showNowLine || render.dates.none { it.today }) return
        val now = System.currentTimeMillis()
        postDelayed(nowTick, 60_000L - now % 60_000L + FINISHED_TICK_SLACK_MS)
    }

    private val nowTick = Runnable { invalidate() }

    /** 在 [left, left+width] 区域绘制某一周（裁剪 + 平移），实现相邻周并排连贯滑动。 */
    private fun drawPage(canvas: Canvas, render: WeekRender, left: Float) {
        val w = width.toFloat()
        // 跨过下课时刻（或刚切换开关）时「已上」角标文字变了，得先重排再画
        if (refreshFinished(render)) {
            layoutBlocks(render)
            if (render.week == week) accessibilityHelper.invalidateRoot()
        }
        canvas.save()
        canvas.clipRect(left, 0f, left + w, height.toFloat())
        canvas.translate(left, 0f)
        drawTodayColumn(canvas, render)
        drawBody(canvas)
        drawFreeRuns(canvas, render)
        drawBlocks(canvas, render)
        drawPendingSlot(canvas, render)
        drawNowLine(canvas, render)
        if (render.blocks.isEmpty()) {
            emptyPaint.textSize = rpx(25f)
            emptyPaint.color = colEmpty
            canvas.drawText(context.getString(R.string.index_week_empty), w / 2f, headerHeightPx + rpx(200f), emptyPaint)
        }
        // 表头最后绘制并随外层滚动偏移吸顶，既遮住滚到表头下的课程块，又随左右翻周连贯平移
        canvas.save()
        canvas.translate(0f, stickyHeaderTop)
        drawHeader(canvas, render)
        canvas.restore()
        canvas.restore()
    }

    private fun drawHeader(canvas: Canvas, render: WeekRender) {
        val lineW = max(1f, rpx(1f))
        fillPaint.color = colBgWhite
        canvas.drawRect(0f, 0f, width.toFloat(), headerHeightPx, fillPaint)
        cornerPaint.textSize = rpx(20f)
        cornerPaint.color = colTimeClock
        drawCenteredText(canvas, render.monthLabel, timeColPx / 2f, headerHeightPx / 2f, cornerPaint)

        dayNamePaint.textSize = rpx(19.5f)
        datePaint.textSize = rpx(27f)
        val nameH = rpx(25f)
        val dateH = rpx(44f)
        val dotH = rpx(10f)
        val stackH = nameH + rpx(2f) + dateH + dotH
        val startY = (headerHeightPx - stackH) / 2f
        render.dates.forEachIndexed { i, d ->
            val cx = timeColPx + i * dayColPx + dayColPx / 2f
            dayNamePaint.color = if (d.today) colTodayText else colTimeClock
            drawCenteredText(canvas, d.name, cx, startY + nameH / 2f, dayNamePaint)
            val dateCy = startY + nameH + rpx(2f) + dateH / 2f
            val text = d.day.toString()
            if (d.today) {
                val circleR = rpx(21f)
                fillPaint.color = colTodayBg
                canvas.drawCircle(cx, dateCy, circleR, fillPaint)
                datePaint.color = Color.WHITE
            } else {
                datePaint.color = colTimeNumber
            }
            drawCenteredText(canvas, text, cx, dateCy, datePaint)
            when (render.marks.getOrNull(i)) {
                MARK_MAKEUP -> drawDayMark(canvas, i, startY + nameH / 2f, "补", colMarkMakeupBg, colMarkMakeupText)
                MARK_MADE_UP -> drawMadeUpDot(canvas, i, startY + nameH + rpx(2f) + dateH + dotH / 2f)
                MARK_OFF -> drawDayMark(
                    canvas, i, startY + nameH / 2f, "休", colMarkOffBg, colMarkOffText,
                    scale = if (render.week == week) stateEffects?.markScale(i + 1) ?: 1f else 1f
                )
            }
        }
        linePaint.strokeWidth = lineW
        linePaint.color = colHeadBorder
        canvas.drawLine(0f, headerHeightPx, width.toFloat(), headerHeightPx, linePaint)
    }

    /** 表头日历角标（补/休），放在星期名行右缘并限制在当前列内。 */
    private fun drawDayMark(
        canvas: Canvas,
        column: Int,
        markCy: Float,
        label: String,
        bg: Int,
        text: Int,
        scale: Float = 1f
    ) {
        cornerPaint.textSize = rpx(17f)
        val markW = cornerPaint.measureText(label) + rpx(10f)
        val markH = rpx(24f)
        val colRight = timeColPx + (column + 1) * dayColPx
        val pillRight = colRight - rpx(5f)
        val pillLeft = pillRight - markW
        val rect = RectF(pillLeft, markCy - markH / 2f, pillRight, markCy + markH / 2f)
        canvas.save()
        canvas.scale(scale, scale, rect.centerX(), rect.centerY())
        fillPaint.color = bg
        canvas.drawRoundRect(rect, rpx(8f), rpx(8f), fillPaint)
        cornerPaint.color = text
        val fm = cornerPaint.fontMetrics
        canvas.drawText(label, (pillLeft + pillRight) / 2f, markCy - (fm.ascent + fm.descent) / 2f, cornerPaint)
        canvas.restore()
    }

    /** 补课来源日：日期正下方一枚补课橙小圆点，与补课日的「补」胶囊同色呼应，双向可见。 */
    private fun drawMadeUpDot(canvas: Canvas, column: Int, cy: Float) {
        val cx = timeColPx + column * dayColPx + dayColPx / 2f
        fillPaint.color = colMarkMakeupText
        canvas.drawCircle(cx, cy, rpx(3.5f), fillPaint)
    }

    /**
     * 呼吸感时间网格：去掉全封闭「铁丝网」竖线与左侧灰框，保留极轻横向节次发丝线，
     * 在上午/下午（第 4 节后）与下午/晚上（第 8 节后）加一道柔和的时段分隔，让一天节奏一目了然。
     */
    private fun drawBody(canvas: Canvas) {
        val lineW = max(1f, rpx(1f))
        timeNumberPaint.textSize = rpx(25f)
        timeClockPaint.textSize = rpx(17f)
        sectionsList.forEachIndexed { r, slot ->
            val top = headerHeightPx + r * rowHeightPx
            val numH = rpx(28f); val clockH = rpx(21f)
            val stackH = numH + rpx(4f) + clockH * 2
            val startY = top + (rowHeightPx - stackH) / 2f
            timeNumberPaint.color = colTimeNumber
            drawCenteredText(canvas, slot.number.toString(), timeColPx / 2f, startY + numH / 2f, timeNumberPaint)
            timeClockPaint.color = colTimeClock
            drawCenteredText(canvas, slot.startTime, timeColPx / 2f, startY + numH + rpx(4f) + clockH / 2f, timeClockPaint)
            drawCenteredText(canvas, slot.endTime, timeColPx / 2f, startY + numH + rpx(4f) + clockH + clockH / 2f, timeClockPaint)

            val nextSlot = sectionsList.getOrNull(r + 1)
            val isPeriodBreak = nextSlot != null && isLargeBreak(slot.endTime, nextSlot.startTime)
            linePaint.strokeWidth = if (isPeriodBreak) max(1.5f, rpx(1.8f)) else lineW
            linePaint.color = if (isPeriodBreak) colPeriodDivider else colGridH
            canvas.drawLine(
                if (isPeriodBreak) rpx(12f) else timeColPx,
                top + rowHeightPx,
                width.toFloat(),
                top + rowHeightPx,
                linePaint
            )
        }
    }

    /** 相邻两节间隔达到 60 分钟及以上（如午休、晚饭），视作上午/下午/晚上大时段分隔。 */
    private fun isLargeBreak(endTime: String, nextStartTime: String): Boolean {
        fun minutes(hhmm: String): Int? {
            val parts = hhmm.split(":")
            if (parts.size != 2) return null
            val h = parts[0].toIntOrNull() ?: return null
            val m = parts[1].toIntOrNull() ?: return null
            return h * 60 + m
        }
        val a = minutes(endTime) ?: return false
        val b = minutes(nextStartTime) ?: return false
        return b - a >= 60
    }

    /** 情侣周视图「都有空」：两个人都没课的节次铺一层浅底色，画在课程块下面。 */
    private fun drawFreeRuns(canvas: Canvas, render: WeekRender) {
        val layer = couple ?: return
        if (render.freeRuns.isEmpty()) return
        val margin = blockMarginPx()
        fillPaint.color = layer.freeColor
        render.freeRuns.forEach { (day, sections) ->
            val left = timeColPx + (day - 1) * dayColPx
            val rect = RectF(
                left + margin,
                headerHeightPx + (sections.first - 1) * rowHeightPx + margin,
                left + dayColPx - margin,
                headerHeightPx + sections.last * rowHeightPx - margin
            )
            canvas.drawRoundRect(rect, rpx(12f), rpx(12f), fillPaint)
        }
    }

    private fun drawBlocks(canvas: Canvas, render: WeekRender) {
        val effects = if (render.week == week) stateEffects else null
        val intro = if (render.week == week) intro else null
        render.blocks.forEach { b ->
            if (b.buried) return@forEach
            if (intro != null && drawIntroBlock(canvas, b, intro)) return@forEach
            if (effects != null && effects.hides(b)) return@forEach
            val press = if (b === pressedBlock && render.week == week) pressSpring.value else 0f
            if (press != 0f) {
                val scale = 1f - PRESS_SHRINK * press
                canvas.save()
                canvas.scale(scale, scale, (b.left + b.right) / 2f, (b.top + b.bottom) / 2f)
            }
            val appear = effects?.appearAlpha(b) ?: 1f
            if (appear < 1f) {
                if (appear > 0f) withBlockAlpha(canvas, b, appear) { drawBlock(canvas, b) }
            } else {
                drawBlock(canvas, b)
            }
            // 刚设为停课的块：先画新样式，再把原来的实心样式叠在上面逐渐淡出
            val solid = effects?.solidOverlay(b) ?: 0f
            if (solid > 0f) withBlockAlpha(canvas, b, solid) { drawBlock(canvas, b, STYLE_SOLID) }
            if (press != 0f) canvas.restore()
        }
        effects?.let { drawFlight(canvas, it) }
    }

    /** 画入场动画中的块：还没轮到的不画，轮到的从上方落下并淡入；不在入场里的返回 false 由调用方照常画。 */
    private fun drawIntroBlock(canvas: Canvas, b: Block, intro: Intro): Boolean {
        val index = intro.order[b] ?: return false
        val t = ((intro.elapsed - index * intro.stagger) / INTRO_DROP_MS).coerceIn(0f, 1f)
        if (t >= 1f) return false
        if (t <= 0f) return true
        val eased = introInterpolator.getInterpolation(t)
        canvas.save()
        canvas.translate(0f, -(1f - eased) * rpx(48f))
        withBlockAlpha(canvas, b, (t / 0.6f).coerceAtMost(1f)) { drawBlock(canvas, b) }
        canvas.restore()
        return true
    }

    // ===== 导入后入场：本周的课按星期、节次依次从上方落入 =====

    private class Intro(val order: Map<Block, Int>, val stagger: Float) {
        var elapsed = 0f
        val duration: Long = (stagger * (order.size - 1).coerceAtLeast(0) + INTRO_DROP_MS).toLong()
    }

    private var introPending = false
    private var intro: Intro? = null
    private var introAnimator: ValueAnimator? = null
    private val introInterpolator = OvershootInterpolator(1.1f)

    /**
     * 刚导入或加入一份课表后调用：下一次绘制时，本周的课一块接一块落进格子里。
     * 放在下一次绘制才开始，是因为课表页此时可能还没显示、量不出块的位置。
     */
    fun playIntro() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) return
        cancelIntro()
        introPending = true
        invalidate()
    }

    private fun startIntro(render: WeekRender) {
        introPending = false
        val blocks = render.blocks.filter { !it.buried }.sortedWith(compareBy({ it.col }, { it.startSection }))
        if (blocks.isEmpty()) return
        val order = java.util.IdentityHashMap<Block, Int>()
        blocks.forEachIndexed { i, b -> order[b] = i }
        // 课多时缩短间隔，整段入场控制在一秒左右
        val stagger = if (blocks.size <= 1) 0f else minOf(INTRO_STAGGER_MS, INTRO_SPREAD_MS / (blocks.size - 1))
        val effect = Intro(order, stagger)
        intro = effect
        introAnimator = ValueAnimator.ofFloat(0f, effect.duration.toFloat()).apply {
            duration = effect.duration
            interpolator = LinearInterpolator()
            addUpdateListener {
                effect.elapsed = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (intro === effect) {
                        intro = null
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    private fun cancelIntro() {
        introPending = false
        introAnimator?.cancel()
        introAnimator = null
        intro = null
    }

    /** 画一个课程块；[forceStyle] 非空时按指定画法（停课过渡里叠画原来的实心样式）。 */
    private fun drawBlock(canvas: Canvas, b: Block, forceStyle: Int? = null) {
        val radius = rpx(14f)
        val split = b.columnCount > 1
        val padTop = blockPadTop(split)
        val padH = blockPadH(split)
        val rect = RectF(b.left, b.top, b.right, b.bottom)
        val style = forceStyle ?: blockStyleOf(b)
        val foreground = when (style) {
            STYLE_SOFT -> BlockStyles.courseSoftText(b.tone)
            STYLE_GREY -> colSuspendedText
            STYLE_GHOST -> BlockStyles.ghostText(b.tone)
            STYLE_EVENT -> BlockStyles.eventText(b.tone)
            else -> b.foreground
        }
        fillPaint.color = when (style) {
            STYLE_SOFT -> BlockStyles.courseSoftFill(b.tone)
            STYLE_GREY -> colSuspendedBg
            STYLE_GHOST -> Color.WHITE
            STYLE_EVENT -> BlockStyles.eventFill(b.tone)
            else -> b.background
        }
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        when (style) {
            STYLE_GREY -> {
                linePaint.color = foreground
                linePaint.strokeWidth = max(1f, rpx(2f))
                canvas.drawRoundRect(rect, radius, radius, linePaint)
            }
            STYLE_GHOST -> {
                // 空心虚线：这里原本有一节课，今天是个空位
                linePaint.color = BlockStyles.ghostStroke(b.tone)
                linePaint.strokeWidth = max(1f, rpx(2.6f))
                linePaint.pathEffect = ghostDash
                canvas.drawRoundRect(inset(rect, linePaint.strokeWidth / 2f), radius, radius, linePaint)
                linePaint.pathEffect = null
            }
            STYLE_EVENT -> {
                linePaint.color = BlockStyles.eventStroke(b.tone)
                linePaint.strokeWidth = max(1f, rpx(2.6f))
                canvas.drawRoundRect(inset(rect, linePaint.strokeWidth / 2f), radius, radius, linePaint)
            }
        }

        canvas.save()
        canvas.clipRect(rect)
        val contentLeft = b.left + padH
        var y = b.top + padTop
        if (b.shownBadge.isNotEmpty() && !b.compact && b.badgeWidth > 0f) {
            val badgeH = badgeHeightPx()
            fillPaint.color = when (style) {
                STYLE_SOFT -> BlockStyles.courseSoftBadgeFill(b.tone)
                STYLE_GHOST, STYLE_EVENT -> BlockStyles.badgeFill(b.tone)
                else -> colBadgeBg
            }
            val br = RectF(contentLeft, y, contentLeft + b.badgeWidth, y + badgeH)
            canvas.drawRoundRect(br, rpx(8f), rpx(8f), fillPaint)
            badgePaint.color = foreground
            val fm = badgePaint.fontMetrics
            canvas.drawText(b.shownBadge, contentLeft + rpx(7f), y + badgeH / 2f - (fm.ascent + fm.descent) / 2f, badgePaint)
            y += badgeH + rpx(5f)
        }
        b.nameLayout?.let {
            val paint = if (split) splitNamePaint else namePaint
            paint.color = foreground
            paint.isStrikeThruText = style == STYLE_GHOST
            canvas.save(); canvas.translate(contentLeft, y); it.draw(canvas); canvas.restore()
            paint.isStrikeThruText = false
            y += it.height
        }
        b.teacherLayout?.let {
            y += if (b.compact) rpx(3f) else rpx(6f)
            (if (split) splitTeacherPaint else teacherPaint).color = withAlpha(foreground, 0.84f)
            canvas.save(); canvas.translate(contentLeft, y); it.draw(canvas); canvas.restore()
            y += it.height
        }
        b.placeLayout?.let {
            y += rpx(3f)
            (if (split) splitPlacePaint else placePaint).color = withAlpha(foreground, 0.72f)
            canvas.save(); canvas.translate(contentLeft, y); it.draw(canvas); canvas.restore()
        }
        if (b.singleLineSubText.isNotEmpty() || b.footerPlaceLayout != null || b.footerHighlightLayout != null) {
            fillPaint.color = withAlpha(foreground, 0.16f)
            canvas.drawRect(contentLeft, b.footerDividerY, b.right - padH, b.footerDividerY + max(1f, rpx(1.2f)), fillPaint)
            val itemGap = rpx(2f)
            var fy = b.footerContentY
            if (b.singleLineSubText.isNotEmpty()) {
                singleSubPaint.textSize = b.singleLineSubSize
                singleSubPaint.color = withAlpha(foreground, 0.92f)
                val fm = singleSubPaint.fontMetrics
                canvas.drawText(b.singleLineSubText, contentLeft, fy - fm.ascent, singleSubPaint)
                fy += (fm.descent - fm.ascent) + itemGap
            }
            b.footerPlaceLayout?.let {
                (if (split) splitFooterPlacePaint else footerPlacePaint).color = withAlpha(foreground, 0.86f)
                canvas.save(); canvas.translate(contentLeft, fy); it.draw(canvas); canvas.restore()
                fy += it.height + itemGap
            }
            b.footerHighlightLayout?.let {
                (if (split) splitFooterHighlightPaint else footerHighlightPaint).color = foreground
                canvas.save(); canvas.translate(contentLeft, fy); it.draw(canvas); canvas.restore()
            }
        }
        canvas.restore()

    }

    // ===== 状态过渡：调课飞行、停课逐块变淡 =====

    /**
     * 课表数据变化后的一次性过渡：
     * - 调课：课程块抬起、沿弧线飞到新格子、落地轻压，原位置的「已调出」块淡入；撤销调课则反向飞回；
     *   新位置不在当前页（跨周调课）时只让出现的块淡入；
     * - 停课：那一列的块自上而下依次从实心淡成新样式（间隔 80ms），表头「休」弹出。
     */
    private inner class StateEffects(
        val flying: Block?,
        val from: RectF?,
        val appearing: Block?,
        val holidayColumns: Map<Int, List<Block>>
    ) {
        var elapsed = 0f
        val duration: Long = maxOf(
            if (flying != null && from != null) FLY_MS else 0L,
            if (appearing != null) APPEAR_DELAY_MS + APPEAR_MS else 0L,
            holidayColumns.values.maxOfOrNull { HOLIDAY_STAGGER_MS * (it.size - 1) + HOLIDAY_FADE_MS } ?: 0L,
            if (holidayColumns.isNotEmpty()) MARK_POP_MS else 0L
        )

        fun hides(b: Block) = flying != null && from != null && b === flying && elapsed < FLY_MS

        fun appearAlpha(b: Block): Float =
            if (b === appearing) ((elapsed - APPEAR_DELAY_MS) / APPEAR_MS).coerceIn(0f, 1f) else 1f

        fun solidOverlay(b: Block): Float {
            val list = holidayColumns[b.col] ?: return 0f
            val index = list.indexOfFirst { it === b }
            if (index < 0) return 0f
            return 1f - ((elapsed - index * HOLIDAY_STAGGER_MS) / HOLIDAY_FADE_MS).coerceIn(0f, 1f)
        }

        /** 表头「休」的缩放：0.5 → 1 并略微回弹（不从一个点长出来）；不在这次停课的列返回 null。 */
        fun markScale(day: Int): Float? {
            if (day !in holidayColumns) return null
            return 0.5f + 0.5f * markInterpolator.getInterpolation((elapsed / MARK_POP_MS).coerceIn(0f, 1f))
        }
    }

    private var stateEffects: StateEffects? = null
    private var effectsAnimator: ValueAnimator? = null
    private val flyInterpolator = PathInterpolator(0.45f, 0f, 0.2f, 1f)
    private val markInterpolator = OvershootInterpolator(1.6f)

    private fun startStateEffects(old: Schedule, new: Schedule, oldRender: WeekRender, newRender: WeekRender) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) return
        if (width <= 0) return
        val w = newRender.week
        var flying: Block? = null
        var from: RectF? = null
        var appearing: Block? = null
        val oldIds = old.adjustments.map { it.id }.toSet()
        val newIds = new.adjustments.map { it.id }.toSet()
        val added = new.adjustments.firstOrNull { it.id !in oldIds && (it.targetWeek == w || it.sourceWeek == w) }
        val removed = old.adjustments.firstOrNull { it.id !in newIds && (it.targetWeek == w || it.sourceWeek == w) }
        if (added != null) {
            val target = newRender.blocks.firstOrNull { it.occurrence == Occurrence.MOVED_IN && it.adjustment?.id == added.id }
            val source = oldRender.blocks.firstOrNull {
                it.event == null && it.occurrence == Occurrence.NORMAL && it.course.id == added.courseId &&
                    it.col == added.sourceDay && it.startSection == added.sourceStartSection
            }
            val ghost = newRender.blocks.firstOrNull { it.occurrence == Occurrence.MOVED_OUT && it.adjustment?.id == added.id }
            if (target != null && source != null) {
                flying = target
                from = RectF(source.left, source.top, source.right, source.bottom)
                appearing = ghost
            } else {
                appearing = target ?: ghost
            }
        } else if (removed != null) {
            val source = oldRender.blocks.firstOrNull { it.occurrence == Occurrence.MOVED_IN && it.adjustment?.id == removed.id }
            val target = newRender.blocks.firstOrNull {
                it.event == null && it.occurrence == Occurrence.NORMAL && it.course.id == removed.courseId &&
                    it.col == removed.sourceDay && it.startSection == removed.sourceStartSection
            }
            if (target != null && source != null) {
                flying = target
                from = RectF(source.left, source.top, source.right, source.bottom)
            } else {
                appearing = target
            }
        }
        val oldDays = old.holidays.filter { it.week == w }.map { it.day }.toSet()
        val holidayColumns = new.holidays.filter { it.week == w && it.day !in oldDays }
            .map { it.day }
            .distinct()
            .associateWith { day -> newRender.blocks.filter { it.col == day && it.holiday != null }.sortedBy { it.startSection } }
        if (flying == null && appearing == null && holidayColumns.isEmpty()) return
        val effects = StateEffects(flying, from, appearing, holidayColumns)
        stateEffects = effects
        effectsAnimator = ValueAnimator.ofFloat(0f, effects.duration.toFloat()).apply {
            duration = effects.duration
            interpolator = LinearInterpolator()
            addUpdateListener {
                effects.elapsed = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (stateEffects === effects) {
                        stateEffects = null
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    private fun cancelStateEffects() {
        effectsAnimator?.cancel()
        effectsAnimator = null
        stateEffects = null
    }

    /** 飞行中的块：沿二次贝塞尔弧线从旧格子移到新格子，前段抬起放大到 1.07，落地压到 0.97 再回到 1。 */
    private fun drawFlight(canvas: Canvas, effects: StateEffects) {
        val block = effects.flying ?: return
        val from = effects.from ?: return
        if (effects.elapsed >= FLY_MS) return
        val t = effects.elapsed / FLY_MS
        val p = flyInterpolator.getInterpolation(t)
        val fx = from.centerX(); val fy = from.centerY()
        val tx = (block.left + block.right) / 2f; val ty = (block.top + block.bottom) / 2f
        val lift = max(abs(tx - fx), abs(ty - fy)) * 0.35f
        val cx = (fx + tx) / 2f; val cy = min(fy, ty) - lift
        val x = (1 - p) * (1 - p) * fx + 2 * (1 - p) * p * cx + p * p * tx
        val y = (1 - p) * (1 - p) * fy + 2 * (1 - p) * p * cy + p * p * ty
        val scale = when {
            t < 0.15f -> 1f + 0.07f * (t / 0.15f)
            t < 0.85f -> 1.07f
            t < 0.93f -> 1.07f - 0.10f * ((t - 0.85f) / 0.08f)
            else -> 0.97f + 0.03f * ((t - 0.93f) / 0.07f)
        }
        canvas.save()
        canvas.translate(x - tx, y - ty)
        canvas.scale(scale, scale, tx, ty)
        // 飞行时底下垫一层淡阴影，像被拿起来
        fillPaint.color = 0x22000000
        val sh = rpx(6f) * (scale - 1f) / 0.07f
        canvas.drawRoundRect(RectF(block.left + sh, block.top + sh * 1.6f, block.right + sh, block.bottom + sh * 1.6f), rpx(12f), rpx(12f), fillPaint)
        drawBlock(canvas, block)
        canvas.restore()
    }

    private inline fun withBlockAlpha(canvas: Canvas, b: Block, alpha: Float, draw: () -> Unit) {
        val pad = rpx(4f)
        val saved = canvas.saveLayerAlpha(b.left - pad, b.top - pad, b.right + pad, b.bottom + pad, (alpha.coerceIn(0f, 1f) * 255).roundToInt())
        draw()
        canvas.restoreToCount(saved)
    }

    /**
     * 块的画法：[STYLE_SOFT] 清透柔色（默认正常课）；[STYLE_GREY] 灰底（已上，或经典样式下今天不上的课）；
     * [STYLE_GHOST] 新版今天不上：空心虚线；[STYLE_EVENT] 新版日程：浅底实线；[STYLE_SOLID] 鲜明实色。
     */
    private fun blockStyleOf(b: Block): Int {
        val modern = appearance.modernStateStyle
        return when {
            b.finished -> STYLE_GREY
            b.ghosted -> if (modern) STYLE_GHOST else STYLE_GREY
            b.event != null && modern -> STYLE_EVENT
            appearance.softColorStyle && couple == null -> STYLE_SOFT
            else -> STYLE_SOLID
        }
    }

    private val ghostDash by lazy { DashPathEffect(floatArrayOf(rpx(8f), rpx(6f)), 0f) }

    private fun inset(r: RectF, by: Float) = RectF(r.left + by, r.top + by, r.right - by, r.bottom - by)

    private fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha * 255).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

    private fun drawCenteredText(canvas: Canvas, text: String, cx: Float, centerY: Float, paint: Paint) {
        val fm = paint.fontMetrics
        canvas.drawText(text, cx, centerY - (fm.ascent + fm.descent) / 2f, paint)
    }

    private val longPressHandler = Handler(Looper.getMainLooper())
    private var longPressFired = false
    private val longPressRunnable = Runnable {
        if (dragging || schedule == null || downY <= headerBottom) return@Runnable
        val render = renderFor(week)
        val hit = render.blocks.lastOrNull {
            !it.buried && (downX - pageOffset) in it.left..it.right && downY in it.top..it.bottom
        }
        // 空格子长按：与点按一样新建日程；日程块长按不做事（选色只针对课程，编辑在详情里）
        if (hit == null) {
            if (onEmptySlotClick == null) return@Runnable
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openEmptySlot(downX - pageOffset, downY, direct = true)
            return@Runnable
        }
        if (hit.event != null || onCourseLongClick == null || !canLongClickCourse(hit.course)) return@Runnable
        longPressFired = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        openBlock(render, hit, onCourseLongClick)
    }

    private fun cancelLongPressCheck() {
        longPressHandler.removeCallbacks(longPressRunnable)
    }

    // ===== 手势：横向拖拽翻页 / 点击课程 =====

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                downX = event.x; downY = event.y
                dragging = false
                // 接住正在滑动的页面：停在当前位置，之后从这里继续跟手
                val wasSettling = pageDriver.running
                pageDriver.stop()
                pageSpring.jumpTo(pageOffset)
                // 首/末周碰壁回弹途中被接住：位置是阻尼过的，换算回手指位置再接着拖
                dragBase = if (secondaryWeek == null && pageOffset != 0f) {
                    Motion.rubberBandInverse(pageOffset, width * EDGE_PULL_FRACTION)
                } else {
                    pageOffset
                }
                anchorWeek = shownWeek()
                pastCommit = false
                if (wasSettling && abs(pageOffset) > 0.5f) {
                    // 翻页途中按下是为了接住页面，不当作点课程
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (wasSettling) {
                    // 只差不到半个像素就落定了：直接落定，这次按下照常当作点击
                    pageSpring.jumpTo(0f)
                    pageOffset = 0f
                    dragBase = 0f
                    secondaryWeek = null
                    dispatchPageScroll()
                    invalidate()
                }
                if (!dragging) pressBlockAt(downX - pageOffset, downY)
                longPressFired = false
                longPressHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    cancelLongPressCheck()
                    releasePress()
                }
                // 横向意图稍占优即认领手势，避免被竖向滚动提前抢走导致“滑一半被打断”
                if (!dragging && abs(dx) > touchSlop && abs(dx) >= abs(dy) * 0.8f) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) dragTo(dragBase + dx)
                return true
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.computeCurrentVelocity(1000)
                val velX = velocityTracker?.xVelocity ?: 0f
                val dx = event.x - downX
                val dy = event.y - downY
                cancelLongPressCheck()
                releasePress()
                if (dragging) settleAfterDrag(velX)
                else if (!longPressFired && abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    performClick()
                    handleClick(event.x - pageOffset, event.y)
                }
                dragging = false
                velocityTracker?.recycle()
                velocityTracker = null
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
                velocityTracker?.recycle()
                velocityTracker = null
                cancelLongPressCheck()
                releasePress()
                settleAfterDrag(0f)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        longPressHandler.removeCallbacks(longPressRunnable)
        removeCallbacks(finishedTick)
        removeCallbacks(nowTick)
        cancelStateEffects()
        cancelIntro()
        if (pageDriver.running) {
            // 翻页途中离开窗口：直接落到终点
            pageDriver.stop()
            pageSpring.jumpTo(0f)
            pageOffset = 0f
            secondaryWeek = null
        }
    }

    /** 息屏或切后台期间定时器可能延后，回到前台时重绘一次，按当前时间补上「已上」。 */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            invalidate()
        } else {
            removeCallbacks(finishedTick)
            removeCallbacks(nowTick)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * 拖拽时整体平移：当前页跟随手指，相邻页从对应侧进入；到头则橡皮筋回拉，越拉越重。
     * [raw] 是手指要求的平移量（相对当前页）；越过翻页阈值时轻震一下，告诉用户「松手就翻」。
     */
    private fun dragTo(raw: Float) {
        if (schedule == null) return
        val w = width.toFloat()
        val neighbor = when {
            raw < 0 -> week + 1
            raw > 0 -> week - 1
            else -> week
        }
        val inRange = neighbor in 1..displayWeekCount && neighbor != week
        pageOffset = if (inRange) raw.coerceIn(-w, w) else Motion.rubberBand(raw, w * EDGE_PULL_FRACTION)
        secondaryWeek = if (inRange) neighbor else null
        val beyond = inRange && abs(pageOffset - restOffsetOf(anchorWeek)) >= commitDistance()
        if (beyond != pastCommit) {
            pastCommit = beyond
            if (beyond) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        dispatchPageScroll()
        invalidate()
    }

    /**
     * 按下课程块就开始缩小：横向拖动在越过 touchSlop 前只走了几十毫秒，缩放还看不出来，
     * 所以不必像系统那样延迟显示按压态，点按的反馈也就不会慢半拍。
     */
    private fun pressBlockAt(x: Float, y: Float) {
        if (!Motion.enabled() || y <= headerBottom || schedule == null) return
        val hit = renderFor(week).blocks.lastOrNull { !it.buried && x in it.left..it.right && y in it.top..it.bottom } ?: return
        if (hit !== pressedBlock) pressSpring.jumpTo(0f)
        pressedBlock = hit
        pressSpring.springTo(1f, SpringSpec.PRESS)
        pressDriver.start()
    }

    private fun releasePress() {
        if (pressedBlock == null) return
        pressSpring.springTo(0f, SpringSpec.PRESS)
        pressDriver.start()
    }

    private fun handleClick(x: Float, y: Float) {
        // 点击吸顶表头区域：命中某天打开调休面板，未命中天数（月份角）也拦截，避免穿透点到下方课程块。
        if (y in stickyHeaderTop..headerBottom) {
            if (dayColPx > 0f && x > timeColPx) {
                val day = ((x - timeColPx) / dayColPx).toInt() + 1
                if (day in 1..dayCount) {
                    clearPendingSlot()
                    openDay(day)
                }
            }
            return
        }
        val render = renderFor(week)
        val hit = render.blocks.lastOrNull { !it.buried && x in it.left..it.right && y in it.top..it.bottom }
        if (hit != null) {
            clearPendingSlot()
            openBlock(render, hit)
            return
        }
        openEmptySlot(x, y)
    }

    /**
     * 点击空格子：第一下只放一个「+」占位，点占位才在这个时段新建；长按（[direct]）一步到位。
     * 发布者和订阅者都可以——日程是本机私有数据，与课表的编辑权限无关。
     */
    private fun openEmptySlot(x: Float, y: Float, direct: Boolean = false) {
        val sink = onEmptySlotClick ?: return
        if (dayColPx <= 0f || rowHeightPx <= 0f || x <= timeColPx || y <= headerBottom) {
            clearPendingSlot()
            return
        }
        val day = ((x - timeColPx) / dayColPx).toInt() + 1
        val section = ((y - headerHeightPx) / rowHeightPx).toInt() + 1
        if (day !in 1..dayCount || section !in 1..sectionsList.size) {
            clearPendingSlot()
            return
        }
        val pending = pendingSlot
        val confirmed = pending != null && pending[0] == week && pending[1] == day && pending[2] == section
        if (direct || confirmed) {
            clearPendingSlot()
            sink(week, day, section)
        } else {
            pendingSlot = intArrayOf(week, day, section)
            invalidate()
        }
    }

    private fun openDay(day: Int) {
        val s = schedule ?: return
        val date = renderFor(week).dates.getOrNull(day - 1) ?: return
        onDayClick?.invoke(
            DayClick(
                week = week,
                day = day,
                date = date,
                holiday = s.holidays.find { it.week == week && it.day == day },
                makeup = s.makeups.find { it.targetWeek == week && it.targetDay == day }
            )
        )
    }

    private fun openBlock(render: WeekRender, hit: Block, sink: ((CourseClick) -> Unit)? = null) {
        hit.exam?.let {
            if (sink == null) {
                onExamClick?.invoke(it)
                return
            }
        }
        hit.event?.let { event ->
            // 长按（sink 非空）只对课程块有效，日程的编辑/删除在详情抽屉里
            if (sink != null) return
            val date = render.dates.getOrNull(hit.col - 1)
            onEventClick?.invoke(
                EventClick(
                    event = event,
                    week = week,
                    dayName = if (date != null) "周${date.name}" else context.getString(R.string.detail_day_fallback),
                    backgroundColor = if (appearance.modernStateStyle) hit.tone else hit.background
                )
            )
            return
        }
        val start = sectionsList.find { it.number == hit.course.startSection }
        val end = sectionsList.find { it.number == hit.course.endSection }
        // TA 的块按 TA 自己课表的周次说明（两个人的开学日期可能不同）
        val blockWeek = if (hit.owner == OWNER_PARTNER) render.partnerWeek else week
        // 日期列以块所在列为准（补课块显示在目标日，而 course.day 是来源日）。
        val date = render.dates.getOrNull(hit.col - 1)
        val timeText = if (start != null && end != null) "${start.startTime}–${end.endTime}"
        else context.getString(R.string.detail_time_pending)
        val click = CourseClick(
                course = hit.course,
                week = blockWeek,
                adjustment = hit.adjustment,
                occurrence = hit.occurrence,
                orphaned = hit.orphaned,
                backgroundColor = hit.background,
                dayName = if (date != null) "周${date.name}" else context.getString(R.string.detail_day_fallback),
                timeText = timeText,
                weekSummary = when {
                    hit.makeup != null -> "补第 ${hit.makeup.sourceWeek} 周周${dayName(hit.makeup.sourceDay)} 的课"
                    hit.madeUpNote != null -> "第 $blockWeek 周 · 已补"
                    hit.holiday != null -> "第 $blockWeek 周 · 停课"
                    hit.leave != null -> "第 $blockWeek 周 · ${hit.leave.type.label}"
                    else -> when (hit.occurrence) {
                        Occurrence.NORMAL -> ScheduleView.formatWeekSummary(hit.course.weeks)
                        Occurrence.MOVED_IN -> "第 $blockWeek 周 · 调入"
                        Occurrence.MOVED_OUT -> "第 $blockWeek 周 · 已调出"
                    }
                },
                holiday = hit.holiday,
                makeup = hit.makeup,
                madeUpNote = hit.madeUpNote,
                partner = hit.owner == OWNER_PARTNER,
                leave = hit.leave,
                dateIso = date?.iso?.takeIf { DateUtils.hasSemesterStart(schedule?.semesterStart) }
            )
        (sink ?: onCourseClick)?.invoke(click)
    }

    private fun blockDescription(block: Block): String {
        block.exam?.let { exam ->
            val seat = exam.seat.takeIf { it.isNotBlank() }?.let { context.getString(R.string.exam_seat, it) }
            return listOfNotNull(
                context.getString(R.string.exam_badge), exam.courseName, exam.date, exam.timeText,
                exam.position.takeIf { it.isNotBlank() }, seat
            ).joinToString("，")
        }
        block.event?.let { event ->
            val time = event.timeText(sectionsList)?.let { "，$it" }.orEmpty()
            val place = event.position.takeIf { it.isNotBlank() }?.let { "，地点$it" }.orEmpty()
            return ownerPrefix(block) + "日程${event.title}，周${dayName(block.col)}，" +
                "第${block.startSection}到${block.startSection + block.span - 1}节$time$place"
        }
        val status = when {
            block.makeup != null -> "，补第${block.makeup.sourceWeek}周周${dayName(block.makeup.sourceDay)}的课"
            block.madeUpNote != null -> "，已补课"
            block.holiday != null -> "，停课，当天不上课"
            else -> when (block.occurrence) {
                Occurrence.NORMAL -> ""
                Occurrence.MOVED_IN -> "，调入课程"
                Occurrence.MOVED_OUT -> "，已调出"
            }
        } + (block.leave?.let { "，${it.type.label}，这节课不去" } ?: "") + if (block.finished) "，已上" else ""
        val teacher = block.course.teacher.takeIf { it.isNotBlank() }?.let { "，教师$it" }.orEmpty()
        val place = block.course.position.takeIf { it.isNotBlank() }?.let { "，地点$it" }.orEmpty()
        return ownerPrefix(block) + "${block.course.name}$status，周${listOf("一", "二", "三", "四", "五", "六", "日").getOrElse(block.col - 1) { "" }}，第${block.startSection}到${block.startSection + block.span - 1}节$teacher$place"
    }

    /** 情侣周视图的无障碍描述先说是谁的：「小鹿：现代汉语…」。 */
    private fun ownerPrefix(block: Block): String {
        val layer = couple ?: return ""
        return (if (block.owner == OWNER_PARTNER) layer.partnerName else layer.myName) + "："
    }

    private fun dayName(day: Int) = listOf("一", "二", "三", "四", "五", "六", "日")
        .getOrElse(day - 1) { "?" }

    /** 补课目标日的展示文案，如「9月20日」。 */
    private fun madeUpDateText(s: Schedule, makeup: DayMakeup): String {
        val date = DateUtils.datesForWeek(s.semesterStart, makeup.targetWeek).getOrNull(makeup.targetDay - 1)
        return date?.let { "${it.month}月${it.day}日" } ?: "第 ${makeup.targetWeek} 周"
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibilityHelper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    companion object {
        /** 教室名允许的最大行数；实际行数仍受课程块剩余高度约束（见 fitLayout）。 */
        const val PLACE_MAX_LINES = 4
        /** 表头（星期 + 日期）高度，不随外观档位变化。 */
        const val HEADER_HEIGHT_RPX = 92f
        /** 单双周角标基准字号；实际字号再乘外观的文字缩放系数。 */
        const val BADGE_TEXT_RPX = 17f
        /** 日程与课程同格分栏时两栏之间的缝宽（设计稿单位），不要 0 距离贴在一起。 */
        const val SPLIT_GAP_RPX = 4f
        /** 七列模式下分栏块的额外字号收缩系数；五列分栏只降到七列档，不再乘。 */
        const val SPLIT_DENSE_SCALE = 0.85f
        const val MIN_SECTIONS = 8

        /** 松手吸附：无回弹，起步速度来自手指。 */
        private val PAGE_SETTLE = SpringSpec(0.36f)
        /** 箭头 / 周次面板跳转：整页位移更长，稍慢一点。 */
        private val PAGE_JUMP = SpringSpec(0.42f)
        /** 首/末周点箭头的碰壁回弹。 */
        private val PAGE_EDGE = SpringSpec(0.34f)
        private const val EDGE_BOUNCE_FRACTION = 0.06f
        /** 首/末周往外拖最多走多远（页宽比例），越拉越重。 */
        private const val EDGE_PULL_FRACTION = 0.18f
        /** 课程块按到底缩小的比例：0.96 就够，再小像是被吸进去。 */
        private const val PRESS_SHRINK = 0.04f
        /** 「已上」定时重绘比下课时刻晚一点点，避免因计时误差提前触发而白跑一次。 */
        const val FINISHED_TICK_SLACK_MS = 200L
        const val WEEKDAY_COUNT = WeekendDisplay.WEEKDAY_COUNT
        const val FULL_WEEK_COUNT = WeekendDisplay.FULL_WEEK_COUNT
        /** 表头日期虚拟视图 id 的起始偏移（无障碍）。 */
        const val DAY_VIEW_BASE = 1000
        /** WeekRender.marks：0 正常，1 停课，2 补课，3 已补（补课来源日）。 */
        const val MARK_OFF = 1
        const val MARK_MAKEUP = 2
        const val MARK_MADE_UP = 3
        /** Block.owner：情侣周视图里块属于谁。 */
        private const val FLY_MS = 600L
        private const val APPEAR_DELAY_MS = 120L
        private const val APPEAR_MS = 320L
        private const val HOLIDAY_STAGGER_MS = 80L
        private const val HOLIDAY_FADE_MS = 280L
        private const val MARK_POP_MS = 360L
        private const val INTRO_DROP_MS = 420f
        private const val INTRO_STAGGER_MS = 60f
        private const val INTRO_SPREAD_MS = 700f

        private const val STYLE_SOLID = 0
        private const val STYLE_GREY = 1
        private const val STYLE_GHOST = 2
        private const val STYLE_EVENT = 3
        private const val STYLE_SOFT = 4

        const val OWNER_ME = 0
        const val OWNER_PARTNER = 1
        private val TIME_COLUMN = mapOf(5 to 70f, 7 to 78f)

        fun timeColumnRpx(dayCount: Int): Float = TIME_COLUMN[dayCount] ?: TIME_COLUMN[FULL_WEEK_COUNT]!!

        /**
         * 实际用到的最大节次决定显示行数，最少 8、最多 12。
         *
         * 日程的结束节必须算进来：学校课表只排到下午时行数只有 8，
         * 晚上根本没有格子可以放「周五晚上的社团活动」，功能会直接不可用。
         */
        fun visibleSections(
            schedule: Schedule,
            events: List<PersonalEvent> = emptyList(),
            exams: List<EamsExam> = emptyList()
        ): List<TimeSlot> {
            val slots = ScheduleTime.slotsOf(schedule.timeSlots)
            val lastUsed = maxOf(
                schedule.courses.maxOfOrNull { it.endSection } ?: 0,
                schedule.adjustments.maxOfOrNull { it.targetEndSection } ?: 0,
                events.maxOfOrNull { it.endSection } ?: 0,
                exams.maxOfOrNull { ScheduleTime.sectionSpanFor(it.startTime, it.endTime, slots).last } ?: 0
            )
            val count = minOf(slots.size, maxOf(MIN_SECTIONS, lastUsed))
            return slots.take(count)
        }

    }
}
