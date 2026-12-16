package com.zhusijiao.app.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.util.Rpx
import kotlin.math.abs
import kotlin.math.min

/**
 * 轻巧自绘阻尼下拉触发容器（零第三方依赖）：
 * 当内部滚动视图在顶部且竖直下拉时，内容跟随橡皮筋下移并在顶部露出精致拉动胶囊；
 * 越过阈值轻震一次，松手弹簧回位并触发 [onPullRefresh]。横向翻周手势完全放行。
 */
class PullSyncLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var pullEnabled: Boolean = true
    var onPullRefresh: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val triggerPx = 56f * Rpx.density
    private val maxPullPx = 80f * Rpx.density

    private val offset = Spring(0f, 0.5f)
    private val driver = SpringDriver(this, arrayOf(offset)) { applyOffset() }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var armed = false

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2f * Rpx.density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val pillRect = RectF()
    private val arcRect = RectF()

    private val colPillNormal = ContextCompat.getColor(context, R.color.surface)
    private val colPillArmed = ContextCompat.getColor(context, R.color.pill_mint_bg)
    private val colTextNormal = ContextCompat.getColor(context, R.color.text_secondary)
    private val colTextArmed = ContextCompat.getColor(context, R.color.pill_mint_fg)
    private val colAccent = ContextCompat.getColor(context, R.color.accent)
    private val colRingBg = ContextCompat.getColor(context, R.color.line)
    private val labelPull = context.getString(R.string.eams_pull_to_sync)
    private val labelRelease = context.getString(R.string.eams_release_to_sync)

    init {
        setWillNotDraw(false)
    }

    override fun onDetachedFromWindow() {
        driver.stop()
        offset.finish()
        super.onDetachedFromWindow()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!pullEnabled || onPullRefresh == null) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragging = false
                armed = false
                if (offset.running) driver.stop()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (dy > touchSlop && dy > abs(dx) * 1.45f && !canChildScrollUp()) {
                    dragging = true
                    downY = ev.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val raw = (event.y - downY).coerceAtLeast(0f)
                val pulled = Motion.rubberBand(raw, maxPullPx)
                val nowArmed = pulled >= triggerPx
                if (nowArmed != armed) {
                    armed = nowArmed
                    if (armed) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                offset.jumpTo(pulled)
                applyOffset()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val shouldTrigger = event.actionMasked == MotionEvent.ACTION_UP && armed
                dragging = false
                armed = false
                if (Motion.enabled()) {
                    offset.springTo(0f, SpringSpec.SNAPPY)
                    driver.start()
                } else {
                    offset.jumpTo(0f)
                    applyOffset()
                }
                if (shouldTrigger) onPullRefresh?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun applyOffset() {
        val y = offset.value
        for (i in 0 until childCount) {
            getChildAt(i).translationY = y
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val y = offset.value
        if (y > 2f * Rpx.density) {
            drawPullIndicator(canvas, y)
        }
        super.dispatchDraw(canvas)
    }

    private fun drawPullIndicator(canvas: Canvas, pullY: Float) {
        val progress = (pullY / triggerPx).coerceIn(0f, 1f)
        val label = if (armed) labelRelease else labelPull
        val textW = textPaint.measureText(label)
        val iconD = 14f * Rpx.density
        val padH = 12f * Rpx.density
        val gap = 7f * Rpx.density
        val pillW = padH * 2f + iconD + gap + textW
        val pillH = 30f * Rpx.density
        val cx = width / 2f
        val cy = min(pullY * 0.52f, maxPullPx * 0.52f)

        val alpha = ((pullY / (triggerPx * 0.55f)).coerceIn(0f, 1f) * 255).toInt()
        pillPaint.color = if (armed) colPillArmed else colPillNormal
        pillPaint.alpha = alpha
        pillRect.set(cx - pillW / 2f, cy - pillH / 2f, cx + pillW / 2f, cy + pillH / 2f)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillPaint)

        val iconCx = pillRect.left + padH + iconD / 2f
        val r = iconD / 2f - 1.5f * Rpx.density
        arcRect.set(iconCx - r, cy - r, iconCx + r, cy + r)
        ringPaint.color = colRingBg
        ringPaint.alpha = alpha
        canvas.drawOval(arcRect, ringPaint)
        ringPaint.color = colAccent
        ringPaint.alpha = alpha
        canvas.drawArc(arcRect, -90f, 360f * progress, false, ringPaint)

        textPaint.color = if (armed) colTextArmed else colTextNormal
        textPaint.alpha = alpha
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, pillRect.left + padH + iconD + gap, baseline, textPaint)
    }

    private fun canChildScrollUp(): Boolean = findScrollableUp(this)

    private fun findScrollableUp(view: View): Boolean {
        if (view.visibility != VISIBLE) return false
        if (view !== this && view.canScrollVertically(-1)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (findScrollableUp(view.getChildAt(i))) return true
            }
        }
        return false
    }
}
