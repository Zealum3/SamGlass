package com.samglass.xposed

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import de.robv.android.xposed.XposedBridge

// ---------------------------------------------------------------------------
// Refraction math ported from Kyant0/AndroidLiquidGlass (Apache License 2.0):
//   https://github.com/Kyant0/AndroidLiquidGlass
//   backdrop/src/commonMain/kotlin/com/kyant/backdrop/internal/Shaders.kt
// Original copyright 2025 Kyant. AGSL has no #include, so the SDF helper
// functions are inlined into one string here; combined with our own
// manually-captured-bitmap backdrop (BackdropCache) instead of the
// library's Compose GraphicsLayer-based backdrop, since this project hooks
// plain Android Views, not Compose. An edge-highlight rim (not present in
// the original snippet) was added on top, mixed in using the same signed
// distance field the refraction already computes.
// ---------------------------------------------------------------------------
private const val GLASS_SHADER = """
uniform shader content;

uniform float2 size;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float edgeHighlightWidth;
uniform float edgeHighlightIntensity;

float radiusAt(float2 centeredCoord, float4 radii) {
    if (centeredCoord.x >= 0.0) {
        if (centeredCoord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (centeredCoord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    float rim = (1.0 - smoothstep(0.0, edgeHighlightWidth, abs(sd))) * edgeHighlightIntensity;

    if (-sd >= refractionHeight) {
        half4 flat = content.eval(coord);
        return mix(flat, half4(1.0, 1.0, 1.0, 1.0), rim);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    half4 refracted = content.eval(refractedCoord);
    return mix(refracted, half4(1.0, 1.0, 1.0, 1.0), rim);
}
"""

/**
 * @param hostView the SeslProjectionBGView segment this drawable paints.
 * @param floatingRoot the FloatingGroupLayout ancestor whose shared backdrop
 *   capture (see BackdropCache) this segment samples from.
 */
class GlassBackgroundDrawable(
    private val hostView: View,
    private val floatingRoot: View
) : Drawable() {

    private val runtimeShader: RuntimeShader? =
        if (Build.VERSION.SDK_INT >= 33) RuntimeShader(GLASS_SHADER) else null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var loggedFailureOnce = false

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
            val triple = BackdropCache.bitmapFor(floatingRoot)
            if (triple == null) {
                drawFallback(canvas, b)
                return
            }
            val (sharedBmp, rootOffset, captureScale) = triple

            val hostLoc = IntArray(2)
            hostView.getLocationInWindow(hostLoc)
            val dxFull = hostLoc[0] - rootOffset[0]
            val dyFull = hostLoc[1] - rootOffset[1]

            val dx = (dxFull * captureScale).toInt()
                .coerceIn(0, (sharedBmp.width - 1).coerceAtLeast(0))
            val dy = (dyFull * captureScale).toInt()
                .coerceIn(0, (sharedBmp.height - 1).coerceAtLeast(0))
            val cropW = (w * captureScale).toInt()
                .coerceAtMost(sharedBmp.width - dx).coerceAtLeast(1)
            val cropH = (h * captureScale).toInt()
                .coerceAtMost(sharedBmp.height - dy).coerceAtLeast(1)

            val crop = Bitmap.createBitmap(sharedBmp, dx, dy, cropW, cropH)
            val bitmapShader = BitmapShader(crop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            // crop is at captureScale resolution; stretch it back up so the
            // shader can keep working in full-resolution segment coordinates.
            bitmapShader.setLocalMatrix(
                Matrix().apply { setScale(1f / captureScale, 1f / captureScale) }
            )
            shader.setInputShader("content", bitmapShader)
            shader.setFloatUniform("size", w.toFloat(), h.toFloat())
            val radius = h / 2f
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("refractionHeight", (h / 2.2f).coerceAtMost(16f))
            shader.setFloatUniform("refractionAmount", 14f)
            shader.setFloatUniform("depthEffect", 0.15f)
            shader.setFloatUniform("edgeHighlightWidth", 2.5f)
            shader.setFloatUniform("edgeHighlightIntensity", 0.4f)

            paint.shader = shader
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            canvas.restore()
        } catch (t: Throwable) {
            if (!loggedFailureOnce) {
                loggedFailureOnce = true
                XposedBridge.log("[SamGlass] glass draw failed, falling back: $t")
            }
            drawFallback(canvas, b)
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
