package com.zhusijiao.app.ui.eams.rooms

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.zhusijiao.app.R
import com.zhusijiao.app.databinding.ActivityFreeRoomsBinding
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.ui.common.ActionSheet
import com.zhusijiao.app.ui.common.BaseActivity
import com.zhusijiao.app.ui.common.SyncStatusIconView
import com.zhusijiao.app.ui.common.TimeRangeSheet
import com.zhusijiao.app.ui.eams.EamsWebActivity
import com.zhusijiao.app.ui.eams.automation.EamsAutomation
import com.zhusijiao.app.ui.eams.automation.EamsWebSession
import com.zhusijiao.app.util.Rpx
import com.zhusijiao.app.util.SyncLogClipboard
import com.zhusijiao.app.util.Ui
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 空闲教室查询页：顶部查询控制卡 + 快捷筛选胶囊 + 教学楼平面楼层矩阵可视化展示。 */
class FreeRoomsActivity : BaseActivity() {
    private enum class State { SELECT, LOADING, READY, NEEDS_LOGIN, DISABLED, BUSY, FAILED }
    private enum class Order(val label: Int) {
        BUILDING(R.string.free_rooms_by_building),
        SMALL(R.string.free_rooms_small_first),
        LARGE(R.string.free_rooms_large_first)
    }

    private enum class QuickPreset(val label: Int) {
        ALL(R.string.free_rooms_quick_all),
        LOW_FLOOR(R.string.free_rooms_quick_low),
        MID_FLOOR(R.string.free_rooms_quick_mid),
        HIGH_FLOOR(R.string.free_rooms_quick_high),
        LARGE_ROOM(R.string.free_rooms_quick_large)
    }

    private lateinit var binding: ActivityFreeRoomsBinding
    private lateinit var query: FreeRoomQuery
    private lateinit var filterAction: TextView
    private val choicesCache by lazy { FreeRoomChoicesCache(this) }
    private var state = State.SELECT
    private var rooms = emptyList<FreeRoom>()
    private var choices = emptyMap<FreeRoomField, List<FreeRoomOption>>()
    private var syncedLabel = ""
    private var minSeats = 0
    private var floors = emptySet<Int>()
    private var order = Order.BUILDING
    private var visibleGroups = GROUPS_PER_PAGE
    private var readJob: Job? = null
    private var loadingChoices = false
    private var httpFailure: EamsWebSession.Result.HttpFailure? = null

    private val hasChoices: Boolean get() = !choices[FreeRoomField.CAMPUS].isNullOrEmpty()

