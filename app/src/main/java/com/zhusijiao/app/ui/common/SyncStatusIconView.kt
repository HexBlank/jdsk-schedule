package com.zhusijiao.app.ui.common

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import kotlin.math.min
import kotlin.math.sin

/**
 * 精致的状态微动效图标：
 * - LOADING：动态伸缩扫角旋转环（灵动顺滑）
 * - SUCCESS：绿底弹入 + 手绘描边对勾动画
 * - WARN / ERROR：柔和语义圆 + 感叹号弹入
 * - IDLE：柔和实心圆点
 */
open class SyncStatusIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class State { IDLE, LOADING, SUCCESS, WARN, ERROR }

    var state: State = State.IDLE
        set(value) {
            val changed = field != value
            field = value
            if (!changed && value != State.LOADING) return
            when (value) {
                State.LOADING -> startSpin()
                State.SUCCESS, State.WARN, State.ERROR -> startReveal()
                State.IDLE -> {
                    stopAll()
                    invalidate()
                }
            }
        }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arcRect = RectF()
    private val fullPath = Path()
    private val drawnPath = Path()
    private val measure = PathMeasure()

    private var spinAnimator: ValueAnimator? = null
    private var revealAnimator: ValueAnimator? = null
    private var spinProgress = 0f
    private var revealProgress = 1f

    private val colAccent = ContextCompat.getColor(context, R.color.accent)
    private val colSuccess = ContextCompat.getColor(context, R.color.toast_success)
    private val colWarn = ContextCompat.getColor(context, R.color.warn)
    private val colError = ContextCompat.getColor(context, R.color.danger)
    private val colIdle = ContextCompat.getColor(context, R.color.sync_dot_idle)

    private fun startSpin() {
        revealAnimator?.cancel()
        revealAnimator = null
        if (spinAnimator?.isRunning == true) return
        if (!Motion.enabled()) {
            spinProgress = 0.25f
            invalidate()
            return
        }
        spinAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1150L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startReveal() {
        spinAnimator?.cancel()
        spinAnimator = null
        revealAnimator?.cancel()
        if (!Motion.enabled() || !isAttachedToWindow) {
            revealProgress = 1f
            invalidate()
            return
        }
        revealProgress = 0f
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            interpolator = Motion.EASE_OUT
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAll() {
        spinAnimator?.cancel()
        spinAnimator = null
        revealAnimator?.cancel()
        revealAnimator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (state == State.LOADING) startSpin()
    }

    override fun onDetachedFromWindow() {
        stopAll()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(w, h) / 2f
        if (r <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val u = r / 10f

        when (state) {
            State.IDLE -> {
                fillPaint.color = colIdle
                canvas.drawCircle(cx, cy, u * 4.5f, fillPaint)
            }
            State.LOADING -> {
                val sw = u * 2.1f
                strokePaint.strokeWidth = sw
                arcRect.set(cx - r + sw, cy - r + sw, cx + r - sw, cy + r - sw)
                strokePaint.color = (colAccent and 0x00FFFFFF) or 0x26000000
                canvas.drawOval(arcRect, strokePaint)
                val sweep = 68f + 135f * sin(spinProgress * Math.PI).toFloat().coerceAtLeast(0f)
                val startAngle = spinProgress * 720f - 90f
                strokePaint.color = colAccent
                canvas.drawArc(arcRect, startAngle, sweep, false, strokePaint)
            }
            State.SUCCESS -> {
                val bgScale = (0.72f + 0.28f * min(1f, revealProgress * 1.6f))
                fillPaint.color = colSuccess
                canvas.drawCircle(cx, cy, r * bgScale, fillPaint)
                val checkT = ((revealProgress - 0.18f) / 0.82f).coerceIn(0f, 1f)
                if (checkT > 0f) {
                    fullPath.reset()
                    fullPath.moveTo(cx - u * 3.8f, cy + u * 0.2f)
                    fullPath.lineTo(cx - u * 1.0f, cy + u * 3.0f)
                    fullPath.lineTo(cx + u * 4.1f, cy - u * 2.6f)
                    measure.setPath(fullPath, false)
                    drawnPath.reset()
                    measure.getSegment(0f, measure.length * checkT, drawnPath, true)
                    strokePaint.color = android.graphics.Color.WHITE
                    strokePaint.strokeWidth = u * 2.0f
                    canvas.drawPath(drawnPath, strokePaint)
                }
            }
            State.WARN, State.ERROR -> {
                val bgScale = (0.75f + 0.25f * revealProgress)
                fillPaint.color = if (state == State.WARN) colWarn else colError
                canvas.drawCircle(cx, cy, r * bgScale, fillPaint)
                strokePaint.color = android.graphics.Color.WHITE
                strokePaint.strokeWidth = u * 2.0f
                canvas.drawLine(cx, cy - u * 4.0f, cx, cy + u * 1.0f, strokePaint)
                fillPaint.color = android.graphics.Color.WHITE
                canvas.drawCircle(cx, cy + u * 4.1f, u * 1.15f, fillPaint)
            }
        }
    }
}
