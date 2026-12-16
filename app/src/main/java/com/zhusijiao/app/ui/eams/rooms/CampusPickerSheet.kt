package com.zhusijiao.app.ui.eams.rooms

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.ui.common.MaxHeightScrollView
import com.zhusijiao.app.ui.common.SheetDialog
import com.zhusijiao.app.util.Rpx

/**
 * 校区选择面板（吸收 FlClash 卡片网格风格）：
 * 顶栏右侧圆形刷新按钮；短校区名自动双列卡片网格排布，长校区名独占宽行；
 * 选中态柔和薄荷绿高亮 + 右侧绿勾，一屏直观全览。
 */
internal class CampusPickerSheet(
    context: Context,
    options: List<FreeRoomOption>,
    current: FreeRoomOption?,
    onRefresh: () -> Unit,
    onSelect: (FreeRoomOption) -> Unit
) : SheetDialog(context) {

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

        // 标题行：左标题 + 右侧圆形刷新图标按钮
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(14f) }
        }
        header.addView(TextView(context).apply {
            text = context.getString(R.string.free_rooms_campus_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_sync)
            setColorFilter(ContextCompat.getColor(context, R.color.accent_strong))
            setBackgroundResource(R.drawable.bg_pill_mint)
            val p = Rpx.dp(9f)
            setPadding(p, p, p, p)
            contentDescription = context.getString(R.string.free_rooms_refresh_campuses)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(Rpx.dp(36f), Rpx.dp(36f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                dismiss()
                onRefresh()
            }
        })
        root.addView(header)

        // 自适应双列/单列大圆角卡片网格（短项两两成对，长项独占一行）
        val scroll = MaxHeightScrollView(context)
        val grid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val pendingShorts = mutableListOf<FreeRoomOption>()
        fun flushPair(items: List<FreeRoomOption>) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = Rpx.dp(9f) }
            }
            items.forEachIndexed { idx, opt ->
                row.addView(buildCampusTile(context, opt, opt == current) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dismiss()
                    onSelect(opt)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = Rpx.dp(9f)
                    }
                })
            }
            if (items.size == 1) {
                row.addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                        marginStart = Rpx.dp(9f)
                    }
                })
            }
            grid.addView(row)
        }

        options.forEach { opt ->
            val isLong = opt.label.length > 7
            if (isLong) {
                if (pendingShorts.isNotEmpty()) {
                    flushPair(pendingShorts.toList())
                    pendingShorts.clear()
                }
                grid.addView(buildCampusTile(context, opt, opt == current) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dismiss()
                    onSelect(opt)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = Rpx.dp(9f) }
                })
            } else {
                pendingShorts += opt
                if (pendingShorts.size == 2) {
                    flushPair(pendingShorts.toList())
                    pendingShorts.clear()
                }
            }
        }
        if (pendingShorts.isNotEmpty()) {
            flushPair(pendingShorts.toList())
            pendingShorts.clear()
        }

        scroll.addView(grid)
        root.addView(scroll)
        setContentView(root)
        setCanceledOnTouchOutside(true)
    }

    private fun buildCampusTile(
        context: Context,
        option: FreeRoomOption,
        selected: Boolean,
        onClick: View.() -> Unit
    ): View {
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Rpx.dp(48f)
            setPadding(Rpx.dp(14f), Rpx.dp(12f), Rpx.dp(12f), Rpx.dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(14f).toFloat()
                setColor(
                    ContextCompat.getColor(
                        context,
                        if (selected) R.color.pill_mint_bg else R.color.surface_muted
                    )
                )
            }
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }
        tile.addView(TextView(context).apply {
            text = option.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.pill_mint_fg else R.color.text_primary
                )
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (selected) {
            tile.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_menu_check)
                setColorFilter(ContextCompat.getColor(context, R.color.accent))
                layoutParams = LinearLayout.LayoutParams(Rpx.dp(18f), Rpx.dp(18f)).apply {
                    marginStart = Rpx.dp(6f)
                }
            })
        }
        return tile
    }
}
