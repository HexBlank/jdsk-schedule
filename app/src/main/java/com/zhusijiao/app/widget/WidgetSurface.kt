package com.zhusijiao.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.zhusijiao.app.R
import com.zhusijiao.app.data.Prefs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 桌面小部件公共高清矢量绘图工具：
 * 统一三种现代化底板（纯白圆底 / 半透磨砂玻璃 / 透明通透底）与 iOS 风格胶囊、微图标、高清字排。
 */
internal object WidgetSurface {

    const val MAX_PIXELS = 1_100_000f

    data class CanvasFrame(
        val bitmap: Bitmap,
        val canvas: Canvas,
        val width: Float,
        val height: Float,
        val dp: Float
    )

    data class Theme(
        val style: Prefs.WidgetSurfaceStyle,
        val primaryText: Int,
        val secondaryText: Int,
        val tertiaryText: Int,
        val accent: Int,
        val accentSoft: Int,
        val divider: Int,
        val mutedCardFill: Int,
        val cardAlpha: Int,
        val textShadow: Boolean
    )

    fun themeOf(context: Context, style: Prefs.WidgetSurfaceStyle): Theme {
        val accent = ContextCompat.getColor(context, R.color.accent)
        return when (style) {
            Prefs.WidgetSurfaceStyle.SOLID -> Theme(
                style = style,
                primaryText = ContextCompat.getColor(context, R.color.text_primary),
                secondaryText = ContextCompat.getColor(context, R.color.text_secondary),
                tertiaryText = ContextCompat.getColor(context, R.color.text_tertiary),
                accent = accent,
                accentSoft = ContextCompat.getColor(context, R.color.pill_mint_bg),
                divider = ContextCompat.getColor(context, R.color.divider),
                mutedCardFill = ContextCompat.getColor(context, R.color.surface_muted),
                cardAlpha = 255,
                textShadow = false
            )
            Prefs.WidgetSurfaceStyle.FROSTED -> Theme(
                style = style,
                primaryText = ContextCompat.getColor(context, R.color.text_primary),
                secondaryText = 0xFF47524E.toInt(),
                tertiaryText = 0xFF6E7A75.toInt(),
                accent = ContextCompat.getColor(context, R.color.accent_strong),
                accentSoft = 0xDCE3F2EC.toInt(),
                divider = 0x221D2421,
                mutedCardFill = 0xB8EEF2F0.toInt(),
                cardAlpha = 232,
                textShadow = false
            )
            Prefs.WidgetSurfaceStyle.TRANSPARENT -> Theme(
                style = style,
                primaryText = Color.WHITE,
                secondaryText = 0xEBFFFFFF.toInt(),
                tertiaryText = 0xCCFFFFFF.toInt(),
                accent = 0xFF8BE2C6.toInt(),
                accentSoft = 0x42000000,
                divider = 0x38FFFFFF,
                mutedCardFill = 0x45000000,
                cardAlpha = 228,
                textShadow = true
            )
        }
    }

