package com.zhusijiao.app.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.util.Rpx

/**
 * 项目统一的单选分段控件（吸收 FlClash / iOS Segmented Control 手感）：
 * 一体式柔和浅灰圆角轨道 + 自绘弹簧滑动纯白高光胶囊 + 选中项主色粗体。
 */
class SegmentedChoiceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    var selectedIndex: Int = 0
        private set

    private var labels: List<String> = emptyList()
    private var onSelected: ((Int) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.surface_muted)
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x121D2421
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.surface)
    }
    private val trackRect = RectF()
    private val thumbRect = RectF()

    private val colNormal = ContextCompat.getColor(context, R.color.text_secondary)
    private val colActive = ContextCompat.getColor(context, R.color.accent_strong)

    private val thumb = Spring(0f, 0.002f)
    private val driver = SpringDriver(this, arrayOf(thumb)) { invalidate() }

    private val padPx = Rpx.dp(4f)
    private val trackRadius = Rpx.dp(14f).toFloat()
    private val thumbRadius = Rpx.dp(10.5f).toFloat()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(padPx, padPx, padPx, padPx)
        setWillNotDraw(false)
    }

    override fun onDetachedFromWindow() {
        driver.stop()
        thumb.finish()
        super.onDetachedFromWindow()
    }

    fun configure(
        items: List<String>,
        initialIndex: Int,
        contentDescriptionPrefix: String,
        onSelected: (Int) -> Unit
    ) {
        labels = items
        this.onSelected = onSelected
        removeAllViews()
        items.forEachIndexed { index, label ->
            addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                includeFontPadding = false
                minHeight = Rpx.dp(40f)
                val padV = Rpx.dp(8f)
                setPadding(Rpx.dp(4f), padV, Rpx.dp(4f), padV)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                isClickable = true
                isFocusable = true
                contentDescription = "$contentDescriptionPrefix$label"
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (index != selectedIndex) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    setSelection(index, notify = true)
                }
            })
        }
        selectedIndex = initialIndex.coerceIn(items.indices.takeIf { !it.isEmpty() } ?: 0..0)
        thumb.jumpTo(selectedIndex.toFloat())
        updateTextStyles()
        invalidate()
    }

    fun setSelection(index: Int, notify: Boolean = false) {
        if (labels.isEmpty()) return
        val next = index.coerceIn(labels.indices)
        val changed = next != selectedIndex
        selectedIndex = next
        updateTextStyles()
        if (isLaidOut && Motion.enabled()) {
            thumb.springTo(selectedIndex.toFloat(), SLIDE_SPEC)
            driver.start()
        } else {
            thumb.jumpTo(selectedIndex.toFloat())
            invalidate()
        }
        if (notify && (changed || true)) onSelected?.invoke(selectedIndex)
    }

    private fun updateTextStyles() {
        for (childIndex in 0 until childCount) {
            (getChildAt(childIndex) as? TextView)?.apply {
                val active = childIndex == selectedIndex
                isSelected = active
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (active) colActive else colNormal)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        trackRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint)

        val count = childCount
        if (count > 0) {
            val innerW = (width - padPx * 2f).coerceAtLeast(1f)
            val segW = innerW / count
            val left = padPx + thumb.value.coerceIn(0f, (count - 1).toFloat()) * segW
            val top = padPx.toFloat()
            val right = left + segW
            val bottom = (height - padPx).toFloat()

            val shadowDy = 1.2f * Rpx.density
            thumbRect.set(left, top + shadowDy, right, bottom + shadowDy)
            canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbShadowPaint)

            thumbRect.set(left, top, right, bottom)
            canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbPaint)
        }
        super.onDraw(canvas)
    }

    private companion object {
        val SLIDE_SPEC = SpringSpec(0.30f, bounce = 0.12f)
    }
}
