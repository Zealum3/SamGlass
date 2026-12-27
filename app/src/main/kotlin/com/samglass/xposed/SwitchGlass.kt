package com.samglass.xposed

import android.app.Activity
import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.CompoundButton
import android.os.SystemClock
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.hypot

/**
 * One UI switches keep their look at rest. While pressed or toggling, the knob turns into a
 * glass drop that jumps to the other side and turns solid again when it lands
 * (the motion of LiquidToggle).
 */
@RequiresApi(33)
internal object SwitchGlass {
    private const val SWITCH = "androidx.appcompat.widget.SwitchCompat"
    private val knobs = WeakHashMap<CompoundButton, Knob>()

    // A change right after a tap was made by the user; others (list binding) are not animated.
    private var tapTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var failed = false

    fun hook(loader: ClassLoader?) {
        val switch = try {
            XposedHelpers.findClass(SWITCH, loader)
        } catch (t: Throwable) {
            return
        }
        XposedHelpers.findAndHookMethod(
            Activity::class.java, "dispatchTouchEvent", MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    val event = param.args[0] as MotionEvent
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        downX = event.rawX
                        downY = event.rawY
                    } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                        hypot(event.rawX - downX, event.rawY - downY) <=
                        ViewConfiguration.get(activity).scaledTouchSlop
                    ) {
                        tapTime = SystemClock.uptimeMillis()
                    }
                }
            }
        )
        XposedHelpers.findAndHookMethod(
            switch, "draw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    knob(param)?.prepare()
                }

                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    knob(param)?.draw(param.args[0] as Canvas)
                }
            }
        )
        XposedBridge.log("[SamGlass] glass switches on")
    }

    private fun knob(param: XC_MethodHook.MethodHookParam): Knob? {
        val view = param.thisObject as? CompoundButton ?: return null
        return knobs.getOrPut(view) { Knob(view) }
    }

    private inline fun safely(action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            if (!failed) XposedBridge.log("[SamGlass] switch failed: $t")
            failed = true
        }
    }

    private class Knob(view: CompoundButton) {
        // The map value must not keep its key alive.
        private val ref = java.lang.ref.WeakReference(view)
        private val dp = view.resources.displayMetrics.density
        private var checked = view.isChecked
        private var pressed = false
        private var lifted = false
        private var thumbAlpha = 255
        private val drag: DampedDrag =
            DampedDrag(position(view.isChecked), 0f..1f, 1.5f) { ref.get()?.invalidate() }
        private val lens = RenderNode("SamGlassKnob")
        private val shader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        private fun position(on: Boolean) = if (on) 1f else 0f

        private val active
            get() = pressed || drag.pressProgress > 0.02f ||
                abs(drag.value - drag.target) > 0.02f || abs(drag.scaleX - 1f) > 0.02f

        /** Runs before the switch draws: follow its state and hide the solid knob. */
        fun prepare() {
            val view = ref.get() ?: return
            if (view.isChecked != checked) {
                checked = view.isChecked
                val tapped = SystemClock.uptimeMillis() - tapTime < 700 && view.isShown
                if (tapped) drag.animateTo(position(checked)) else drag.snap(position(checked))
            }
            if (view.isPressed != pressed) {
                pressed = view.isPressed
                if (pressed) drag.press() else drag.release()
            }
            val thumb = XposedHelpers.getObjectField(view, "mThumbDrawable") as? Drawable ?: return
            if (active != lifted) {
                lifted = active
                if (lifted) {
                    thumbAlpha = thumb.alpha
                    thumb.alpha = 0
                    (view.parent as? ViewGroup)?.clipChildren = false
                } else {
                    thumb.alpha = thumbAlpha
                }
            }
        }

        fun draw(canvas: Canvas) {
            val view = ref.get() ?: return
            if (!lifted || !canvas.isHardwareAccelerated) return
            val track = XposedHelpers.getObjectField(view, "mTrackDrawable") as? Drawable ?: return
            val thumb = XposedHelpers.getObjectField(view, "mThumbDrawable") as? Drawable ?: return
            val area = track.bounds
            if (area.isEmpty) return

            val rtl = view.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val t = if (rtl) 1f - drag.value else drag.value
            val rest = minOf(thumb.bounds.height(), area.height()).toFloat()
                .takeIf { it > 0f } ?: area.height().toFloat()
            val start = area.left + area.height() / 2f
            val end = area.right - area.height() / 2f
            val x = start + (end - start) * t
            val v = drag.velocity / 50f
            val w = (rest * drag.scaleX / (1f - (v * 0.75f).coerceIn(-0.2f, 0.2f))).toInt()
            val h = (rest * drag.scaleY * (1f - (v * 0.25f).coerceIn(-0.2f, 0.2f))).toInt()
            if (w < 2 || h < 2) return
            val left = (x - w / 2f).toInt()
            val top = (area.exactCenterY() - h / 2f).toInt()
            val radius = minOf(w, h) / 2f
            val p = drag.pressProgress.coerceIn(0f, 1f)

            shader.setFloatUniform("size", w.toFloat(), h.toFloat())
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("refractionHeight", (5f * dp * p).coerceAtLeast(0.01f))
            shader.setFloatUniform("refractionAmount", -10f * dp * p)
            shader.setFloatUniform("depthEffect", 0f)
            shader.setFloatUniform("chromaticAberration", 1f)
            lens.setPosition(left, top, left + w, top + h)
            lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
            lens.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
            lens.setClipToOutline(true)
            val content = lens.beginRecording()
            content.translate(-left.toFloat(), -top.toFloat())
            // The track seen through the drop, a little smaller like in the original.
            content.scale(0.75f, 0.75f, area.exactCenterX(), area.exactCenterY())
            track.draw(content)
            lens.endRecording()

            val l = left.toFloat()
            val u = top.toFloat()
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(1, 0, 0, 0)
            paint.setShadowLayer(4f * dp, 0f, 1f * dp, 0x33000000)
            canvas.drawRoundRect(l, u, l + w, u + h, radius, radius, paint)
            paint.clearShadowLayer()
            canvas.drawRenderNode(lens)
            paint.color = Color.argb((255 - 225 * p).toInt(), 255, 255, 255)
            canvas.drawRoundRect(l, u, l + w, u + h, radius, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * dp
            paint.color = Color.argb((150 * p).toInt(), 255, 255, 255)
            canvas.drawRoundRect(l, u, l + w, u + h, radius, radius, paint)
        }
    }
}
