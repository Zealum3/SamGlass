package com.samglass.xposed

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * Stand-in "glass" fill for the SeslProjectionBGView capsule.
 *
 * This does NOT yet sample the content behind the capsule - it only proves
 * that the hook finds the right view and can replace its background safely.
 * Real refraction (step 2) needs a RenderNode snapshot of whatever is behind
 * this view, fed into an AGSL RuntimeShader - see NEXT_STEPS.md.
 */
class GlassBackgroundDrawable(private val hostView: View) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val rect = RectF()

    private fun isNightMode(): Boolean {
        val mode = hostView.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun dp(value: Float): Float = value * hostView.resources.displayMetrics.density

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        val radius = rect.height() / 2f

        val night = isNightMode()
        val fillAlpha = if (night) 70 else 110
        val baseColor = if (night) 0xFFFFFFFF.toInt() else 0xFFFFFFFF.toInt()

        fillPaint.color = baseColor
        fillPaint.alpha = fillAlpha
        fillPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            withAlpha(baseColor, (fillAlpha * 1.3f).toInt().coerceAtMost(255)),
            withAlpha(baseColor, (fillAlpha * 0.6f).toInt()),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        strokePaint.shader = null
        strokePaint.color = withAlpha(0xFFFFFFFF.toInt(), if (night) 40 else 90)
        canvas.drawRoundRect(
            RectF(rect.left + 0.5f, rect.top + 0.5f, rect.right - 0.5f, rect.bottom - 0.5f),
            radius, radius, strokePaint
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
