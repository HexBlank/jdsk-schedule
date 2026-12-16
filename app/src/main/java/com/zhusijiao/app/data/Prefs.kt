package com.zhusijiao.app.data

import android.content.Context
import android.content.SharedPreferences
import com.zhusijiao.app.MainApplication
import com.zhusijiao.app.domain.ClassReminderSettings
import com.zhusijiao.app.domain.TimetableAppearance
import com.zhusijiao.app.domain.UpdateChannelOption
import com.zhusijiao.app.domain.UpdateChannelOptions
import com.zhusijiao.app.domain.WeekendDisplayMode
import com.zhusijiao.app.reminder.ClassReminders
import java.util.UUID

/**
 * 本地存储：基于 SharedPreferences 的键值存取。
 * 保存：登录 JWT、当前课表 id、匿名设备 id、本机课表数据。
 */
object Prefs {

    private const val FILE = "zhusijiao_prefs"
    private const val KEY_TOKEN = "zhusijiaoToken"
    private const val KEY_EAMS_COURSE_PAGE = "eamsCoursePage"
    private const val KEY_ACTIVE = "activeScheduleId"
    private const val KEY_DEVICE = "deviceId"
    private const val KEY_LOCAL_SCHEDULES = "localSchedulesV1"
    private const val KEY_LEGACY_DEMO_STATE = "zhusijiaoMockStateV1"
    private const val KEY_AUTO_UPDATE = "autoUpdateCheck"
    private const val KEY_DISMISSED_UPDATE = "dismissedUpdateCode"
    private const val KEY_SHOW_WEEKEND = "showWeekend"
    private const val KEY_WEEKEND_DISPLAY_MODE = "weekendDisplayMode"
    private const val KEY_CUSTOM_COURSE_COLORS = "customCourseColors"
    private const val KEY_SERVER_OVERRIDE = "serverBaseUrlOverride"
    private const val KEY_UPDATE_CHANNEL = "updateChannelId"
    private const val KEY_TT_ROW_HEIGHT = "timetableRowHeightLevel"
    private const val KEY_TT_PADDING = "timetablePaddingLevel"
    private const val KEY_TT_TEXT = "timetableTextLevel"
    private const val KEY_TT_FIT_SCREEN = "timetableFitScreen"
    private const val KEY_TT_SHOW_FINISHED = "timetableShowFinished"
    private const val KEY_TT_SHOW_DAY_FINISHED = "timetableShowDayFinished"
    private const val KEY_TT_STATE_STYLE = "timetableStateStyle"
    private const val KEY_TT_SHOW_NOW_LINE = "timetableShowNowLine"
    private const val KEY_TT_SHOW_NEXT_CLASS = "timetableShowNextClass"
    private const val KEY_TT_SOFT_COLOR = "timetableSoftColorStyle"
    private const val KEY_TT_SHOW_TEACHER = "timetableShowTeacher"
    private const val KEY_SCHEDULE_VIEW_MODE = "scheduleViewMode"
    private const val KEY_STATE_STYLE_TIP = "stateStyleTip"
    private const val TIP_PENDING = "pending"
    private const val TIP_DONE = "done"
    private const val KEY_CUSTOM_CHANNELS = "customUpdateChannels"
    private const val KEY_REMINDER_ENABLED = "classReminderEnabled"
    private const val KEY_REMINDER_LEAD = "classReminderLeadMinutes"
    private const val KEY_REMINDER_EVENTS = "classReminderIncludeEvents"
    private const val KEY_REMINDER_NOTIFIED = "classReminderNotifiedUpTo"
    private const val KEY_NOTIFICATION_ASKED = "notificationPermissionAsked"
    private const val KEY_COUPLE_SWAP_SIDES = "coupleSwapSides"
    private const val KEY_COUPLE_ONLY_PARTNER = "coupleOnlyPartner"
    private const val KEY_COUPLE_NOW_LINE = "coupleShowNowLine"
    private const val KEY_COUPLE_HIGHLIGHT_FREE = "coupleHighlightFree"
    private const val KEY_COUPLE_FREE_LABEL = "coupleFreeLabel"
    private const val KEY_WIDGET_SURFACE_STYLE = "widgetSurfaceStyle"
    private val HEX_COLOR = Regex("^#[0-9A-F]{6}$")

