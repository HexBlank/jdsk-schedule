package com.zhusijiao.app.ui.eams.automation

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.domain.Course
import com.zhusijiao.app.domain.EamsScheduleDiff
import com.zhusijiao.app.domain.Schedule
import com.zhusijiao.app.ui.common.MaxHeightScrollView
import com.zhusijiao.app.ui.common.Motion
import com.zhusijiao.app.ui.common.SheetDialog
import com.zhusijiao.app.util.Rpx

/**
 * 教务系统课表更新差异对比抽屉（克制原生排版，无竖条、无圆点、无多层套娃）：
 * - 仅有单一变动类型时不占位画空宫格，直接进入变动列表；多类别时展示轻量筛选胶囊；
 * - 单层柔和卡片内靠清晰字重、极淡分割线、删除线与色彩层次直觉对比字段前后变化；
 * - 底部一键原地覆盖（保留原名/开学日/配色/作息）或暂不覆盖 / 存为新课表。
 */
internal class EamsDiffSheet(
    context: Context,
    private val target: Schedule,
    private val diff: EamsScheduleDiff.Result,
    private val onOverwrite: (sheet: EamsDiffSheet) -> Unit,
    private val onSaveAsNew: () -> Unit
) : SheetDialog(context) {

    private var activeFilter: EamsScheduleDiff.Kind? = null
    private val filterChips = mutableMapOf<EamsScheduleDiff.Kind?, TextView>()
    private val listContainer: LinearLayout
    private val primaryBtn: TextView
    private val secondaryBtn: TextView
    private val altActionBtn: TextView
    private var busy = false

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet)
            setPadding(Rpx.dp(18f), Rpx.dp(8f), Rpx.dp(18f), Rpx.dp(18f))
        }

        // 把手
        root.addView(View(context).apply {
            setBackgroundResource(R.drawable.bg_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(Rpx.dp(38f), Rpx.dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Rpx.dp(14f)
            }
        })

        // 标题行：左主标题 + 右安静课表名
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(12f) }
        }
        header.addView(TextView(context).apply {
            text = context.getString(
                if (diff.isCrossTerm) R.string.eams_diff_title_cross_term else R.string.eams_diff_title
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = target.name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
            maxWidth = Rpx.dp(136f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = Rpx.dp(8f) }
        })
        root.addView(header)

        // 跨学期醒目提示条
        if (diff.isCrossTerm) {
            root.addView(buildCrossTermBanner())
        }

        // 仅在同时存在多种变动类别时展示轻量筛选行；单一类别直接省略，避免空宫格
        val presentKinds = listOf(
            EamsScheduleDiff.Kind.ADDED to diff.addedCount,
            EamsScheduleDiff.Kind.CHANGED to diff.changedCount,
            EamsScheduleDiff.Kind.REMOVED to diff.removedCount
        ).filter { it.second > 0 }
        if (presentKinds.size >= 2) {
            root.addView(buildFilterBar(presentKinds))
        }

        // 变动明细滚动区
        val scroll = MaxHeightScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Rpx.dp(2f), 0, Rpx.dp(4f))
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        // 覆盖清空手动调课的后果提示
        if (target.adjustments.isNotEmpty() && !diff.isCrossTerm) {
            root.addView(TextView(context).apply {
                text = context.getString(R.string.eams_diff_adjustments_warn, target.adjustments.size)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(context, R.color.pill_amber_fg))
                background = GradientDrawable().apply {
                    cornerRadius = Rpx.dp(11f).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.pill_amber_bg))
                }
                setPadding(Rpx.dp(12f), Rpx.dp(8f), Rpx.dp(12f), Rpx.dp(8f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(10f) }
            })
        }

        // 底部双按钮决策区
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Rpx.dp(14f) }
        }
        secondaryBtn = TextView(context).apply {
            text = context.getString(R.string.eams_diff_btn_ignore)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(14f).toFloat()
                setColor(ContextCompat.getColor(context, R.color.surface_muted))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!busy) dismiss()
            }
        }
        primaryBtn = TextView(context).apply {
            text = context.getString(
                if (diff.isCrossTerm) R.string.eams_diff_btn_import_new else R.string.eams_diff_btn_overwrite
            )
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            setBackgroundResource(R.drawable.bg_primary_button)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (busy) return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (diff.isCrossTerm) {
                    dismiss()
                    onSaveAsNew()
                } else {
                    onOverwrite(this@EamsDiffSheet)
                }
            }
        }
        actionsRow.addView(secondaryBtn, LinearLayout.LayoutParams(0, Rpx.dp(48f), 0.9f))
        actionsRow.addView(primaryBtn, LinearLayout.LayoutParams(0, Rpx.dp(48f), 1.4f).apply {
            marginStart = Rpx.dp(10f)
        })
        root.addView(actionsRow)

        // 底部轻巧备选入口
        altActionBtn = TextView(context).apply {
            text = context.getString(
                if (diff.isCrossTerm) R.string.eams_diff_btn_overwrite else R.string.eams_diff_btn_save_new
            )
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
            setPadding(Rpx.dp(12f), Rpx.dp(10f), Rpx.dp(12f), Rpx.dp(2f))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Rpx.dp(2f)
            }
            setOnClickListener {
                if (busy) return@setOnClickListener
                if (diff.isCrossTerm) {
                    onOverwrite(this@EamsDiffSheet)
                } else {
                    dismiss()
                    onSaveAsNew()
                }
            }
        }
        root.addView(altActionBtn)

        refreshFilterChips()
        renderEntries(stagger = true)

        setContentView(root)
        setCanceledOnTouchOutside(true)
    }

    fun setBusy(loading: Boolean) {
        busy = loading
        setCancelable(!loading)
        setCanceledOnTouchOutside(!loading)
        primaryBtn.isEnabled = !loading
        primaryBtn.alpha = if (loading) 0.65f else 1f
        secondaryBtn.isEnabled = !loading
        secondaryBtn.alpha = if (loading) 0.45f else 1f
        altActionBtn.isEnabled = !loading
        altActionBtn.alpha = if (loading) 0.4f else 1f
        primaryBtn.text = context.getString(
            when {
                loading -> R.string.eams_diff_btn_overwriting
                diff.isCrossTerm -> R.string.eams_diff_btn_import_new
                else -> R.string.eams_diff_btn_overwrite
            }
        )
    }

    private fun buildCrossTermBanner(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(14f).toFloat()
                setColor(ContextCompat.getColor(context, R.color.pill_amber_bg))
            }
            setPadding(Rpx.dp(13f), Rpx.dp(10f), Rpx.dp(13f), Rpx.dp(10f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(12f) }
        }
        if (diff.oldTermLabel.isNotBlank() && diff.newTermLabel.isNotBlank()) {
            val flow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            flow.addView(TextView(context).apply {
                text = diff.oldTermLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            })
            flow.addView(TextView(context).apply {
                text = "  →  "
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.pill_amber_fg))
            })
            flow.addView(TextView(context).apply {
                text = diff.newTermLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.pill_amber_fg))
            })
            box.addView(flow)
        }
        box.addView(TextView(context).apply {
            text = context.getString(R.string.eams_diff_cross_term_warn)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.pill_amber_fg))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (diff.oldTermLabel.isNotBlank() && diff.newTermLabel.isNotBlank()) topMargin = Rpx.dp(4f)
            }
        })
        return box
    }

    /** 仅展示实际有变动的筛选胶囊行，清爽紧凑。 */
    private fun buildFilterBar(presentKinds: List<Pair<EamsScheduleDiff.Kind, Int>>): View {
        val hScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(12f) }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val items = buildList<Pair<EamsScheduleDiff.Kind?, String>> {
            add(null to context.getString(R.string.eams_diff_filter_all, diff.entries.size))
            presentKinds.forEach { (kind, count) ->
                val label = when (kind) {
                    EamsScheduleDiff.Kind.ADDED -> context.getString(R.string.eams_diff_added)
                    EamsScheduleDiff.Kind.CHANGED -> context.getString(R.string.eams_diff_changed)
                    EamsScheduleDiff.Kind.REMOVED -> context.getString(R.string.eams_diff_removed)
                }
                add(kind to "$label $count")
            }
        }

        items.forEachIndexed { idx, (kind, text) ->
            val chip = TextView(context).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(Rpx.dp(12f), Rpx.dp(6f), Rpx.dp(12f), Rpx.dp(6f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) marginStart = Rpx.dp(8f) }
                setOnClickListener {
                    if (busy || activeFilter == kind) return@setOnClickListener
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    activeFilter = kind
                    refreshFilterChips()
                    renderEntries(stagger = false)
                }
            }
            filterChips[kind] = chip
            row.addView(chip)
        }
        hScroll.addView(row)
        return hScroll
    }

    private fun refreshFilterChips() {
        val accent = ContextCompat.getColor(context, R.color.accent)
        val mutedBg = ContextCompat.getColor(context, R.color.surface_muted)
        val textSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        filterChips.forEach { (kind, chip) ->
            val selected = activeFilter == kind
            chip.background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(100f).toFloat()
                setColor(if (selected) accent else mutedBg)
            }
            chip.setTextColor(if (selected) ContextCompat.getColor(context, android.R.color.white) else textSecondary)
            chip.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun renderEntries(stagger: Boolean) {
        listContainer.removeAllViews()
        val shown = if (activeFilter == null) diff.entries else diff.entries.filter { it.kind == activeFilter }
        if (shown.isEmpty()) {
            listContainer.addView(TextView(context).apply {
                text = context.getString(R.string.eams_diff_empty_filter)
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
                setPadding(0, Rpx.dp(20f), 0, Rpx.dp(20f))
            })
            return
        }

        shown.forEachIndexed { idx, entry ->
            val card = buildEntryCard(entry)
            listContainer.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) topMargin = Rpx.dp(9f)
            })
            if (Motion.enabled()) {
                if (stagger && idx < 6) {
                    card.alpha = 0f
                    card.translationY = Rpx.dp(10f).toFloat()
                    card.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setStartDelay(45L + idx * 35L)
                        .setDuration(230L)
                        .setInterpolator(Motion.EASE_OUT)
                        .start()
                } else if (!stagger && idx < 8) {
                    card.alpha = 0f
                    card.animate()
                        .alpha(1f)
                        .setDuration(170L)
                        .setInterpolator(Motion.EASE_OUT)
                        .start()
                }
            }
        }

        if (activeFilter == null && diff.unchangedCount > 0) {
            listContainer.addView(TextView(context).apply {
                text = context.getString(R.string.eams_diff_unchanged, diff.unchangedCount)
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
                setPadding(0, Rpx.dp(12f), 0, Rpx.dp(4f))
            })
        }
    }

    /**
     * 纯净单层卡片：无左侧竖条、无装饰圆点、无多层色块套娃，纯粹依靠排版字重与留白传递层次。
     */
    private fun buildEntryCard(entry: EamsScheduleDiff.Entry): View {
        val (statusText, statusColor) = when (entry.kind) {
            EamsScheduleDiff.Kind.ADDED -> context.getString(R.string.eams_diff_added) to
                ContextCompat.getColor(context, R.color.pill_mint_fg)
            EamsScheduleDiff.Kind.CHANGED -> context.getString(R.string.eams_diff_changed) to
                ContextCompat.getColor(context, R.color.pill_amber_fg)
            EamsScheduleDiff.Kind.REMOVED -> context.getString(R.string.eams_diff_removed) to
                ContextCompat.getColor(context, R.color.pill_rose_fg)
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(15f).toFloat()
                setColor(ContextCompat.getColor(context, R.color.surface_muted))
            }
            setPadding(Rpx.dp(15f), Rpx.dp(13f), Rpx.dp(15f), Rpx.dp(13f))
        }

        // 顶行：左侧粗体课名 + 右侧安静语义文字状态（零色块、零竖条、零圆点）
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(context).apply {
            text = entry.courseName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (entry is EamsScheduleDiff.Entry.Removed) R.color.text_secondary else R.color.text_primary
                )
            )
            if (entry is EamsScheduleDiff.Entry.Removed) {
                paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            }
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        titleRow.addView(TextView(context).apply {
            text = statusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(statusColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = Rpx.dp(10f) }
        })
        card.addView(titleRow)

        when (entry) {
            is EamsScheduleDiff.Entry.Added -> card.addView(buildCourseMeta(entry.course, faded = false))
            is EamsScheduleDiff.Entry.Removed -> card.addView(buildCourseMeta(entry.course, faded = true))
            is EamsScheduleDiff.Entry.Changed -> {
                if (entry.changes.none { it.field == EamsScheduleDiff.Field.TIME }) {
                    card.addView(TextView(context).apply {
                        text = EamsScheduleDiff.formatSlot(entry.after)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = Rpx.dp(3f) }
                    })
                }
                // 极淡水平分割线隔开标题与字段变化，拍平嵌套
                card.addView(View(context).apply {
                    setBackgroundColor(ContextCompat.getColor(context, R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        topMargin = Rpx.dp(10f)
                        bottomMargin = Rpx.dp(2f)
                    }
                })
                entry.changes.forEach { change ->
                    card.addView(buildFieldChangeRow(change))
                }
            }
        }
        return card
    }

    /** 新增 / 移除课程的干净纯文字双行元信息（不用中点拼接）。 */
    private fun buildCourseMeta(course: Course, faded: Boolean): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Rpx.dp(6f) }
        }
        val fg = ContextCompat.getColor(context, if (faded) R.color.text_tertiary else R.color.text_secondary)
        val line1Parts = listOfNotNull(
            EamsScheduleDiff.formatSlot(course).takeIf { it.isNotBlank() },
            EamsScheduleDiff.formatWeeks(course.weeks).takeIf { it.isNotBlank() }
        )
        if (line1Parts.isNotEmpty()) {
            box.addView(TextView(context).apply {
                text = line1Parts.joinToString("   ")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(fg)
            })
        }
        val line2Parts = listOfNotNull(
            course.position.trim().takeIf { it.isNotEmpty() },
            course.teacher.trim().takeIf { it.isNotEmpty() }
        )
        if (line2Parts.isNotEmpty()) {
            box.addView(TextView(context).apply {
                text = line2Parts.joinToString("   ")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(fg)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(3f) }
            })
        }
        return box
    }

    /** 扁平化纯文字前后对比行：左侧淡灰字段名 + 右侧「淡灰删除线旧值 → 深绿加粗新值」。 */
    private fun buildFieldChangeRow(change: EamsScheduleDiff.FieldChange): View {
        val labelRes = when (change.field) {
            EamsScheduleDiff.Field.TIME -> R.string.eams_diff_field_time
            EamsScheduleDiff.Field.POSITION -> R.string.eams_diff_field_position
            EamsScheduleDiff.Field.WEEKS -> R.string.eams_diff_field_weeks
            EamsScheduleDiff.Field.TEACHER -> R.string.eams_diff_field_teacher
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Rpx.dp(7f) }
        }
        row.addView(TextView(context).apply {
            text = context.getString(labelRes)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
            layoutParams = LinearLayout.LayoutParams(Rpx.dp(38f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = Rpx.dp(8f)
            }
        })

        val oldFg = ContextCompat.getColor(context, R.color.text_tertiary)
        val newFg = ContextCompat.getColor(context, R.color.text_primary)
        val arrowFg = ContextCompat.getColor(context, R.color.accent)

        val compact = change.before.length + change.after.length <= 18
        val diffBox = LinearLayout(context).apply {
            orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (compact) Gravity.CENTER_VERTICAL else Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        diffBox.addView(TextView(context).apply {
            text = change.before
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(oldFg)
            paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        })
        if (compact) {
            diffBox.addView(TextView(context).apply {
                text = "  →  "
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(arrowFg)
            })
            diffBox.addView(TextView(context).apply {
                text = change.after
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(newFg)
            })
        } else {
            val secondLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(3f) }
            }
            secondLine.addView(TextView(context).apply {
                text = "→ "
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(arrowFg)
            })
            secondLine.addView(TextView(context).apply {
                text = change.after
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(newFg)
            })
            diffBox.addView(secondLine)
        }
        row.addView(diffBox)
        return row
    }
}
