package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference

private const val SURFACE_COLOR = 0x33FFFFFF
private const val SURFACE_COLOR_NIGHT = 0x33000000
private const val FALLBACK_COLOR = 0xB3F2F2F2.toInt()
private const val FALLBACK_COLOR_NIGHT = 0xB3202020.toInt()

/**
 * Liquid glass background for one capsule segment.
 * API 33+: blur, saturation, refraction, highlight. API 31-32: no refraction and highlight.
 */
class GlassBackgroundDrawable(host: View, floatingRoot: View) : Drawable() {

    private val hostRef = WeakReference(host)
    private val dp = host.resources.displayMetrics.density
    private val night = host.resources.configuration.uiMode and 0x30 == 0x20
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glass: Any? =
        if (Build.VERSION.SDK_INT >= 31) {
            Glass(Backdrop.of(floatingRoot).also { it.register(this) })
        } else null
    private var failed = false

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val rect = RectF(bounds)
        val radius = minOf(rect.width(), rect.height()) / 2f
        var drawn = false
        if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated) {
            try {
                drawn = (glass as Glass).draw(canvas)
            } catch (t: Throwable) {
                if (!failed) XposedBridge.log("[SamGlass] glass draw failed: $t")
                failed = true
            }
        }
        paint.style = Paint.Style.FILL
        paint.color = when {
            drawn -> if (night) SURFACE_COLOR_NIGHT else SURFACE_COLOR
            else -> if (night) FALLBACK_COLOR_NIGHT else FALLBACK_COLOR
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    /** Draws the already rendered glass again, for the droplet that refracts the dock. */
    internal fun copyTo(canvas: Canvas): Boolean {
        if (Build.VERSION.SDK_INT < 31 || bounds.isEmpty) return false
        return (glass as Glass).copyTo(canvas)
    }

    /** Maps decor coordinates to the drawable's bounds. */
    internal fun backdropMatrix(): Matrix? {
        if (Build.VERSION.SDK_INT < 31) return null
        val host = hostRef.get()?.takeIf { it.isAttachedToWindow } ?: return null
        val decor = (glass as Glass).backdrop.decorView ?: return null
        val toGlobal = Matrix().also { host.transformMatrixToGlobal(it) }
        val inverse = Matrix()
        if (!toGlobal.invert(inverse)) return null
        return Matrix().apply {
            decor.transformMatrixToGlobal(this)
            postConcat(inverse)
        }
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, minOf(bounds.width(), bounds.height()) / 2f)
        outline.alpha = 1f
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    @RequiresApi(31)
    private inner class Glass(val backdrop: Backdrop) {
        private val effectNode = RenderNode("SamGlassEffect")
        private val clipNode = RenderNode("SamGlassClip")
        private val lens = if (Build.VERSION.SDK_INT >= 33) Lens() else null

        fun copyTo(canvas: Canvas): Boolean {
            if (!clipNode.hasDisplayList()) return false
            val save = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.drawRenderNode(clipNode)
            canvas.restoreToCount(save)
            val radius = minOf(bounds.width(), bounds.height()) / 2f
            paint.style = Paint.Style.FILL
            paint.color = if (night) SURFACE_COLOR_NIGHT else SURFACE_COLOR
            canvas.drawRoundRect(RectF(bounds), radius, radius, paint)
            paint.color = if (night) 0x1AFFFFFF else 0x14000000
            canvas.drawRoundRect(RectF(bounds), radius, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * dp
            paint.color = if (night) 0x8CFFFFFF.toInt() else 0x66000000
            canvas.drawRoundRect(RectF(bounds), radius, radius, paint)
            paint.style = Paint.Style.FILL
            return true
        }

        fun draw(canvas: Canvas): Boolean {
            val matrix = backdropMatrix() ?: return false
            val w = bounds.width()
            val h = bounds.height()
            val radius = minOf(w, h) / 2f
            matrix.postTranslate(-bounds.left.toFloat(), -bounds.top.toFloat())

            val saturation = ColorMatrix().apply { setSaturation(1.5f) }
            val color = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(saturation))
            val blur = 4f * dp
            var effect = RenderEffect.createBlurEffect(blur, blur, color, Shader.TileMode.CLAMP)
            val refractionHeight = minOf(12f * dp, radius)
            var padding = blur
            if (Build.VERSION.SDK_INT >= 33) {
                padding = (padding - refractionHeight).coerceAtLeast(0f)
            }
            val p = kotlin.math.ceil(padding).toInt()
            if (Build.VERSION.SDK_INT >= 33) {
                val refraction = lens!!.refraction(w, h, radius, p, refractionHeight, 24f * dp)
                effect = RenderEffect.createChainEffect(refraction, effect)
            }

            effectNode.setPosition(-p, -p, w + p, h + p)
            effectNode.setRenderEffect(effect)
            val content = effectNode.beginRecording()
            content.translate(p.toFloat(), p.toFloat())
            backdrop.draw(content, this@GlassBackgroundDrawable, matrix)
            effectNode.endRecording()

            clipNode.setPosition(0, 0, w, h)
            clipNode.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
            clipNode.setClipToOutline(true)
            val clipped = clipNode.beginRecording()
            clipped.drawRenderNode(effectNode)
            if (Build.VERSION.SDK_INT >= 33) lens!!.highlight(clipped, w, h, radius, dp)
            clipNode.endRecording()

            val save = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.drawRenderNode(clipNode)
            canvas.restoreToCount(save)
            return true
        }
    }

    @RequiresApi(33)
    private class Lens {
        private val refractionShader = RuntimeShader(RoundedRectRefractionShaderString)
        private val highlightShader = RuntimeShader(DefaultHighlightShaderString)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            blendMode = BlendMode.PLUS
        }

        fun refraction(
            w: Int, h: Int, radius: Float, padding: Int, height: Float, amount: Float
        ): RenderEffect = with(refractionShader) {
            setFloatUniform("size", w.toFloat(), h.toFloat())
            setFloatUniform("offset", -padding.toFloat(), -padding.toFloat())
            setFloatUniform("cornerRadii", radius, radius, radius, radius)
            setFloatUniform("refractionHeight", height)
            setFloatUniform("refractionAmount", -amount)
            setFloatUniform("depthEffect", 0f)
            RenderEffect.createRuntimeShaderEffect(this, "content")
        }

        fun highlight(canvas: Canvas, w: Int, h: Int, radius: Float, dp: Float) {
            highlightShader.setFloatUniform("size", w.toFloat(), h.toFloat())
            highlightShader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            highlightShader.setColorUniform("color", Color.WHITE)
            highlightShader.setFloatUniform("angle", (Math.PI / 4).toFloat())
            highlightShader.setFloatUniform("falloff", 1f)
            stroke.color = 0x80FFFFFF.toInt()
            stroke.shader = highlightShader
            stroke.strokeWidth = kotlin.math.ceil(0.5f * dp) * 2f
            stroke.maskFilter = BlurMaskFilter(0.25f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, stroke)
        }
    }
}
