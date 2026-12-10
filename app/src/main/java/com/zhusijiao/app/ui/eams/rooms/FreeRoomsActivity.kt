package com.zhusijiao.app.ui.eams.rooms

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.zhusijiao.app.R
import com.zhusijiao.app.databinding.ActivityFreeRoomsBinding
import com.zhusijiao.app.databinding.ItemFreeRoomBinding
import com.zhusijiao.app.domain.DateUtils
import com.zhusijiao.app.ui.common.ActionSheet
import com.zhusijiao.app.ui.common.BaseActivity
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

class FreeRoomsActivity : BaseActivity() {
    private enum class State { SELECT, LOADING, READY, NEEDS_LOGIN, DISABLED, BUSY, FAILED }
    private enum class Order(val label: Int) {
        BUILDING(R.string.free_rooms_by_building), SMALL(R.string.free_rooms_small_first), LARGE(R.string.free_rooms_large_first)
    }

    private lateinit var binding: ActivityFreeRoomsBinding
    private lateinit var query: FreeRoomQuery
    private lateinit var filterAction: TextView
    private lateinit var queryAction: TextView
    private var state = State.SELECT
    private var rooms = emptyList<FreeRoom>()
    private var choices = emptyMap<FreeRoomField, List<FreeRoomOption>>()
    private var syncedLabel = ""
    private var minSeats = 0
    private var order = Order.BUILDING
    private var visibleRows = ROWS_PER_PAGE
    private var readJob: Job? = null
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
        binding.header.setTitle(getString(R.string.free_rooms_title))
        binding.header.setBackVisible(true)
        binding.header.onBackClick = { finish() }
        filterAction = headerAction(R.string.free_rooms_filter) { showFilters() }
        binding.header.addAction(filterAction)
        queryAction = headerAction(R.string.free_rooms_query) {
            if (hasChoices && query.hasCampus) {
                Ui.hideKeyboard(binding.root)
                load(query)
            }
        }
        binding.header.addAction(queryAction)
        binding.campusRow.setOnClickListener { showSchoolChoices(FreeRoomField.CAMPUS) }
        binding.dateValue.setOnClickListener { showDates() }
        binding.timeValue.setOnClickListener {
            TimeRangeSheet(this, query.start, query.end) { startMinute, endMinute ->
                changeQuery(query.copy(start = startMinute, end = endMinute))
            }.show()
        }
        binding.search.doAfterTextChanged { resetList() }
        binding.statusAction.setOnClickListener {
            if (state == State.NEEDS_LOGIN && EamsAutomation.freeRoomsAvailable) {
                signIn.launch(Intent(this, EamsWebActivity::class.java).putExtra(EamsWebActivity.EXTRA_SESSION_ONLY, true))
            } else load(null)
        }
        binding.copyLog.setOnClickListener { SyncLogClipboard.copy(this, EamsFreeRoomReader.LOG_EVENT) }
        binding.more.setOnClickListener {
            visibleRows += ROWS_PER_PAGE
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
        EamsFreeRoomReader.log(if (requested == null) "加载筛选项" else
            "查询所选校区，教学楼 ${FreeRoomField.BUILDING in requested.filters}，类型 ${FreeRoomField.TYPE in requested.filters}")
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
                            choices = reading.options
                            query = query.copy(filters = query.filters.filter { (field, value) -> value in choices[field].orEmpty() })
                            EamsFreeRoomReader.log("已加载筛选项，校区 ${choices[FreeRoomField.CAMPUS].orEmpty().size} 个")
                            finishRead(State.SELECT)
                        }
                        is EamsFreeRoomReader.Reading.Rooms -> {
                            choices = reading.snapshot.choices
                            rooms = reading.snapshot.rooms
                            EamsFreeRoomReader.log("查询完成，返回 ${rooms.size} 间教室")
                            syncedLabel = FreeRoomQuery.clock(minutes(schoolTime()))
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
        visibleRows = ROWS_PER_PAGE
        binding.scroll.scrollTo(0, 0)
        finishRead(State.SELECT)
    }

    private fun resetList() {
        visibleRows = ROWS_PER_PAGE
        binding.scroll.scrollTo(0, 0)
        render()
    }