    private val signIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) load(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFreeRoomsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.liftAboveIme(binding.root)

        val now = schoolTime()
        val start = minutes(now).coerceAtMost(23 * 60 + 58)
        query = FreeRoomQuery(DateUtils.formatDate(now), start, (start + 60).coerceAtMost(23 * 60 + 59))
        choices = choicesCache.read()
        restoreLastCampus()
        if (hasChoices) EamsFreeRoomReader.log("已复用本地筛选项，校区 ${choices[FreeRoomField.CAMPUS].orEmpty().size} 个")

        binding.header.setTitle(getString(R.string.free_rooms_title))
        binding.header.setBackVisible(true)
        binding.header.onBackClick = { finish() }
        filterAction = headerAction(R.string.free_rooms_filter) { showFilters() }
        binding.header.addAction(filterAction)

        binding.campusRow.setOnClickListener { showSchoolChoices(FreeRoomField.CAMPUS) }
        binding.queryButton.setOnClickListener {
            if (hasChoices && query.hasCampus) {
                Ui.hideKeyboard(binding.root)
                load(query)
            }
        }
        binding.dateChip.setOnClickListener { showDates() }
        binding.timeChip.setOnClickListener {
            TimeRangeSheet(this, query.start, query.end) { startMinute, endMinute ->
                changeQuery(query.copy(start = startMinute, end = endMinute))
            }.show()
        }
        binding.search.doAfterTextChanged {
            binding.clearSearch.isVisible = !it.isNullOrEmpty()
            resetList()
        }
        binding.clearSearch.setOnClickListener {
            binding.search.text?.clear()
        }
        binding.statusAction.setOnClickListener {
            if (state == State.NEEDS_LOGIN && EamsAutomation.freeRoomsAvailable) {
                signIn.launch(Intent(this, EamsWebActivity::class.java).putExtra(EamsWebActivity.EXTRA_SESSION_ONLY, true))
            } else load(null)
        }
        binding.copyLog.setOnClickListener { SyncLogClipboard.copy(this, EamsFreeRoomReader.LOG_EVENT) }
        binding.more.setOnClickListener {
            visibleGroups += GROUPS_PER_PAGE
            render()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.getCurrentWebViewPackage()?.versionName?.let { EamsFreeRoomReader.log("WebView 版本 $it") }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (state == State.SELECT && !hasChoices) load(null)
    }

    override fun onPause() {
        if (readJob?.isActive == true) {
            readJob?.cancel()
            readJob = null
            EamsFreeRoomReader.log("页面离开，已取消读取")
            finishRead(State.SELECT)
        }
        super.onPause()
    }

    private fun load(requested: FreeRoomQuery?) {
        if (readJob?.isActive == true) return
        if (requested != null && (!hasChoices || !requested.hasCampus)) return
        if (requested != null && SystemClock.elapsedRealtime() < retryAfter) {
            EamsFreeRoomReader.log("学校查询冷却中，未提交")
            finishRead(State.BUSY)
            return
        }
        val previousResult = query.takeIf { requested == null && state == State.READY }
        loadingChoices = requested == null
        EamsFreeRoomReader.log(if (requested == null) {
            if (hasChoices) "手动刷新筛选项" else "加载筛选项"
        } else {
            "查询所选校区，教学楼 ${FreeRoomField.BUILDING in requested.filters}，类型 ${FreeRoomField.TYPE in requested.filters}"
        })
        httpFailure = null
        state = State.LOADING
        render()
        readJob = lifecycleScope.launch {
            try {
                EamsAutomation.reloadPolicy()
                if (!EamsAutomation.freeRoomsAvailable) {
                    finishRead(State.DISABLED)
                    return@launch
                }
                val result = EamsFreeRoomReader(binding.resultsHost).read(requested)
                if (!EamsAutomation.freeRoomsAvailable) {
                    finishRead(State.DISABLED)
                    return@launch
                }
                when (result) {
                    EamsWebSession.Result.NeedsLogin -> finishRead(State.NEEDS_LOGIN)
                    is EamsWebSession.Result.HttpFailure -> {
                        httpFailure = result
                        finishRead(State.FAILED)
                    }
                    is EamsWebSession.Result.Data -> when (val reading = result.value) {
                        is EamsFreeRoomReader.Reading.SessionExpired -> finishRead(State.NEEDS_LOGIN)
                        is EamsFreeRoomReader.Reading.HttpFailure -> {
                            httpFailure = reading.failure
                            finishRead(State.FAILED)
                        }
                        is EamsFreeRoomReader.Reading.Choices -> {
                            saveChoices(reading.options)
                            EamsFreeRoomReader.log("已加载筛选项，校区 ${choices[FreeRoomField.CAMPUS].orEmpty().size} 个")
                            if (previousResult == query) {
                                state = State.READY
                                render()
                            } else finishRead(State.SELECT)
                        }
                        is EamsFreeRoomReader.Reading.ChangedChoices -> {
                            saveChoices(reading.options)
                            EamsFreeRoomReader.log("所选条件已从学校选项中移除，已更新筛选项")
                            finishRead(State.SELECT)
                            Ui.toast(this@FreeRoomsActivity, getString(R.string.free_rooms_options_changed))
                        }
                        is EamsFreeRoomReader.Reading.Rooms -> {
                            saveChoices(reading.snapshot.choices)
                            rooms = reading.snapshot.rooms
                            EamsFreeRoomReader.log("查询完成，返回 ${rooms.size} 间教室")
                            syncedLabel = FreeRoomQuery.clock(minutes(schoolTime()))
                            visibleGroups = GROUPS_PER_PAGE
                            state = State.READY
                            render()
                        }
                        EamsFreeRoomReader.Reading.Busy -> {
                            retryAfter = SystemClock.elapsedRealtime() + COOLDOWN_MS
                            finishRead(State.BUSY)
                        }
                        EamsFreeRoomReader.Reading.Failed -> finishRead(State.FAILED)
                    }
                    null -> finishRead(State.FAILED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                EamsFreeRoomReader.log("读取异常 ${error.javaClass.simpleName}")
                finishRead(State.FAILED)
            }
        }
    }

    private fun saveChoices(options: Map<FreeRoomField, List<FreeRoomOption>>) {
        choicesCache.save(options)
        choices = options
        query = query.withChoices(options)
        restoreLastCampus()
    }

    /** 自动恢复用户上次选择的校区，不必每次打开都重新选。 */
    private fun restoreLastCampus() {
        if (query.hasCampus) return
        val lastId = choicesCache.readLastCampusId() ?: return
        val matched = choices[FreeRoomField.CAMPUS]?.firstOrNull { it.id == lastId } ?: return
        query = query.copy(filters = query.filters + (FreeRoomField.CAMPUS to matched))
    }

    private fun finishRead(result: State) {
        when (result) {
            State.NEEDS_LOGIN -> EamsFreeRoomReader.log("需要登录教务")
            State.DISABLED -> EamsFreeRoomReader.log("空闲教室未开放")
            State.FAILED -> EamsFreeRoomReader.log("读取失败")
            else -> Unit
        }
        rooms = emptyList()
        state = result
        render()
    }

    private fun changeQuery(value: FreeRoomQuery) {
        if (query == value) return
        query = value
        visibleGroups = GROUPS_PER_PAGE
        binding.scroll.scrollTo(0, 0)
        finishRead(State.SELECT)
    }

    private fun resetList() {
        visibleGroups = GROUPS_PER_PAGE
        render()
    }

    private fun render() {
        binding.dateValue.text = dateLabel(query.date)
        binding.timeValue.text = getString(
            R.string.free_rooms_time,
            FreeRoomQuery.clock(query.start),
            FreeRoomQuery.clock(query.end)
        )
        binding.campusValue.text = query.filters[FreeRoomField.CAMPUS]?.label
            ?: getString(R.string.free_rooms_select_campus)

        val editable = state != State.LOADING
        binding.campusRow.isEnabled = editable && hasChoices
        binding.dateChip.isEnabled = editable
        binding.timeChip.isEnabled = editable
        filterAction.isEnabled = editable && hasChoices
        filterAction.alpha = if (filterAction.isEnabled) 1f else 0.45f
        binding.queryButton.isEnabled = editable && hasChoices && query.hasCampus
        binding.queryButton.alpha = if (binding.queryButton.isEnabled) 1f else 0.45f

        val filterCount = query.filters.keys.count { it != FreeRoomField.CAMPUS } +
            (if (minSeats > 0) 1 else 0) + (if (floors.isNotEmpty()) 1 else 0) + (if (order != Order.BUILDING) 1 else 0)
        filterAction.text = if (filterCount == 0) {
            getString(R.string.free_rooms_filter)
        } else {
            getString(R.string.free_rooms_filter_count, filterCount)
        }

        val words = binding.search.text.toString().lowercase(Locale.ROOT).split(Regex("\\s+")).filter(String::isNotBlank)
        val sort = when (order) {
            Order.BUILDING -> FreeRoom.byLocation
            Order.SMALL -> compareBy<FreeRoom> { it.seats ?: Int.MAX_VALUE }.then(FreeRoom.byLocation)
            Order.LARGE -> compareByDescending<FreeRoom> { it.seats ?: -1 }.then(FreeRoom.byLocation)
        }
        val filtered = rooms.filter { it.matches(words, minSeats, floors) }.sortedWith(sort)

        // 工具区与统计条
        binding.readyTools.isVisible = state == State.READY
        if (state == State.READY) {
            val buildingCount = filtered.map { it.building.ifBlank { it.campus } }.distinct().size
            binding.summaryRoomsBadge.text = getString(R.string.free_rooms_count_badge, filtered.size)
            binding.summaryBuildingsBadge.text = getString(R.string.free_rooms_building_count, buildingCount)
            binding.summaryBuildingsBadge.isVisible = buildingCount > 0
            binding.summaryTimeText.text = getString(R.string.free_rooms_updated_at, syncedLabel)
            renderQuickChips()
        }

        // 状态卡片（加载 / 异常 / 无匹配）
        val problem = state in setOf(State.NEEDS_LOGIN, State.DISABLED, State.BUSY, State.FAILED)
        val emptyMatch = state == State.READY && filtered.isEmpty()
        val showStatusCard = state == State.LOADING || problem || emptyMatch
        binding.statusCard.isVisible = showStatusCard
        if (showStatusCard) {
            binding.statusIcon.state = when {
                state == State.LOADING -> SyncStatusIconView.State.LOADING
                state == State.NEEDS_LOGIN || state == State.BUSY || state == State.DISABLED -> SyncStatusIconView.State.WARN
                state == State.FAILED -> SyncStatusIconView.State.ERROR
                else -> SyncStatusIconView.State.IDLE
            }
            binding.status.text = when (state) {
                State.LOADING -> getString(if (loadingChoices) R.string.free_rooms_loading_options else R.string.free_rooms_loading)
                State.NEEDS_LOGIN -> getString(R.string.eams_login_required)
                State.DISABLED -> getString(R.string.eams_auto_unavailable)
                State.BUSY -> getString(R.string.free_rooms_busy)
                State.FAILED -> httpFailure?.let { getString(R.string.free_rooms_http_failed, it.page.label, it.status) }
                    ?: getString(if (loadingChoices) R.string.free_rooms_options_failed else R.string.free_rooms_failed)
                else -> getString(R.string.free_rooms_no_match)
            }
            binding.statusAction.isVisible = state == State.NEEDS_LOGIN || (problem && loadingChoices)
            binding.statusAction.setText(if (state == State.NEEDS_LOGIN) R.string.eams_login_action else R.string.common_retry)
            binding.copyLog.isVisible = problem
            binding.statusActions.isVisible = problem
        }

        // 结果矩阵 / 排行流
        binding.results.removeAllViews()
        val hasResults = state == State.READY && filtered.isNotEmpty()
        binding.results.isVisible = hasResults
        if (!hasResults) {
            binding.more.isVisible = false
            return
        }

        if (order == Order.BUILDING) {
            renderBuildingMatrix(filtered)
        } else {
            renderCapacityRanking(filtered)
        }
    }

    /** 快捷筛选胶囊：低/中/高楼层与大教室一键切换。 */
    private fun renderQuickChips() {
        binding.quickChipsRow.removeAllViews()
        val activePreset = currentQuickPreset()
        QuickPreset.entries.forEachIndexed { index, preset ->
            val selected = preset == activePreset
            val chip = TextView(this).apply {
                text = getString(preset.label)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(getColor(if (selected) R.color.surface else R.color.text_secondary))
                background = GradientDrawable().apply {
                    cornerRadius = Rpx.dp(100f).toFloat()
                    setColor(getColor(if (selected) R.color.accent else R.color.surface))
                }
                setPadding(Rpx.dp(13f), Rpx.dp(7f), Rpx.dp(13f), Rpx.dp(7f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index > 0) marginStart = Rpx.dp(8f)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    applyQuickPreset(preset)
                }
            }
            binding.quickChipsRow.addView(chip)
        }
    }

    private fun currentQuickPreset(): QuickPreset? = when {
        floors.isEmpty() && minSeats == 0 -> QuickPreset.ALL
        floors == setOf(1, 2) && minSeats == 0 -> QuickPreset.LOW_FLOOR
        floors == setOf(3, 4) && minSeats == 0 -> QuickPreset.MID_FLOOR
        floors == (5..12).toSet() && minSeats == 0 -> QuickPreset.HIGH_FLOOR
        floors.isEmpty() && minSeats == 60 -> QuickPreset.LARGE_ROOM
        else -> null
    }

    private fun applyQuickPreset(preset: QuickPreset) {
        when (preset) {
            QuickPreset.ALL -> {
                floors = emptySet()
                minSeats = 0
            }
            QuickPreset.LOW_FLOOR -> {
                floors = setOf(1, 2)
                minSeats = 0
            }
            QuickPreset.MID_FLOOR -> {
                floors = setOf(3, 4)
                minSeats = 0
            }
            QuickPreset.HIGH_FLOOR -> {
                floors = (5..12).toSet()
                minSeats = 0
            }
            QuickPreset.LARGE_ROOM -> {
                floors = emptySet()
                minSeats = 60
            }
        }
        resetList()
    }

    /**
     * 核心创新视图：按教学楼分卡，卡内按楼层标尺分层，右侧以 2 列色彩微卡网格呈现教室号、座位数与类型。
     * 一眼扫清空间分布与容量梯度，点击任意教室直接复制位置。
     */
    private fun renderBuildingMatrix(filtered: List<FreeRoom>) {
        val showCampusTag = filtered.map { it.campus }.filter { it.isNotBlank() }.distinct().size > 1
        val groups = filtered.groupBy {
            Pair(it.campus.trim(), it.building.trim().ifBlank { getString(R.string.free_rooms_building_other) })
        }.entries.toList()

        groups.take(visibleGroups).forEachIndexed { groupIdx, (key, buildingRooms) ->
            val (campus, building) = key
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(Rpx.dp(15f), Rpx.dp(14f), Rpx.dp(15f), Rpx.dp(14f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (groupIdx > 0) topMargin = Rpx.dp(12f)
                }
            }

            val summary = FreeRoom.summarizeBuilding(buildingRooms, building)
            val showPrefixSubtitle = summary.dominantPrefix.isNotBlank() && summary.dominantPrefix != building

            // 楼栋标题头（提取出的主前缀放副行，整栋统一类型提炼成微胶囊，卡片彻底零噪音）
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headerRow.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_building)
                setColorFilter(getColor(R.color.pill_cyan_fg))
                setBackgroundResource(R.drawable.bg_icon_cyan)
                val p = Rpx.dp(6f)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(Rpx.dp(32f), Rpx.dp(32f)).apply {
                    marginEnd = Rpx.dp(10f)
                }
            })
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(this).apply {
                text = building
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (showPrefixSubtitle) {
                titleCol.addView(TextView(this).apply {
                    text = summary.dominantPrefix
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(getColor(R.color.text_tertiary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = Rpx.dp(2f) }
                })
            }
            headerRow.addView(titleCol)
            if (summary.uniformType.isNotBlank()) {
                headerRow.addView(buildTagPill(summary.uniformType, R.drawable.bg_pill_neutral, R.color.pill_neutral_fg).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = Rpx.dp(6f) }
                })
            } else if (showCampusTag && campus.isNotBlank()) {
                headerRow.addView(buildTagPill(campus, R.drawable.bg_pill_neutral, R.color.pill_neutral_fg).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = Rpx.dp(6f) }
                })
            }
            headerRow.addView(buildTagPill(
                getString(R.string.free_rooms_building_rooms, buildingRooms.size),
                R.drawable.bg_pill_mint,
                R.color.pill_mint_fg,
                bold = true
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = Rpx.dp(6f) }
            })
            card.addView(headerRow)

            // 按楼层分层绘制楼层标尺 + 3 列高信噪比房间铭牌矩阵（长场馆名自动宽卡不截断）
            val byFloor = buildingRooms.groupBy { it.floor }
                .entries
                .sortedBy { it.key ?: Int.MAX_VALUE }

            byFloor.forEachIndexed { floorIdx, (floor, floorRooms) ->
                card.addView(View(this).apply {
                    setBackgroundColor(getColor(R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        topMargin = Rpx.dp(if (floorIdx == 0) 12f else 10f)
                        bottomMargin = Rpx.dp(if (floorIdx == 0) 12f else 10f)
                    }
                })

                val floorRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }

                // 左侧楼层标牌（电梯面板风）
                val floorTag = TextView(this).apply {
                    text = when {
                        floor == null -> getString(R.string.free_rooms_floor_unknown)
                        floor < 0 -> getString(R.string.free_rooms_basement_short, -floor)
                        else -> getString(R.string.free_rooms_floor_short, floor)
                    }
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (floor == null) 10f else 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(getColor(R.color.text_secondary))
                    background = GradientDrawable().apply {
                        cornerRadius = Rpx.dp(9f).toFloat()
                        setColor(getColor(R.color.surface_muted))
                    }
                    layoutParams = LinearLayout.LayoutParams(Rpx.dp(36f), Rpx.dp(30f)).apply {
                        marginEnd = Rpx.dp(10f)
                        topMargin = Rpx.dp(2f)
                    }
                }
                floorRow.addView(floorTag)

                val gridCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val sortedRooms = floorRooms.sortedWith(
                    compareBy<FreeRoom> { summary.cards[it]?.code?.length ?: 0 }
                        .thenBy { summary.cards[it]?.code.orEmpty() }
                )
                val compactRooms = sortedRooms.filter { summary.cards[it]?.isCompact == true }
                val wideRooms = sortedRooms.filter { summary.cards[it]?.isCompact != true }

                var rowCount = 0
                // 紧凑房号（205 / 301 / A202）：3 列等宽铭牌矩阵，一屏一眼全扫清
                compactRooms.chunked(3).forEach { triple ->
                    val line = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (rowCount > 0) topMargin = Rpx.dp(8f)
                        }
                    }
                    triple.forEachIndexed { colIdx, room ->
                        val disp = summary.cards.getValue(room)
                        line.addView(buildCompactRoomTile(room, disp).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (colIdx > 0) marginStart = Rpx.dp(7f)
                            }
                        })
                    }
                    repeat(3 - triple.size) {
                        line.addView(View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                                marginStart = Rpx.dp(7f)
                            }
                        })
                    }
                    gridCol.addView(line)
                    rowCount++
                }

                // 长名称场地（如东丽新场馆 / 301机房）：独立宽卡，确保全称可读零截断
                wideRooms.forEach { room ->
                    val disp = summary.cards.getValue(room)
                    gridCol.addView(buildWideRoomTile(room, disp).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (rowCount > 0) topMargin = Rpx.dp(8f)
                        }
                    })
                    rowCount++
                }

                floorRow.addView(gridCol)
                card.addView(floorRow)
            }
            binding.results.addView(card)
        }
        binding.more.isVisible = groups.size > visibleGroups
        binding.more.setText(R.string.free_rooms_more)
    }

    /** 3 列紧凑房间铭牌卡：大号粗体房号居绝对焦点 + 柔和容量色卡，信噪比拉满。 */
    private fun buildCompactRoomTile(room: FreeRoom, display: FreeRoom.RoomCardDisplay): View {
        val (bgRes, seatFgRes) = seatColors(room.seats)
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = Rpx.dp(56f)
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(12f).toFloat()
                setColor(getColor(bgRes))
            }
            setPadding(Rpx.dp(6f), Rpx.dp(9f), Rpx.dp(6f), Rpx.dp(9f))
            isClickable = true
            isFocusable = true
            stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press_scale)
            setOnClickListener { showRoomDetail(room) }
        }

        tile.addView(TextView(this).apply {
            text = display.code
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
            setTextColor(getColor(R.color.text_primary))
            maxLines = 1
        })

        val subLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Rpx.dp(4f) }
        }
        room.seats?.let { seats ->
            subLine.addView(TextView(this).apply {
                text = getString(R.string.free_rooms_seats, seats)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setTextColor(getColor(seatFgRes))
                maxLines = 1
            })
        }
        if (subLine.childCount > 0) tile.addView(subLine)

        if (display.secondaryTag.isNotBlank()) {
            tile.addView(TextView(this).apply {
                text = display.secondaryTag
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(getColor(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(2f) }
            })
        }
        return tile
    }

    /** 长名称教室/场馆宽卡：左大号名称 + 右语义容量，避免截断。 */
    private fun buildWideRoomTile(room: FreeRoom, display: FreeRoom.RoomCardDisplay): View {
        val (bgRes, seatFgRes) = seatColors(room.seats)
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Rpx.dp(52f)
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(12f).toFloat()
                setColor(getColor(bgRes))
            }
            setPadding(Rpx.dp(12f), Rpx.dp(9f), Rpx.dp(12f), Rpx.dp(9f))
            isClickable = true
            isFocusable = true
            stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press_scale)
            setOnClickListener { showRoomDetail(room) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = display.code
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        room.seats?.let { seats ->
            topRow.addView(TextView(this).apply {
                text = getString(R.string.free_rooms_seats, seats)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(getColor(seatFgRes))
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = Rpx.dp(8f) }
            })
        }
        tile.addView(topRow)

        if (display.secondaryTag.isNotBlank()) {
            tile.addView(TextView(this).apply {
                text = display.secondaryTag
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(getColor(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(3f) }
            })
        }
        return tile
    }

    private fun seatColors(seats: Int?): Pair<Int, Int> = when {
        seats == null -> R.color.surface_muted to R.color.text_tertiary
        seats >= 80 -> R.color.pill_amber_bg to R.color.pill_amber_fg
        seats >= 45 -> R.color.pill_blue_bg to R.color.pill_blue_fg
        else -> R.color.pill_mint_bg to R.color.pill_mint_fg
    }

    /** 容量排序模式：左侧醒目容量徽章 + 右侧教室名与独立标签胶囊（绝无「·」）。 */
    private fun renderCapacityRanking(filtered: List<FreeRoom>) {
        val limit = visibleGroups * 8
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
        }
        filtered.take(limit).forEachIndexed { index, room ->
            if (index > 0) {
                card.addView(View(this).apply {
                    setBackgroundColor(getColor(R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = Rpx.dp(72f)
                    }
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_menu_row)
                setPadding(Rpx.dp(14f), Rpx.dp(12f), Rpx.dp(14f), Rpx.dp(12f))
                isClickable = true
                isFocusable = true
                setOnClickListener { showRoomDetail(room) }
            }
            val (badgeBg, badgeFg) = when {
                room.seats == null -> R.drawable.bg_icon_neutral to R.color.pill_neutral_fg
                room.seats >= 80 -> R.drawable.bg_icon_amber to R.color.pill_amber_fg
                room.seats >= 45 -> R.drawable.bg_icon_blue to R.color.pill_blue_fg
                else -> R.drawable.bg_icon_mint to R.color.pill_mint_fg
            }
            val seatBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(badgeBg)
                layoutParams = LinearLayout.LayoutParams(Rpx.dp(46f), Rpx.dp(44f)).apply {
                    marginEnd = Rpx.dp(12f)
                }
            }
            seatBox.addView(TextView(this).apply {
                text = room.seats?.toString() ?: "-"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setTextColor(getColor(badgeFg))
            })
            if (room.seats != null) {
                seatBox.addView(TextView(this).apply {
                    text = "座"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    includeFontPadding = false
                    setTextColor(getColor(badgeFg))
                })
            }
            row.addView(seatBox)

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val parsed = FreeRoom.parseName(room.name)
            info.addView(TextView(this).apply {
                text = parsed.code.ifEmpty { room.name }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val tags = listOfNotNull(
                parsed.prefix.ifBlank { room.building }.takeIf { it.isNotBlank() && it != parsed.code },
                room.floor?.let(::floorLabel),
                room.type.takeIf { it.isNotBlank() }
            )
            if (tags.isNotEmpty()) {
                val tagRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = Rpx.dp(5f) }
                }
                tags.forEachIndexed { tagIdx, label ->
                    tagRow.addView(buildTagPill(label, R.drawable.bg_pill_neutral, R.color.pill_neutral_fg).apply {
                        if (tagIdx > 0) {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = Rpx.dp(6f) }
                        }
                    })
                }
                info.addView(tagRow)
            }
            row.addView(info)
            card.addView(row)
        }
        binding.results.addView(card)
        binding.more.isVisible = filtered.size > limit
    }

    private fun showRoomDetail(room: FreeRoom) {
        val window = "${dateLabel(query.date)} ${getString(R.string.free_rooms_time, FreeRoomQuery.clock(query.start), FreeRoomQuery.clock(query.end))}"
        FreeRoomDetailSheet(
            context = this,
            room = room,
            floorText = room.floor?.let(::floorLabel),
            timeWindow = window
        ) { copyRoom(room) }.show()
    }

    private fun copyRoom(room: FreeRoom) {
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val full = if (room.building.isNotBlank() && !room.name.contains(room.building) &&
            !room.name.contains("教学楼") && !room.name.contains("实验楼")
        ) {
            "${room.building} ${room.name}"
        } else {
            room.name
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("空闲教室", full))
        Ui.toastSuccess(this, getString(R.string.free_rooms_copied, full))
    }

    private fun buildTagPill(text: String, bgRes: Int, fgRes: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            setBackgroundResource(bgRes)
            setTextColor(ContextCompat.getColor(this@FreeRoomsActivity, fgRes))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            setPadding(Rpx.dp(7f), Rpx.dp(3f), Rpx.dp(7f), Rpx.dp(3f))
        }

    private fun showDates() {
        Ui.hideKeyboard(binding.root)
        val today = schoolTime()
        val items = (0..6).map { offset ->
            val date = (today.clone() as Calendar).apply { add(Calendar.DATE, offset) }.let(DateUtils::formatDate)
            ActionSheet.Item(dateLabel(date), R.drawable.ic_calendar, selected = query.date == date) {
                changeQuery(query.copy(date = date))
            }
        }
        ActionSheet(this, getString(R.string.free_rooms_date), items).show()
    }

    private fun showFilters() {
        Ui.hideKeyboard(binding.root)
        val items = buildList {
            FreeRoomField.entries.forEach { field ->
                if (field != FreeRoomField.CAMPUS && !choices[field].isNullOrEmpty()) {
                    add(
                        ActionSheet.Item(
                            label = getString(fieldLabel(field)),
                            icon = R.drawable.ic_tune,
                            value = query.filters[field]?.label ?: getString(R.string.free_rooms_any)
                        ) { showSchoolChoices(field) }
                    )
                }
            }
            val floorValue = when (floors.size) {
                0 -> getString(R.string.free_rooms_any)
                1 -> floorLabel(floors.single())
                else -> getString(R.string.free_rooms_floor_count, floors.size)
            }
            add(
                ActionSheet.Item(
                    label = getString(R.string.free_rooms_floor),
                    icon = R.drawable.ic_tune,
                    group = 1,
                    value = floorValue
                ) { showFloors() }
            )
            add(
                ActionSheet.Item(
                    label = getString(R.string.free_rooms_min_seats),
                    icon = R.drawable.ic_tune,
                    group = 1,
                    value = minSeats.takeIf { it > 0 }?.let { getString(R.string.free_rooms_min_value, it) }
                        ?: getString(R.string.free_rooms_any)
                ) {
                    val seats = listOf(0, 1, 20, 40, 60, 100).map { value ->
                        ActionSheet.Item(
                            if (value == 0) getString(R.string.free_rooms_any)
                            else getString(R.string.free_rooms_min_value, value),
                            selected = value == minSeats
                        ) { minSeats = value; resetList() }
                    }
                    ActionSheet(this@FreeRoomsActivity, getString(R.string.free_rooms_min_seats), seats).show()
                }
            )
            add(
                ActionSheet.Item(
                    label = getString(R.string.free_rooms_sort),
                    icon = R.drawable.ic_tune,
                    group = 1,
                    value = getString(order.label)
                ) {
                    val orders = Order.entries.map { value ->
                        ActionSheet.Item(getString(value.label), selected = order == value) {
                            order = value
                            resetList()
                        }
                    }
                    ActionSheet(this@FreeRoomsActivity, getString(R.string.free_rooms_sort), orders).show()
                }
            )
        }
        ActionSheet(this, getString(R.string.free_rooms_filter), items).show()
    }

    private fun showFloors() {
        val options = ((1..9).toSet() + rooms.mapNotNull(FreeRoom::floor) + floors).sorted()
        val items = buildList {
            add(ActionSheet.Item(getString(R.string.free_rooms_any), R.drawable.ic_tune) {
                floors = emptySet()
                resetList()
            })
            options.forEach { floor ->
                add(ActionSheet.Item(floorLabel(floor), R.drawable.ic_tune, group = 1, selected = floor in floors) {
                    floors = if (floor in floors) floors - floor else floors + floor
                    resetList()
                })
            }
        }
        ActionSheet(this, getString(R.string.free_rooms_floor), items, multiple = true).show()
    }

    private fun floorLabel(floor: Int): String = if (floor < 0) {
        getString(R.string.free_rooms_basement_value, -floor)
    } else {
        getString(R.string.free_rooms_floor_value, floor)
    }

    private fun showSchoolChoices(field: FreeRoomField) {
        val options = choices[field].orEmpty()
        val current = query.filters[field]
        if (field == FreeRoomField.CAMPUS) {
            CampusPickerSheet(
                context = this,
                options = options,
                current = current,
                onRefresh = { load(null) }
            ) { selected ->
                if (current == selected) return@CampusPickerSheet
                choicesCache.saveLastCampusId(selected.id)
                val filters = query.filters.toMutableMap()
                filters[FreeRoomField.CAMPUS] = selected
                filters.remove(FreeRoomField.BUILDING)
                changeQuery(query.copy(filters = filters))
            }.show()
            return
        }
        val items = listOf(null) + options
        val rows = items.map { option ->
            ActionSheet.Item(
                option?.label ?: getString(R.string.free_rooms_any),
                selected = option == current
            ) {
                if (current == option) return@Item
                val filters = query.filters.toMutableMap()
                if (option == null) filters.remove(field) else filters[field] = option
                changeQuery(query.copy(filters = filters))
            }
        }
        ActionSheet(this, getString(fieldLabel(field)), rows).show()
    }

    private fun fieldLabel(field: FreeRoomField) = when (field) {
        FreeRoomField.CAMPUS -> R.string.free_rooms_campus
        FreeRoomField.BUILDING -> R.string.free_rooms_building
        FreeRoomField.TYPE -> R.string.free_rooms_type
    }

    private fun dateLabel(date: String): String {
        val now = schoolTime()
        return when (date) {
            DateUtils.formatDate(now) -> getString(R.string.leave_today)
            DateUtils.formatDate(now.apply { add(Calendar.DATE, 1) }) -> getString(R.string.free_rooms_tomorrow)
            else -> date
        }
    }

    private fun headerAction(label: Int, run: () -> Unit) = TextView(this).apply {
        setText(label)
        setTextColor(getColor(R.color.accent_strong))
        minHeight = Rpx.dp(48f)
        minWidth = Rpx.dp(48f)
        gravity = Gravity.CENTER
        setPadding(Rpx.dp(8f), 0, Rpx.dp(8f), 0)
        setOnClickListener { run() }
    }

    private fun schoolTime() = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
    private fun minutes(time: Calendar) = time.get(Calendar.HOUR_OF_DAY) * 60 + time.get(Calendar.MINUTE)

    private companion object {
        const val GROUPS_PER_PAGE = 8
        const val COOLDOWN_MS = 30_000L
        var retryAfter = 0L
    }
}