    enum class WidgetSurfaceStyle { SOLID, FROSTED, TRANSPARENT }

    private val sp: SharedPreferences by lazy {
        MainApplication.appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    var token: String?
        get() = sp.getString(KEY_TOKEN, null)
        set(value) = sp.edit().putString(KEY_TOKEN, value).apply()

    /** 上次成功读取课表的学校网页入口，保存时已移除查询参数和片段。 */
    var eamsCoursePage: String?
        get() = sp.getString(KEY_EAMS_COURSE_PAGE, null)
        set(value) = sp.edit().putString(KEY_EAMS_COURSE_PAGE, value).apply()

    /** 当前课表。上课提醒只提醒当前课表，所以切换时要重排提醒。 */
    var activeScheduleId: String
        get() = sp.getString(KEY_ACTIVE, "") ?: ""
        set(value) {
            if (value == activeScheduleId) return
            sp.edit().putString(KEY_ACTIVE, value).apply()
            ClassReminders.requestSync()
        }

    /** 稳定的匿名设备标识：首次启动生成并持久化，用于向后端换取 JWT。 */
    val deviceId: String
        get() {
            val existing = sp.getString(KEY_DEVICE, null)
            if (!existing.isNullOrBlank()) return existing
            val id = UUID.randomUUID().toString()
            sp.edit().putString(KEY_DEVICE, id).apply()
            return id
        }

    /** 打开时是否自动检查新版本（默认开启）。 */
    var autoUpdateCheck: Boolean
        get() = sp.getBoolean(KEY_AUTO_UPDATE, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_UPDATE, value).apply()

    /** 用户点「下次再说」时记录的版本号：同一版本只自动提醒一次。 */
    var dismissedUpdateCode: Int
        get() = sp.getInt(KEY_DISMISSED_UPDATE, 0)
        set(value) = sp.edit().putInt(KEY_DISMISSED_UPDATE, value).apply()

    /**
     * 周末列显示方式（默认 AUTO，即「当周周六日有课时才显示」开启）。
     * 迁移：旧版只有「始终显示」布尔值，开启者迁移为 ALWAYS；1.2.18 及更早可能存过
     * WEEKDAYS_ONLY（两开关全关），该模式会让用户漏看周末课程，已废弃，统一按 AUTO 处理。
     */
    var weekendDisplayMode: WeekendDisplayMode
        get() {
            val stored = sp.getString(KEY_WEEKEND_DISPLAY_MODE, null)
            if (stored != null) {
                return runCatching { WeekendDisplayMode.valueOf(stored) }.getOrDefault(WeekendDisplayMode.AUTO)
            }
            return if (sp.getBoolean(KEY_SHOW_WEEKEND, false)) {
                WeekendDisplayMode.ALWAYS
            } else {
                WeekendDisplayMode.AUTO
            }
        }
        set(value) {
            sp.edit()
                .putString(KEY_WEEKEND_DISPLAY_MODE, value.name)
                .remove(KEY_SHOW_WEEKEND)
                .apply()
        }

    /**
     * 课表外观（格子高度/留白/文字大小、铺满一屏、显示已上状态、当前时间线、下一节课提示条）。
     * 纯本机显示偏好，不随课表同步：同一份课表各人可以各调各的。
     */
    var timetableAppearance: TimetableAppearance
        get() = TimetableAppearance(
            rowHeightLevel = sp.getInt(KEY_TT_ROW_HEIGHT, TimetableAppearance.DEFAULT_ROW_HEIGHT_LEVEL)
                .coerceIn(TimetableAppearance.ROW_HEIGHTS.indices),
            paddingLevel = sp.getInt(KEY_TT_PADDING, TimetableAppearance.DEFAULT_PADDING_LEVEL)
                .coerceIn(TimetableAppearance.BLOCK_MARGINS.indices),
            textLevel = sp.getInt(KEY_TT_TEXT, TimetableAppearance.DEFAULT_TEXT_LEVEL)
                .coerceIn(TimetableAppearance.TEXT_SCALES.indices),
            fitScreen = sp.getBoolean(KEY_TT_FIT_SCREEN, false),
            showFinished = sp.getBoolean(KEY_TT_SHOW_FINISHED, false),
            showDayFinished = sp.getBoolean(KEY_TT_SHOW_DAY_FINISHED, true),
            stateStyle = if (sp.getInt(KEY_TT_STATE_STYLE, TimetableAppearance.STATE_STYLE_MODERN) ==
                TimetableAppearance.STATE_STYLE_CLASSIC
            ) TimetableAppearance.STATE_STYLE_CLASSIC else TimetableAppearance.STATE_STYLE_MODERN,
            showNowLine = sp.getBoolean(KEY_TT_SHOW_NOW_LINE, true),
            showNextClass = sp.getBoolean(KEY_TT_SHOW_NEXT_CLASS, true),
            softColorStyle = sp.getBoolean(KEY_TT_SOFT_COLOR, true),
            showTeacher = sp.getBoolean(KEY_TT_SHOW_TEACHER, true)
        )
        set(value) {
            sp.edit()
                .putInt(KEY_TT_ROW_HEIGHT, value.rowHeightLevel)
                .putInt(KEY_TT_PADDING, value.paddingLevel)
                .putInt(KEY_TT_TEXT, value.textLevel)
                .putBoolean(KEY_TT_FIT_SCREEN, value.fitScreen)
                .putBoolean(KEY_TT_SHOW_FINISHED, value.showFinished)
                .putBoolean(KEY_TT_SHOW_DAY_FINISHED, value.showDayFinished)
                .putInt(KEY_TT_STATE_STYLE, value.stateStyle)
                .putBoolean(KEY_TT_SHOW_NOW_LINE, value.showNowLine)
                .putBoolean(KEY_TT_SHOW_NEXT_CLASS, value.showNextClass)
                .putBoolean(KEY_TT_SOFT_COLOR, value.softColorStyle)
                .putBoolean(KEY_TT_SHOW_TEACHER, value.showTeacher)
                .apply()
        }

    /** 首页课表视图模式：false = 周视图（默认），true = 今日视图。 */
    var scheduleDayView: Boolean
        get() = sp.getBoolean(KEY_SCHEDULE_VIEW_MODE, false)
        set(value) = sp.edit().putBoolean(KEY_SCHEDULE_VIEW_MODE, value).apply()

    /** 桌面小部件底板样式：纯白圆底（默认）/ 半透明磨砂 / 透明底。 */
    var widgetSurfaceStyle: WidgetSurfaceStyle
        get() = runCatching {
            WidgetSurfaceStyle.valueOf(
                sp.getString(KEY_WIDGET_SURFACE_STYLE, WidgetSurfaceStyle.SOLID.name)
                    ?: WidgetSurfaceStyle.SOLID.name
            )
        }.getOrDefault(WidgetSurfaceStyle.SOLID)
        set(value) = sp.edit().putString(KEY_WIDGET_SURFACE_STYLE, value.name).apply()

    /**
     * 「停课和日程换了新样式」一次性提示的状态：从旧版本升级上来的用户才提示，全新安装不提示。
     * 第一次启动带这项功能的版本时由 [initStateStyleTip] 定下来，之后不再改判。
     */
    fun initStateStyleTip(upgradedFromOlder: Boolean) {
        if (sp.contains(KEY_STATE_STYLE_TIP)) return
        sp.edit().putString(KEY_STATE_STYLE_TIP, if (upgradedFromOlder) TIP_PENDING else TIP_DONE).apply()
    }

    val stateStyleTipPending: Boolean get() = sp.getString(KEY_STATE_STYLE_TIP, null) == TIP_PENDING

    fun markStateStyleTipShown() {
        sp.edit().putString(KEY_STATE_STYLE_TIP, TIP_DONE).apply()
    }

    /** 上课提醒设置（开关、提前量、是否提醒日程），纯本机偏好。改动后立即重排提醒。 */
    var classReminderSettings: ClassReminderSettings
        get() = ClassReminderSettings(
            enabled = sp.getBoolean(KEY_REMINDER_ENABLED, false),
            leadMinutes = ClassReminderSettings.normalizeLead(
                sp.getInt(KEY_REMINDER_LEAD, ClassReminderSettings.DEFAULT_LEAD_MINUTES)
            ),
            includeEvents = sp.getBoolean(KEY_REMINDER_EVENTS, false)
        )
        set(value) {
            sp.edit()
                .putBoolean(KEY_REMINDER_ENABLED, value.enabled)
                .putInt(KEY_REMINDER_LEAD, ClassReminderSettings.normalizeLead(value.leadMinutes))
                .putBoolean(KEY_REMINDER_EVENTS, value.includeEvents)
                .apply()
            ClassReminders.requestSync()
        }

    /** 已经发过上课提醒的最晚开始时刻（毫秒），防止同一节课被提醒两遍。 */
    var classReminderNotifiedUpTo: Long
        get() = sp.getLong(KEY_REMINDER_NOTIFIED, 0L)
        set(value) = sp.edit().putLong(KEY_REMINDER_NOTIFIED, value).apply()

    /** 是否已经弹过一次系统通知授权框：之后仍未允许时改为引导去系统设置。 */
    var notificationPermissionAsked: Boolean
        get() = sp.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_NOTIFICATION_ASKED, value).apply()