    private fun render() {
        binding.dateValue.text = dateLabel(query.date)
        binding.timeValue.text = getString(R.string.free_rooms_time, FreeRoomQuery.clock(query.start), FreeRoomQuery.clock(query.end))
        binding.campusValue.text = query.filters[FreeRoomField.CAMPUS]?.label ?: getString(R.string.free_rooms_select_campus)
        val editable = state != State.LOADING
        binding.campusRow.isEnabled = editable && hasChoices
        binding.dateValue.isEnabled = editable
        binding.timeValue.isEnabled = editable
        filterAction.isEnabled = editable && hasChoices
        filterAction.alpha = if (filterAction.isEnabled) 1f else 0.45f
        queryAction.isEnabled = editable && hasChoices && query.hasCampus
        queryAction.alpha = if (queryAction.isEnabled) 1f else 0.45f
        val filterCount = query.filters.keys.count { it != FreeRoomField.CAMPUS } +
            (if (minSeats > 0) 1 else 0) + (if (order != Order.BUILDING) 1 else 0)
        filterAction.text = if (filterCount == 0) getString(R.string.free_rooms_filter)
            else getString(R.string.free_rooms_filter_count, filterCount)
        val words = binding.search.text.toString().lowercase(Locale.ROOT).split(Regex("\\s+")).filter(String::isNotBlank)
        val sort = when (order) {
            Order.BUILDING -> FreeRoom.byLocation
            Order.SMALL -> compareBy<FreeRoom> { it.seats ?: Int.MAX_VALUE }.then(FreeRoom.byLocation)
            Order.LARGE -> compareByDescending<FreeRoom> { it.seats ?: -1 }.then(FreeRoom.byLocation)
        }
        val filtered = rooms.filter { it.matches(words, minSeats) }.sortedWith(sort)
        binding.status.text = when (state) {
            State.SELECT -> ""
            State.LOADING -> getString(if (hasChoices) R.string.free_rooms_loading else R.string.free_rooms_loading_options)
            State.NEEDS_LOGIN -> getString(R.string.eams_login_required)
            State.DISABLED -> getString(R.string.eams_auto_unavailable)
            State.BUSY -> getString(R.string.free_rooms_busy)
            State.FAILED -> httpFailure?.let { getString(R.string.free_rooms_http_failed, it.page.label, it.status) }
                ?: getString(if (hasChoices) R.string.free_rooms_failed else R.string.free_rooms_options_failed)
            State.READY -> if (filtered.isEmpty()) getString(R.string.free_rooms_no_match)
                else getString(R.string.free_rooms_status, filtered.size, syncedLabel)
        }
        val problem = state in setOf(State.NEEDS_LOGIN, State.DISABLED, State.BUSY, State.FAILED)
        binding.status.isVisible = state != State.SELECT
        binding.statusAction.isVisible = state == State.NEEDS_LOGIN || (problem && !hasChoices)
        binding.statusAction.setText(if (state == State.NEEDS_LOGIN) R.string.eams_login_action else R.string.common_retry)
        binding.copyLog.isVisible = problem
        binding.statusActions.isVisible = problem
        binding.search.isVisible = state == State.READY
        binding.searchDivider.isVisible = state == State.READY
        binding.results.isVisible = filtered.isNotEmpty() && state == State.READY
        binding.results.removeAllViews()
        if (state == State.READY) filtered.take(visibleRows).forEachIndexed { i, room ->
            if (i > 0) binding.results.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                setBackgroundColor(getColor(R.color.divider))
            })
            val item = ItemFreeRoomBinding.inflate(layoutInflater, binding.results, false)
            item.name.text = room.name
            item.location.text = listOf(room.campus, room.building, room.type).filter(String::isNotBlank).distinct().joinToString(" · ")
            item.location.isVisible = item.location.text.isNotEmpty()
            item.seats.text = room.seats?.let { getString(R.string.free_rooms_seats, it) }.orEmpty()
            item.seats.isVisible = room.seats != null
            binding.results.addView(item.root)
        }
        binding.more.isVisible = state == State.READY && filtered.size > visibleRows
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
                    add(ActionSheet.Item(filterLabel(fieldLabel(field), query.filters[field]?.label), R.drawable.ic_tune) {
                        showSchoolChoices(field)
                    })
                }
            }
            add(ActionSheet.Item(filterLabel(R.string.free_rooms_min_seats, minSeats.takeIf { it > 0 }?.toString()), R.drawable.ic_tune, group = 1) {
                val seats = listOf(0, 1, 20, 40, 60, 100).map { value ->
                    ActionSheet.Item(if (value == 0) getString(R.string.free_rooms_any) else getString(R.string.free_rooms_min_value, value),
                        selected = value == minSeats) { minSeats = value; resetList() }
                }
                ActionSheet(this@FreeRoomsActivity, getString(R.string.free_rooms_min_seats), seats).show()
            })
            add(ActionSheet.Item(filterLabel(R.string.free_rooms_sort, getString(order.label)), R.drawable.ic_tune, group = 1) {
                val orders = Order.entries.map { value ->
                    ActionSheet.Item(getString(value.label), selected = order == value) { order = value; resetList() }
                }
                ActionSheet(this@FreeRoomsActivity, getString(R.string.free_rooms_sort), orders).show()
            })
        }
        ActionSheet(this, getString(R.string.free_rooms_filter), items).show()
    }

    private fun showSchoolChoices(field: FreeRoomField) {
        val options = choices[field].orEmpty()
        val items = if (field == FreeRoomField.CAMPUS) options else listOf(null) + options
        val current = query.filters[field]
        ActionSheet(this, getString(fieldLabel(field)), items.map { option ->
            ActionSheet.Item(option?.label ?: getString(R.string.free_rooms_any), selected = option == current) {
                if (current == option) return@Item
                val filters = query.filters.toMutableMap()
                if (option == null) filters.remove(field) else filters[field] = option
                if (field == FreeRoomField.CAMPUS) filters.remove(FreeRoomField.BUILDING)
                changeQuery(query.copy(filters = filters))
            }
        }).show()
    }

    private fun fieldLabel(field: FreeRoomField) = when (field) {
        FreeRoomField.CAMPUS -> R.string.free_rooms_campus
        FreeRoomField.BUILDING -> R.string.free_rooms_building
        FreeRoomField.TYPE -> R.string.free_rooms_type
    }

    private fun filterLabel(label: Int, value: String?) = getString(R.string.free_rooms_filter_value,
        getString(label), value ?: getString(R.string.free_rooms_any))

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
        const val ROWS_PER_PAGE = 40
        const val COOLDOWN_MS = 30_000L
        var retryAfter = 0L
    }
}
