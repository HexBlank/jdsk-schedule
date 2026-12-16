package com.zhusijiao.app.ui.common

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import com.zhusijiao.app.R

/** 操作与选择列表共用的图标行，支持右侧次要值列（替代「·」拼接）及独立选中状态。 */
object MenuRows {
    fun group(parent: LinearLayout): LinearLayout = LinearLayout(parent.context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_sheet_group)
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) }
        parent.addView(this)
    }

    fun divider(parent: LinearLayout) {
        parent.addView(LayoutInflater.from(parent.context).inflate(R.layout.item_form_divider, parent, false))
    }

    fun row(
        parent: LinearLayout,
        label: String,
        icon: Int,
        danger: Boolean = false,
        selected: Boolean? = null,
        multiple: Boolean = false,
        value: String? = null,
        onClick: (LinearLayout) -> Unit
    ): LinearLayout {
        val context = parent.context
        val row = LayoutInflater.from(context).inflate(R.layout.item_action_row, parent, false) as LinearLayout
        val color = ContextCompat.getColor(
            context,
            when {
                danger -> R.color.danger_action
                selected == true -> R.color.pill_mint_fg
                else -> R.color.text_primary
            }
        )
        val iconTint = ContextCompat.getColor(
            context,
            when {
                danger -> R.color.danger_action
                selected == true -> R.color.pill_mint_fg
                else -> R.color.pill_neutral_fg
            }
        )
        val iconBg = when {
            danger -> R.drawable.bg_pill_danger
            selected == true -> R.drawable.bg_pill_mint
            else -> R.drawable.bg_pill_neutral
        }
        row.findViewById<TextView>(R.id.actionRowLabel).apply { text = label; setTextColor(color) }
        row.findViewById<ImageView>(R.id.actionRowIcon).apply {
            setImageResource(icon)
            setColorFilter(iconTint)
            setBackgroundResource(iconBg)
        }
        row.findViewById<TextView>(R.id.actionRowValue).apply {
            text = value.orEmpty()
            isVisible = !value.isNullOrBlank()
        }
        row.contentDescription = if (value.isNullOrBlank()) label else "$label $value"
        setSelected(row, selected)
        if (selected != null) {
            ViewCompat.setAccessibilityDelegate(row, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = if (multiple) android.widget.CheckBox::class.java.name else android.widget.RadioButton::class.java.name
                    info.isCheckable = true
                    info.isChecked = host.isSelected
                }
            })
        }
        row.setOnClickListener { onClick(row) }
        return row
    }

    fun setSelected(row: LinearLayout, selected: Boolean?) {
        row.findViewById<ImageView>(R.id.actionRowCheck).visibility = when (selected) {
            true -> View.VISIBLE
            false -> View.INVISIBLE
            null -> View.GONE
        }
        row.isSelected = selected == true
        if (selected != null) ViewCompat.setStateDescription(
            row,
            row.context.getString(if (selected) R.string.menu_selected else R.string.menu_unselected)
        )
    }

    private fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