    // ===== 情侣课表：只影响本机的显示设置 =====

    /** 左右对换：默认自己在左；同时决定日视图两栏和周视图分栏、图例的顺序。 */
    var coupleSwapSides: Boolean
        get() = sp.getBoolean(KEY_COUPLE_SWAP_SIDES, false)
        set(value) = sp.edit().putBoolean(KEY_COUPLE_SWAP_SIDES, value).apply()

    /** 周视图「只看 TA」。 */
    var coupleOnlyPartner: Boolean
        get() = sp.getBoolean(KEY_COUPLE_ONLY_PARTNER, false)
        set(value) = sp.edit().putBoolean(KEY_COUPLE_ONLY_PARTNER, value).apply()

    /** 日视图的当前时间线，默认开。 */
    var coupleShowNowLine: Boolean
        get() = sp.getBoolean(KEY_COUPLE_NOW_LINE, true)
        set(value) = sp.edit().putBoolean(KEY_COUPLE_NOW_LINE, value).apply()

    /** 高亮两个人都有空的时段（日视图和周视图），默认关：学生空课多，开着满屏都是色块。 */
    var coupleHighlightFree: Boolean
        get() = sp.getBoolean(KEY_COUPLE_HIGHLIGHT_FREE, false)
        set(value) = sp.edit().putBoolean(KEY_COUPLE_HIGHLIGHT_FREE, value).apply()

