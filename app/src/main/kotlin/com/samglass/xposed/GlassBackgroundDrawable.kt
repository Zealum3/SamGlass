package com.samglass.xposed

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View

// Original AGSL refraction shader - inspired by the general "liquid glass"
// technique (edge-bending + chromatic split + rim highlight), not a copy of
// any specific library's shader source.
private const val AGSL_GLASS_SHADER = """
uniform shader content;
uniform float2 resolution;
uniform float cornerRadius;
uniform float refractionStrength;

float sdRoundRect(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 fragCoord) {
    float2 center = resolution * 0.5;
    float2 p = fragCoord - center;
    float2 halfSize = center;
    float r = cornerRadius;

    float d = sdRoundRect(p, halfSize, r);
    if (d > 0.0) {
        return half4(0.0);
    }

    float edgeBand = 18.0;
    float bend = smoothstep(0.0, -edgeBand, d) * refractionStrength;
    float2 normal = normalize(p + float2(0.0001, 0.0001));
    float2 distortedCoord = fragCoord + normal * bend;

    half4 base = content.eval(distortedCoord);

    float2 chromaOffset = normal * bend * 0.35;
    half rC = content.eval(distortedCoord + chromaOffset).r;
    half bC = content.eval(distortedCoord - chromaOffset).b;
    half4 glass = half4(rC, base.g, bC, 1.0);

    half4 tint = half4(1.0, 1.0, 1.0, 1.0);
    glass = mix(glass, tint, 0.12);

    float rim = 1.0 - smoothstep(0.0, 3.0, abs(d));
    glass = mix(glass, half4(1.0), rim * 0.5);

    return glass;
}
"""

/**
 * Real glass fill: captures whatever is behind this segment into a bitmap,
 * then runs it through an AGSL refraction shader. Falls back to a flat
 * translucent fill on API < 33 or if capture/shader setup fails for any
 * reason (never crashes the host app).
 *
 * @param hostView the SeslProjectionBGView segment this drawable paints.
 * @param floatingRoot the FloatingGroupLayout ancestor that must be hidden
 *   for an instant while we rasterize "what's behind" it.
 */
class GlassBackgroundDrawable(
    private val hostView: View,
    private val floatingRoot: View
) : Drawable() {

    private var cachedBitmap: Bitmap? = null
    private var cachedCanvas: Canvas? = null
    private val runtimeShader: RuntimeShader? =
        if (Build.VERSION.SDK_INT >= 33) RuntimeShader(AGSL_GLASS_SHADER) else null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return

        val shader = runtimeShader
        if (shader == null) {
            drawFallback(canvas, b)
            return
        }

        try {
            val bmp = ensureBitmap(w, h)
            captureBackdropInto(bmp, b)

            val bitmapShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setInputShader("content", bitmapShader)
            shader.setFloatUniform("resolution", w.toFloat(), h.toFloat())
            shader.setFloatUniform("cornerRadius", h / 2f)
            shader.setFloatUniform("refractionStrength", 10f)

            paint.shader = shader
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            canvas.restore()
        } catch (t: Throwable) {
            drawFallback(canvas, b)
        }
    }

    private fun ensureBitmap(w: Int, h: Int): Bitmap {
        val existing = cachedBitmap
        if (existing != null && existing.width == w && existing.height == h) return existing
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        cachedBitmap = bmp
        cachedCanvas = Canvas(bmp)
        return bmp
    }

    private fun captureBackdropInto(bmp: Bitmap, boundsInView: Rect) {
        val decor = hostView.rootView
        val hostLoc = IntArray(2)
        hostView.getLocationInWindow(hostLoc)
        val decorLoc = IntArray(2)
        decor.getLocationInWindow(decorLoc)

        val offsetX = hostLoc[0] - decorLoc[0]
        val offsetY = hostLoc[1] - decorLoc[1]

        val prevVisibility = floatingRoot.visibility
        floatingRoot.visibility = View.INVISIBLE
        try {
            val c = cachedCanvas ?: Canvas(bmp)
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            c.save()
            c.translate(-offsetX.toFloat(), -offsetY.toFloat())
            decor.draw(c)
            c.restore()
        } finally {
            floatingRoot.visibility = prevVisibility
        }
    }

    private fun drawFallback(canvas: Canvas, b: Rect) {
        val radius = b.height() / 2f
        paint.shader = null
        paint.color = 0x50FFFFFF
        canvas.drawRoundRect(
            RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat()),
            radius, radius, paint
        )
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
