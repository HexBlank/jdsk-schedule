package com.zhusijiao.app.ui.eams.rooms

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.ui.common.SheetDialog
import com.zhusijiao.app.util.Rpx

/** 空闲教室详情底部抽屉：完整名称、容量徽章、校区/楼栋/楼层/类型/空闲时段分组展示与一键复制。 */
internal class FreeRoomDetailSheet(
    context: Context,
    room: FreeRoom,
    floorText: String?,
    timeWindow: String,
    onCopy: () -> Unit
) : SheetDialog(context) {

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet)
            setPadding(Rpx.dp(18f), Rpx.dp(8f), Rpx.dp(18f), Rpx.dp(18f))
        }

        root.addView(View(context).apply {
            setBackgroundResource(R.drawable.bg_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(Rpx.dp(38f), Rpx.dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Rpx.dp(16f)
            }
        })

        // 顶部：大号醒目房号 + 完整全称副行 + 右侧语义容量大胶囊
        val parsed = FreeRoom.parseName(room.name)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(16f) }
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = parsed.code.ifEmpty { room.name }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (parsed.prefix.isNotEmpty()) 23f else 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        })
        if (parsed.prefix.isNotEmpty()) {
            titleCol.addView(TextView(context).apply {
                text = room.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(context, R.color.text_tertiary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = Rpx.dp(3f) }
            })
        }
        topRow.addView(titleCol)
        room.seats?.let { seats ->
            val (bgRes, fgRes) = when {
                seats >= 80 -> R.color.pill_amber_bg to R.color.pill_amber_fg
                seats >= 45 -> R.color.pill_blue_bg to R.color.pill_blue_fg
                else -> R.color.pill_mint_bg to R.color.pill_mint_fg
            }
            topRow.addView(TextView(context).apply {
                text = context.getString(R.string.free_rooms_seats, seats)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, fgRes))
                background = GradientDrawable().apply {
                    cornerRadius = Rpx.dp(100f).toFloat()
                    setColor(ContextCompat.getColor(context, bgRes))
                }
                setPadding(Rpx.dp(10f), Rpx.dp(5f), Rpx.dp(10f), Rpx.dp(5f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = Rpx.dp(10f) }
            })
        }
        root.addView(topRow)

        // 属性分组卡片
        val rows = buildList {
            if (room.campus.isNotBlank()) add(context.getString(R.string.free_rooms_campus) to room.campus)
            if (room.building.isNotBlank()) add(context.getString(R.string.free_rooms_building) to room.building)
            if (!floorText.isNullOrBlank()) add(context.getString(R.string.free_rooms_floor) to floorText)
            if (room.type.isNotBlank()) add(context.getString(R.string.free_rooms_type) to room.type)
            add(context.getString(R.string.free_rooms_detail_window) to timeWindow)
        }
        val group = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_group)
        }
        rows.forEachIndexed { idx, (label, value) ->
            if (idx > 0) {
                group.addView(View(context).apply {
                    setBackgroundColor(ContextCompat.getColor(context, R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = Rpx.dp(16f)
                    }
                })
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = Rpx.dp(46f)
                setPadding(Rpx.dp(16f), Rpx.dp(10f), Rpx.dp(16f), Rpx.dp(10f))
            }
            row.addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = Rpx.dp(12f) }
            })
            row.addView(TextView(context).apply {
                text = value
                gravity = Gravity.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            group.addView(row)
        }
        root.addView(group)

        // 底部复制按钮
        root.addView(TextView(context).apply {
            text = context.getString(R.string.free_rooms_detail_copy)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            setBackgroundResource(R.drawable.bg_primary_button)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Rpx.dp(48f)
            ).apply { topMargin = Rpx.dp(16f) }
            setOnClickListener {
                dismiss()
                onCopy()
            }
        })

        setContentView(root)
        setCanceledOnTouchOutside(true)
    }
}