    /** 日视图中轴上标出「都有空 2小时30分」，默认关。 */
    var coupleFreeLabel: Boolean
        get() = sp.getBoolean(KEY_COUPLE_FREE_LABEL, false)
        set(value) = sp.edit().putBoolean(KEY_COUPLE_FREE_LABEL, value).apply()

    /** 用户自己保存的课程颜色，仅保存在本机；实际选给课程的颜色仍随课表同步。 */
    var customCourseColors: List<String>
        get() = (sp.getString(KEY_CUSTOM_COURSE_COLORS, "") ?: "")
            .split('|')
            .map { it.trim().uppercase() }
            .filter(HEX_COLOR::matches)
            .distinct()
            .take(MAX_CUSTOM_COLORS)
        set(value) {
            val normalized = value
                .map { it.trim().uppercase() }
                .filter(HEX_COLOR::matches)
                .distinct()
                .takeLast(MAX_CUSTOM_COLORS)
            sp.edit().putString(KEY_CUSTOM_COURSE_COLORS, normalized.joinToString("|")).apply()
        }

    fun saveCustomCourseColor(hex: String) {
        val value = hex.trim().uppercase()
        if (!HEX_COLOR.matches(value)) return
        customCourseColors = customCourseColors.filterNot { it == value } + value
    }

