package com.zhusijiao.app.ui.common

import android.animation.ArgbEvaluator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import kotlin.math.abs
import kotlin.math.sin

/**
 * 项目统一的弹性开关控件（吸收 FlClash / iOS 手感）：
 * 弹簧驱动滑动 + 中段轻微横向果冻拉伸 + 按压微延展 + 轻触觉反馈。
 */
class ToggleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 开关状态变化回调（仅状态真正翻转时触发）。 */
    var onCheckedChange: ((Boolean) -> Unit)? = null

    var isChecked: Boolean = false
        private set

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1A000000
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, android.R.color.white)
    }
    private val thumbBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density * 0.75f
        color = ContextCompat.getColor(context, R.color.toggle_thumb_border)
    }
    private val trackRect = RectF()
    private val thumbRect = RectF()

    private val colorOn = ContextCompat.getColor(context, R.color.accent)
    private val colorOff = ContextCompat.getColor(context, R.color.toggle_track_off)
    private val argbEvaluator = ArgbEvaluator()

    private val progress = Spring(0f, 0.002f)
    private val press = Spring(0f, 0.005f)
    private val driver = SpringDriver(this, arrayOf(progress, press)) { invalidate() }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onDetachedFromWindow() {
        driver.stop()
        progress.finish()
        press.finish()
        super.onDetachedFromWindow()
    }

    /** 设置开关状态；animate=false 用于初始化，直接呈现不做动画。 */
    fun setChecked(checked: Boolean, animate: Boolean = true) {
        val changed = isChecked != checked
        isChecked = checked
        val target = if (checked) 1f else 0f
        if (animate && Motion.enabled() && isAttachedToWindow) {
            progress.springTo(target, SLIDE_SPEC)
            driver.start()
        } else {
            progress.jumpTo(target)
            invalidate()
        }
        if (changed) {
            if (animate) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onCheckedChange?.invoke(checked)
        }
    }

    fun toggle() {
        if (!isEnabled) return
        setChecked(!isChecked)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (Motion.enabled()) {
                    press.springTo(1f, SpringSpec.PRESS)
                    driver.start()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (Motion.enabled()) {
                    press.springTo(0f, SpringSpec.PRESS)
                    driver.start()
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        toggle()
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(52f).toInt(), widthMeasureSpec),
            resolveSize(dp(34f).toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress.value.coerceIn(0f, 1f)
        trackPaint.color = argbEvaluator.evaluate(t, colorOff, colorOn) as Int

        val trackW = dp(46f)
        val trackH = dp(27f)
        val left = (width - trackW) / 2f
        val top = (height - trackH) / 2f
        trackRect.set(left, top, left + trackW, top + trackH)
        canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, trackPaint)

        val inset = dp(2.5f)
        val thumbD = trackH - inset * 2f
        val motionStretch = sin(t * Math.PI).toFloat().coerceAtLeast(0f) * dp(3.5f)
        val pressStretch = press.value.coerceIn(0f, 1f) * dp(4.5f)
        val extraW = maxOf(motionStretch, pressStretch)
        val thumbW = thumbD + extraW
        val travel = trackW - inset * 2f - thumbW
        val thumbLeft = left + inset + travel * t
        val thumbTop = top + inset
        val r = thumbD / 2f

        thumbRect.set(thumbLeft, thumbTop + dp(1f), thumbLeft + thumbW, thumbTop + thumbD + dp(1f))
        canvas.drawRoundRect(thumbRect, r, r, thumbShadowPaint)

        thumbRect.set(thumbLeft, thumbTop, thumbLeft + thumbW, thumbTop + thumbD)
        canvas.drawRoundRect(thumbRect, r, r, thumbPaint)
        val halfStroke = thumbBorderPaint.strokeWidth / 2f
        thumbRect.inset(halfStroke, halfStroke)
        canvas.drawRoundRect(thumbRect, r, r, thumbBorderPaint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isChecked = isChecked
        info.isClickable = true
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private companion object {
        val SLIDE_SPEC = SpringSpec(0.28f, bounce = 0.14f)
    }
}
