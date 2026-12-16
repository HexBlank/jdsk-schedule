package com.zhusijiao.app.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.zhusijiao.app.R
import com.zhusijiao.app.data.Prefs
import com.zhusijiao.app.util.Rpx
import com.zhusijiao.app.widget.ScheduleWidgets

/**
 * 桌面小部件底板样式选择面板：
 * 横排三张可视化桌面壁纸微缩预览卡（纯白圆底 / 半透磨砂 / 透明底），
 * 点击立即落盘并实时刷新桌面所有小部件。
 */
class WidgetStyleSheet(
    context: Context,
    private val onChanged: (Prefs.WidgetSurfaceStyle) -> Unit = {}
) : SheetDialog(context) {

    private data class Option(
        val style: Prefs.WidgetSurfaceStyle,
        val labelRes: Int
    )

    private val options = listOf(
        Option(Prefs.WidgetSurfaceStyle.SOLID, R.string.widget_style_solid),
        Option(Prefs.WidgetSurfaceStyle.FROSTED, R.string.widget_style_frosted),
        Option(Prefs.WidgetSurfaceStyle.TRANSPARENT, R.string.widget_style_transparent)
    )

    private val cards = mutableMapOf<Prefs.WidgetSurfaceStyle, CardViews>()
    private var selected: Prefs.WidgetSurfaceStyle = Prefs.widgetSurfaceStyle

    private data class CardViews(
        val container: LinearLayout,
        val checkBadge: ImageView,
        val label: TextView
    )

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet)
            setPadding(Rpx.dp(18f), Rpx.dp(8f), Rpx.dp(18f), Rpx.dp(22f))
        }

        // 把手
        root.addView(View(context).apply {
            setBackgroundResource(R.drawable.bg_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(Rpx.dp(38f), Rpx.dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Rpx.dp(14f)
            }
        })

        // 标题
        root.addView(TextView(context).apply {
            text = context.getString(R.string.widget_style_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = Rpx.dp(16f) }
        })

        // 三联可视化预览卡片行
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        options.forEachIndexed { idx, opt ->
            val card = buildStyleCard(context, opt)
            row.addView(card.container, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) marginStart = Rpx.dp(10f)
            })
            cards[opt.style] = card
        }

        root.addView(row)
        refreshSelection(animate = false)
        setContentView(root)
        setCanceledOnTouchOutside(true)
    }

    private fun buildStyleCard(context: Context, opt: Option): CardViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Rpx.dp(6f), Rpx.dp(6f), Rpx.dp(6f), Rpx.dp(10f))
            isClickable = true
            isFocusable = true
            clipToOutline = true
        }

        val previewFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Rpx.dp(122f)
            )
        }

        previewFrame.addView(WidgetStylePreviewView(context, opt.style), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val checkBadge = ImageView(context).apply {
            setImageResource(R.drawable.ic_menu_check)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.accent))
            }
            val p = Rpx.dp(4f)
            setPadding(p, p, p, p)
            isVisible = false
            layoutParams = FrameLayout.LayoutParams(Rpx.dp(20f), Rpx.dp(20f), Gravity.TOP or Gravity.END).apply {
                topMargin = Rpx.dp(6f)
                marginEnd = Rpx.dp(6f)
            }
        }
        previewFrame.addView(checkBadge)

        val label = TextView(context).apply {
            text = context.getString(opt.labelRes)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Rpx.dp(9f) }
        }

        container.addView(previewFrame)
        container.addView(label)
        container.setOnClickListener {
            if (selected == opt.style) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selected = opt.style
            Prefs.widgetSurfaceStyle = opt.style
            refreshSelection(animate = true)
            ScheduleWidgets.requestUpdate()
            onChanged(opt.style)
        }

        return CardViews(container, checkBadge, label)
    }

    private fun refreshSelection(animate: Boolean) {
        val ctx = context
        val accent = ContextCompat.getColor(ctx, R.color.accent)
        val mintBg = ContextCompat.getColor(ctx, R.color.pill_mint_bg)
        val mintFg = ContextCompat.getColor(ctx, R.color.pill_mint_fg)
        val mutedBg = ContextCompat.getColor(ctx, R.color.surface_muted)
        val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)

        cards.forEach { (style, views) ->
            val active = style == selected
            views.container.background = GradientDrawable().apply {
                cornerRadius = Rpx.dp(16f).toFloat()
                setColor(if (active) mintBg else mutedBg)
                if (active) setStroke(Rpx.dp(1.8f), accent)
            }
            views.label.setTextColor(if (active) mintFg else textPrimary)
            views.label.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            views.checkBadge.isVisible = active

            if (animate && active && Motion.enabled()) {
                views.container.animate().cancel()
                views.container.scaleX = 0.96f
                views.container.scaleY = 0.96f
                views.container.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(220L)
                    .setInterpolator(Motion.EASE_OUT)
                    .start()
            }
        }
    }

    /**
     * 自绘微缩桌面小部件预览画布：
     * 在柔和现代风桌面壁纸之上，真实还原「纯白圆底 / 半透磨砂 / 透明底」三种小部件质感。
     */
    private class WidgetStylePreviewView(
        context: Context,
        private val style: Prefs.WidgetSurfaceStyle
    ) : View(context) {

        private val clipPath = Path()
        private val rect = RectF()
        private val widgetRect = RectF()
        private val cardRect = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dp = resources.displayMetrics.density
            val outerRadius = 12f * dp

            clipPath.reset()
            rect.set(0f, 0f, w, h)
            clipPath.addRoundRect(rect, outerRadius, outerRadius, Path.Direction.CW)

            val saved = canvas.save()
            canvas.clipPath(clipPath)

            // 1. 现代感桌面壁纸（深浅湖青到柔暮紫渐变 + 光斑，突出磨砂与透明的通透感）
            paint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(0xFF285C54.toInt(), 0xFF3E7D78.toInt(), 0xFF56799E.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect, paint)

            // 柔光散景光斑，让磨砂与透明材质一眼可辨
            paint.shader = RadialGradient(
                w * 0.22f, h * 0.2f, w * 0.65f,
                intArrayOf(0x66B7F0DC, 0x00B7F0DC),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(w * 0.22f, h * 0.2f, w * 0.65f, paint)

            paint.shader = RadialGradient(
                w * 0.85f, h * 0.82f, w * 0.62f,
                intArrayOf(0x55F3D7B6, 0x00F3D7B6),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(w * 0.85f, h * 0.82f, w * 0.62f, paint)
            paint.shader = null

            // 2. 微缩小部件主体容器
            val insetH = 9f * dp
            val insetV = 12f * dp
            widgetRect.set(insetH, insetV, w - insetH, h - insetV)
            val widgetRadius = 13f * dp

            when (style) {
                Prefs.WidgetSurfaceStyle.SOLID -> {
                    paint.color = Color.WHITE
                    canvas.drawRoundRect(widgetRect, widgetRadius, widgetRadius, paint)
                    strokePaint.strokeWidth = 0.7f * dp
                    strokePaint.color = 0x121D2421
                    canvas.drawRoundRect(widgetRect, widgetRadius, widgetRadius, strokePaint)
                }
                Prefs.WidgetSurfaceStyle.FROSTED -> {
                    paint.shader = LinearGradient(
                        widgetRect.left, widgetRect.top, widgetRect.left, widgetRect.bottom,
                        intArrayOf(0xDCFFFFFF.toInt(), 0xB8EEF5F3.toInt()),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRoundRect(widgetRect, widgetRadius, widgetRadius, paint)
                    paint.shader = null
                    strokePaint.strokeWidth = 1f * dp
                    strokePaint.color = 0xAAFFFFFF.toInt()
                    canvas.drawRoundRect(widgetRect, widgetRadius, widgetRadius, strokePaint)
                }
                Prefs.WidgetSurfaceStyle.TRANSPARENT -> {
                    // 完全无底板，仅靠前景清晰度与课程微卡独立承载
                }
            }

            // 3. 微缩小部件内部内容（顶行日期+胶囊 + 底部柔色课程卡+左侧色条+进度条）
            val pad = 8f * dp
            val innerL = widgetRect.left + pad
            val innerR = widgetRect.right - pad
            val innerT = widgetRect.top + pad
            val innerB = widgetRect.bottom - pad
            val innerW = (innerR - innerL).coerceAtLeast(10f)

            val transparent = style == Prefs.WidgetSurfaceStyle.TRANSPARENT
            val frosted = style == Prefs.WidgetSurfaceStyle.FROSTED

            // 顶部左侧日期条
            paint.color = if (transparent) 0xF2FFFFFF.toInt() else 0xFF2B3430.toInt()
            if (transparent) paint.setShadowLayer(2f * dp, 0f, 0.8f * dp, 0x66000000)
            canvas.drawRoundRect(
                RectF(innerL, innerT + 2f * dp, innerL + innerW * 0.42f, innerT + 6.5f * dp),
                3f * dp, 3f * dp, paint
            )
            paint.clearShadowLayer()

            // 顶部右侧状态小胶囊
            paint.color = when {
                transparent -> 0x52000000
                frosted -> 0xCCE2F3EC.toInt()
                else -> 0xFFE6F4EE.toInt()
            }
            val pillW = innerW * 0.34f
            canvas.drawRoundRect(
                RectF(innerR - pillW, innerT, innerR, innerT + 9.5f * dp),
                5f * dp, 5f * dp, paint
            )
            paint.color = if (transparent) 0xFF9CEAD0.toInt() else 0xFF2E7D63.toInt()
            canvas.drawRoundRect(
                RectF(innerR - pillW + 4f * dp, innerT + 3.2f * dp, innerR - 4f * dp, innerT + 6.3f * dp),
                2f * dp, 2f * dp, paint
            )

            // 内部课程柔色焦点卡
            val cardTop = innerT + 16f * dp
            cardRect.set(innerL, cardTop, innerR, innerB)
            val cardRadius = 8.5f * dp
            paint.color = when {
                transparent -> 0xE2E6F4EE.toInt()
                frosted -> 0xDAE6F4EE.toInt()
                else -> 0xFFEAF5F0.toInt()
            }
            canvas.drawRoundRect(cardRect, cardRadius, cardRadius, paint)
            if (transparent) {
                strokePaint.strokeWidth = 0.7f * dp
                strokePaint.color = 0x80FFFFFF.toInt()
                canvas.drawRoundRect(cardRect, cardRadius, cardRadius, strokePaint)
            }

            // 模拟课程名 + 地点行 + 底部进度条（纯净柔色表面，无左侧装饰竖条）
            val txtL = cardRect.left + 7f * dp
            val barT = cardRect.top + 8f * dp
            val barB = cardRect.bottom - 8f * dp
            val txtW = (cardRect.right - txtL - 7f * dp).coerceAtLeast(8f)
            paint.color = 0xFF1F2B26.toInt()
            canvas.drawRoundRect(
                RectF(txtL, barT + 1f * dp, txtL + txtW * 0.82f, barT + 6f * dp),
                2.5f * dp, 2.5f * dp, paint
            )
            paint.color = 0x802E7D63.toInt()
            canvas.drawRoundRect(
                RectF(txtL, barT + 11f * dp, txtL + txtW * 0.56f, barT + 14.5f * dp),
                2f * dp, 2f * dp, paint
            )
            // 底部微型课程进度条
            val progY = (barB - 3f * dp).coerceAtLeast(barT + 19f * dp)
            if (progY + 2.4f * dp <= cardRect.bottom - 4f * dp) {
                paint.color = 0x262E7D63
                canvas.drawRoundRect(RectF(txtL, progY, txtL + txtW, progY + 2.4f * dp), 1.5f * dp, 1.5f * dp, paint)
                paint.color = 0xFF2E7D63.toInt()
                canvas.drawRoundRect(
                    RectF(txtL, progY, txtL + txtW * 0.58f, progY + 2.4f * dp),
                    1.5f * dp, 1.5f * dp, paint
                )
            }

            canvas.restoreToCount(saved)
        }
    }
}