    fun removeCustomCourseColor(hex: String) {
        customCourseColors = customCourseColors.filterNot { it.equals(hex, ignoreCase = true) }
    }

    /** 用户自定义的数据服务器地址（空 = 使用构建时内置默认）。仅本机联调地址允许 http。 */
    var serverBaseUrlOverride: String
        get() = (sp.getString(KEY_SERVER_OVERRIDE, "") ?: "").trim()
        set(value) = sp.edit().putString(KEY_SERVER_OVERRIDE, value.trim()).apply()

    /** 当前更新通道：stable / beta / 自定义通道 id。 */
    var updateChannelId: String
        get() = (sp.getString(KEY_UPDATE_CHANNEL, null) ?: UpdateChannelOptions.STABLE_ID).trim()
            .ifBlank { UpdateChannelOptions.STABLE_ID }
        set(value) = sp.edit().putString(KEY_UPDATE_CHANNEL, value.trim()).apply()

    /** 用户自建的更新通道（最多 [UpdateChannelOptions.MAX_CUSTOM] 个），随安装保留。 */
    var customUpdateChannels: List<UpdateChannelOption>
        get() = UpdateChannelOptions.parseCustom(sp.getString(KEY_CUSTOM_CHANNELS, "") ?: "")
        set(value) = sp.edit().putString(KEY_CUSTOM_CHANNELS, UpdateChannelOptions.toText(value)).apply()

    /** 新增自定义更新通道；地址已存在时直接返回已有通道，数量已满时返回 null。 */
    fun addCustomUpdateChannel(label: String, manifestUrl: String): UpdateChannelOption? {
        val cleanLabel = label.trim().take(20)
        val url = manifestUrl.trim()
        if (cleanLabel.isEmpty() || url.isEmpty()) return null
        val existing = customUpdateChannels
        existing.firstOrNull { it.manifestUrl == url }?.let { return it }
        if (existing.size >= UpdateChannelOptions.MAX_CUSTOM) return null
        val option = UpdateChannelOption("c-" + UUID.randomUUID().toString().substring(0, 8), cleanLabel, url)
        customUpdateChannels = existing + option
        return option
    }

    fun removeCustomUpdateChannel(id: String) {
        customUpdateChannels = customUpdateChannels.filterNot { it.id == id }
    }

    var localSchedulesJson: String?
        get() = sp.getString(KEY_LOCAL_SCHEDULES, null)
        set(value) = sp.edit().putString(KEY_LOCAL_SCHEDULES, value).apply()

    fun removeToken() = sp.edit().remove(KEY_TOKEN).apply()

    fun removeActiveSchedule() {
        sp.edit().remove(KEY_ACTIVE).apply()
        ClassReminders.requestSync()
    }

    fun removeLocalSchedules() = sp.edit().remove(KEY_LOCAL_SCHEDULES).apply()

    /** 删除账号/全部数据时连同长期设备凭据一起清除，下次启动生成全新身份。 */
    fun clearAllIdentityAndData(): Boolean {
        val cleared = sp.edit().clear().commit()
        // 提醒设置随之清空（即关闭），把已排好的提醒也撤掉
        ClassReminders.requestSync()
        return cleared
    }

    /** 升级安装时清掉旧演示模式状态及其当前课表指针；不会触碰新版本机课表。 */
    fun removeLegacyDemoData() {
        if (sp.contains(KEY_LEGACY_DEMO_STATE)) {
            sp.edit()
                .remove(KEY_LEGACY_DEMO_STATE)
                .remove(KEY_ACTIVE)
                .apply()
        }
    }

    private const val MAX_CUSTOM_COLORS = 12
}