    fun createFrame(
        context: Context,
        widthDp: Int,
        heightDp: Int,
        defaultWidthDp: Int,
        defaultHeightDp: Int
    ): CanvasFrame? {
        val density = context.resources.displayMetrics.density
        var scale = density
        var w = (if (widthDp > 0) widthDp else defaultWidthDp).coerceAtLeast(100) * density
        var h = (if (heightDp > 0) heightDp else defaultHeightDp).coerceAtLeast(90) * density
        if (w * h > MAX_PIXELS) {
            val shrink = sqrt(MAX_PIXELS / (w * h))
            w *= shrink
            h *= shrink
            scale *= shrink
        }
        val bitmap = try {
            Bitmap.createBitmap(w.roundToInt(), h.roundToInt(), Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        return CanvasFrame(bitmap, Canvas(bitmap), w, h, scale)
    }

    /** 绘制小部件外底板：纯白圆底、半透明磨砂玻璃（顶部柔和光感+玻璃高光边）、或完全透明。 */
    fun drawBackground(canvas: Canvas, width: Float, height: Float, dp: Float, style: Prefs.WidgetSurfaceStyle) {
        if (style == Prefs.WidgetSurfaceStyle.TRANSPARENT) return
        val radius = 22f * dp
        val rect = RectF(0f, 0f, width, height)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }

        when (style) {
            Prefs.WidgetSurfaceStyle.SOLID -> {
                fill.color = Color.WHITE
                canvas.drawRoundRect(rect, radius, radius, fill)
                stroke.strokeWidth = max(1f, 0.75f * dp)
                stroke.color = 0x101D2421
                val inset = stroke.strokeWidth / 2f
                canvas.drawRoundRect(RectF(inset, inset, width - inset, height - inset), radius, radius, stroke)
            }
            Prefs.WidgetSurfaceStyle.FROSTED -> {
                // 模拟 iOS 磨砂玻璃层次：柔和顶部微亮渐变 + 玻璃内亮边 + 极细外轮廓
                fill.shader = LinearGradient(
                    0f, 0f, 0f, height,
                    intArrayOf(0xE2FFFFFF.toInt(), 0xCCF4F7F6.toInt()),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(rect, radius, radius, fill)
                fill.shader = null

                stroke.strokeWidth = max(1f, 1.1f * dp)
                stroke.color = 0x99FFFFFF.toInt()
                val inner = stroke.strokeWidth
                canvas.drawRoundRect(RectF(inner, inner, width - inner, height - inner), radius - inner, radius - inner, stroke)

                stroke.strokeWidth = max(1f, 0.6f * dp)
                stroke.color = 0x1E1D2421
                val outer = stroke.strokeWidth / 2f
                canvas.drawRoundRect(RectF(outer, outer, width - outer, height - outer), radius, radius, stroke)
            }
            Prefs.WidgetSurfaceStyle.TRANSPARENT -> Unit
        }
    }

    fun applyTextShadow(paint: Paint, enabled: Boolean, dp: Float) {
        if (enabled) paint.setShadowLayer(3.5f * dp, 0f, 1.2f * dp, 0x7A000000)
        else paint.clearShadowLayer()
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    /** 绘制精致微胶囊并返回所占宽度。 */
    fun drawPill(
        canvas: Canvas,
        text: String,
        left: Float,
        centerY: Float,
        bgColor: Int,
        fgColor: Int,
        textSizePx: Float,
        padH: Float,
        padV: Float,
        bold: Boolean = true
    ): Float {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            color = fgColor
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.DEFAULT
        }
        val tw = tp.measureText(text)
        val fm = tp.fontMetrics
        val th = fm.descent - fm.ascent
        val w = tw + padH * 2f
        val h = th + padV * 2f
        val rect = RectF(left, centerY - h / 2f, left + w, centerY + h / 2f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        canvas.drawRoundRect(rect, h / 2f, h / 2f, bg)
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, left + padH, baseline, tp)
        return w
    }

    fun measurePillWidth(text: String, textSizePx: Float, padH: Float, bold: Boolean = true): Float {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.DEFAULT
        }
        return tp.measureText(text) + padH * 2f
    }

    /** 极简矢量时钟微图标。 */
    fun drawClockIcon(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int, dp: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 1.25f * dp)
            strokeCap = Paint.Cap.ROUND
            this.color = color
        }
        canvas.drawCircle(cx, cy, radius, p)
        canvas.drawLine(cx, cy - radius * 0.52f, cx, cy, p)
        canvas.drawLine(cx, cy, cx + radius * 0.42f, cy + radius * 0.2f, p)
    }

    /** 极简矢量定位微图标。 */
    fun drawPinIcon(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int, dp: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 1.25f * dp)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = color
        }
        val r = radius * 0.72f
        val topCy = cy - radius * 0.16f
        val path = Path().apply {
            addCircle(cx, topCy, r, Path.Direction.CW)
        }
        canvas.drawPath(path, p)
        canvas.drawLine(cx - r * 0.55f, topCy + r * 0.78f, cx, cy + radius * 0.95f, p)
        canvas.drawLine(cx + r * 0.55f, topCy + r * 0.78f, cx, cy + radius * 0.95f, p)
    }

    fun staticLayout(text: String, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    fun drawCenteredText(canvas: Canvas, text: String, cx: Float, cy: Float, paint: Paint) {
        val fm = paint.fontMetrics
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, paint)
    }

    fun drawEmptyCard(
        canvas: Canvas,
        width: Float,
        height: Float,
        dp: Float,
        theme: Theme,
        title: String,
        subtitle: String
    ) {
        val pad = 16f * dp
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 14f * dp
            color = theme.primaryText
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11.5f * dp
            color = theme.tertiaryText
            textAlign = Paint.Align.CENTER
        }
        applyTextShadow(titlePaint, theme.textShadow, dp)
        applyTextShadow(subPaint, theme.textShadow, dp)
        val cx = width / 2f
        val cy = height / 2f
        if (subtitle.isBlank()) {
            drawCenteredText(canvas, title, cx, cy, titlePaint)
        } else {
            drawCenteredText(canvas, title, cx, cy - 9f * dp, titlePaint)
            val truncated = TextUtils.ellipsize(subtitle, subPaint, width - pad * 2f, TextUtils.TruncateAt.END).toString()
            drawCenteredText(canvas, truncated, cx, cy + 10f * dp, subPaint)
        }
    }

    fun parseMinutes(hhmm: String): Int? {
        val parts = hhmm.split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return h * 60 + m
    }

    fun nowMinutes(nowMillis: Long): Int =
        java.util.Calendar.getInstance().apply { timeInMillis = nowMillis }
            .let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
}
