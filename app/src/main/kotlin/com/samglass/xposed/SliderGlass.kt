package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.AbsSeekBar
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Sliders the Apple way: while held, the knob swells into a glass capsule over the track.
 * On sliders with a few steps it springs from mark to mark.
 */
@RequiresApi(33)
internal object SliderGlass {
    private const val SESL = "androidx.appcompat.widget.SeslAbsSeekBar"
    private val knobs = WeakHashMap<View, Knob>()
    private var failed = false

    fun hook(loader: ClassLoader?) {
        hookClass(AbsSeekBar::class.java)
        try {
            hookClass(XposedHelpers.findClass(SESL, loader))
        } catch (t: Throwable) {
            // This app has no One UI sliders.
        }
    }

    private fun hookClass(type: Class<*>) {
        XposedHelpers.findAndHookMethod(
            type, "onDraw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    val view = param.thisObject as? View ?: return@safely
                    knobs.getOrPut(view) { Knob(view) }.before(param.args[0] as Canvas)
                }

                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    knobs[param.thisObject as? View ?: return@safely]
                        ?.after(param.args[0] as Canvas)
                }
            }
        )
    }

    private inline fun safely(action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            if (!failed) XposedBridge.log("[SamGlass] slider failed: $t")
            failed = true
        }
    }

    private class Knob(view: View) {
        // The map value must not keep its key alive.
        private val ref = WeakReference(view)
        private val dp = view.resources.displayMetrics.density
        private var x = Spring(1f, 1000f)
        private var stepped = false
        private val press = Spring(1f, 1000f)
        private val scaleX = Spring(0.6f, 250f, 1f)
        private val scaleY = Spring(0.7f, 250f, 1f)
        private var placed = false
        private var lifted = false
        private var thumbAlpha = 255
        private var cut = 0
        private val hole = Path()
        private val shape = Path()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val lens = RenderNode("SamGlassSlider")
        private val shader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
        private val ticker = Ticker { dt ->
            x.step(dt)
            press.step(dt)
            scaleX.step(dt)
            scaleY.step(dt)
            ref.get()?.invalidate()
            !(x.settled && press.settled && scaleX.settled && scaleY.settled)
        }

        private fun number(view: View, name: String, fallback: Int): Int =
            runCatching { XposedHelpers.callMethod(view, name) as Int }.getOrDefault(fallback)

        private fun thumb(view: View): Drawable? =
            if (view is AbsSeekBar) view.thumb
            else XposedHelpers.getObjectField(view, "mThumb") as? Drawable

        fun before(canvas: Canvas) {
            cut = 0
            val view = ref.get() ?: return
            if (view.height > view.width || view.width == 0) return // vertical sliders
            val min = number(view, "getMin", 0)
            val max = number(view, "getMax", 100)
            if (max <= min) return
            val fraction = (number(view, "getProgress", min) - min).toFloat() / (max - min)
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val travel = view.width - view.paddingLeft - view.paddingRight
            val target = view.paddingLeft + travel * (if (rtl) 1f - fraction else fraction)

            val few = max - min <= 30
            if (few != stepped) {
                stepped = few
                // Few steps: underdamped, so the knob snaps to a mark with a little bounce.
                x = if (few) Spring(0.55f, 450f) else Spring(1f, 1000f)
                placed = false
            }
            if (!placed || (!view.isPressed && !lifted)) {
                x.snap(target)
                placed = true
            } else if (x.target != target) {
                x.target = target
                ticker.start()
            }
            val held = view.isPressed
            if (held != (press.target == 1f)) {
                press.target = if (held) 1f else 0f
                scaleX.target = if (held) 1.5f else 1f
                scaleY.target = if (held) 1.5f else 1f
                ticker.start()
            }

            val active = held || press.value > 0.02f || abs(scaleX.value - 1f) > 0.02f ||
                !x.settled
            val thumb = thumb(view) ?: return
            if (active != lifted) {
                lifted = active
                if (active) {
                    thumbAlpha = thumb.alpha
                    thumb.alpha = 0
                    var parent = view.parent
                    repeat(5) {
                        val group = parent as? ViewGroup ?: return@repeat
                        group.clipChildren = false
                        group.clipToPadding = false
                        parent = group.parent
                    }
                } else {
                    thumb.alpha = thumbAlpha
                    hole.rewind()
                }
            }
            if (lifted && canvas.isHardwareAccelerated && !hole.isEmpty) {
                cut = canvas.save()
                canvas.clipOutPath(hole)
            }
        }

        fun after(canvas: Canvas) {
            val view = ref.get() ?: return
            if (cut != 0) canvas.restoreToCount(cut)
            cut = 0
            if (!lifted || !canvas.isHardwareAccelerated) return
            val p = press.value.coerceIn(0f, 1f)
            val travel = (view.width - view.paddingLeft - view.paddingRight).coerceAtLeast(1)
            val v = x.velocity / travel / 10f
            val w = (34f * dp * scaleX.value / (1f - (v * 0.75f).coerceIn(-0.2f, 0.2f))).toInt()
            val h = (22f * dp * scaleY.value * (1f - (v * 0.25f).coerceIn(-0.2f, 0.2f))).toInt()
            if (w < 2 || h < 2) return
            val cy = view.height / 2f
            val left = (x.value - w / 2f).toInt()
            val top = (cy - h / 2f).toInt()
            val radius = minOf(w, h) / 2f

            shader.setFloatUniform("size", w.toFloat(), h.toFloat())
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("refractionHeight", (10f * dp * p).coerceAtLeast(0.01f))
            shader.setFloatUniform("refractionAmount", -14f * dp * p)
            shader.setFloatUniform("depthEffect", 0f)
            shader.setFloatUniform("chromaticAberration", 1f)
            lens.setPosition(left, top, left + w, top + h)
            lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
            lens.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
            lens.setClipToOutline(true)

            // The track as the glass sees it: grey, blue up to the knob.
            val night = view.resources.configuration.uiMode and 0x30 == 0x20
            val content = lens.beginRecording()
            content.translate(-left.toFloat(), -top.toFloat())
            val track = 6f * dp * (1f + p)
            val start = view.paddingLeft.toFloat()
            val end = (view.width - view.paddingRight).toFloat()
            paint.style = Paint.Style.FILL
            paint.color = if (night) 0xFF5A5A5F.toInt() else 0xFFCACACF.toInt()
            content.drawRoundRect(start, cy - track / 2, end, cy + track / 2, track, track, paint)
            paint.color = if (night) 0xFF3D82F7.toInt() else 0xFF387AFF.toInt()
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            content.drawRoundRect(
                if (rtl) x.value else start, cy - track / 2,
                if (rtl) end else x.value, cy + track / 2, track, track, paint
            )
            lens.endRecording()
            canvas.drawRenderNode(lens)

            val l = left.toFloat()
            val t = top.toFloat()
            hole.rewind()
            hole.addRoundRect(l, t, l + w, t + h, radius, radius, Path.Direction.CW)
            // Blue like the knob at rest, clear glass while held.
            paint.color = Color.argb((255 * (1f - p)).toInt(), 0x38, 0x7A, 0xFF)
            canvas.drawRoundRect(l, t, l + w, t + h, radius, radius, paint)
            shape.rewind()
            shape.addRoundRect(l, t, l + w, t + h, radius, radius, Path.Direction.CW)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * dp
            paint.color = Color.argb((160 * p).toInt(), 255, 255, 255)
            canvas.drawPath(shape, paint)
            paint.style = Paint.Style.FILL
        }
    }
}
