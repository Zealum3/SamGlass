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
 * While held, Samsung's round knob swells and gets a layer of glass on top.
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
                    knobs.getOrPut(view) { Knob(view) }.before()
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
        private var copy: Drawable? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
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

        fun before() {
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
                    // A copy to draw bigger, while the original stays invisible.
                    copy = thumb.constantState?.newDrawable()?.mutate()
                    if (copy == null) return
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
                    copy = null
                }
            }
        }

        fun after(canvas: Canvas) {
            val view = ref.get() ?: return
            if (!lifted || !canvas.isHardwareAccelerated) return
            val own = copy ?: return
            val thumb = thumb(view) ?: return
            val p = press.value.coerceIn(0f, 1f)
            val bounds = thumb.bounds
            val radius = minOf(bounds.width(), bounds.height()) / 2f
            if (radius <= 0f) return
            val travel = (view.width - view.paddingLeft - view.paddingRight).coerceAtLeast(1)
            val v = x.velocity / travel / 10f
            val sx = scaleX.value / (1f - (v * 0.75f).coerceIn(-0.2f, 0.2f))
            val sy = scaleY.value * (1f - (v * 0.25f).coerceIn(-0.2f, 0.2f))
            val cy = view.height / 2f

            // Samsung's own knob, only bigger; the glass lies on top of it.
            val save = canvas.save()
            canvas.translate(x.value, cy)
            canvas.scale(sx, sy)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(1, 0, 0, 0)
            paint.setShadowLayer(3f * dp, 0f, 1.5f * dp, Color.argb((70 * p).toInt(), 0, 0, 0))
            canvas.drawCircle(0f, 0f, radius, paint)
            paint.clearShadowLayer()

            val inner = canvas.save()
            canvas.translate(-bounds.exactCenterX(), -bounds.exactCenterY())
            own.bounds = bounds
            own.state = view.drawableState
            own.level = thumb.level
            own.draw(canvas)
            canvas.restoreToCount(inner)

            paint.color = Color.WHITE
            paint.shader = LinearGradient(
                0f, -radius, 0f, radius,
                intArrayOf(Color.argb((95 * p).toInt(), 255, 255, 255), 0,
                    Color.argb((35 * p).toInt(), 255, 255, 255)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(0f, 0f, radius, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * dp / sx.coerceAtLeast(1f)
            paint.color = Color.argb((170 * p).toInt(), 255, 255, 255)
            canvas.drawCircle(0f, 0f, radius - paint.strokeWidth / 2f, paint)
            paint.style = Paint.Style.FILL
            canvas.restoreToCount(save)
        }
    }
}
