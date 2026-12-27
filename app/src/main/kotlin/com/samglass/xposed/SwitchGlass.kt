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
                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    val activity = param.thisObject as? Activity ?: return
                    onTouch(activity, param.args[0] as MotionEvent)
                }
            }
        )
        XposedHelpers.findAndHookMethod(
            switch, "draw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    knob(param)?.let {
                        it.prepare()
                        it.cutOut(param.args[0] as Canvas)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    knob(param)?.draw(param.args[0] as Canvas)
                }
            }
        )
        XposedBridge.log("[SamGlass] glass switches on")
    }

    private var held: Knob? = null

    private fun onTouch(activity: Activity, event: MotionEvent) {
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val dx = event.rawX - downX
        val dy = event.rawY - downY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                held = knobs.values.firstOrNull { it.isAt(event.rawX, event.rawY) }
                held?.down()
            }
            MotionEvent.ACTION_MOVE -> held?.let {
                if (abs(dx) > slop && abs(dx) > abs(dy)) it.startDrag()
                it.move(dx)
            }
            MotionEvent.ACTION_UP -> {
                if (hypot(dx, dy) <= slop) tapTime = SystemClock.uptimeMillis()
                held?.up()
                held = null
            }
            MotionEvent.ACTION_CANCEL -> {
                held?.cancel()
                held = null
            }
        }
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

    private fun blend(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        fun mix(x: Int, y: Int) = (x + (y - x) * f).toInt()
        return Color.rgb(
            mix(Color.red(a), Color.red(b)),
            mix(Color.green(a), Color.green(b)),
            mix(Color.blue(a), Color.blue(b))
        )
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
            DampedDrag(position(view.isChecked), 0f..1f, 1.45f) { ref.get()?.invalidate() }
        private val lens = RenderNode("SamGlassKnob")
        private val shader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        private fun position(on: Boolean) = if (on) 1f else 0f

        private val active
            get() = touching || pressed || drag.pressProgress > 0.02f ||
                abs(drag.value - drag.target) > 0.02f || abs(drag.scaleX - 1f) > 0.02f

        private var touching = false
        private var dragging = false
        private var startValue = 0f
        private val rim = RuntimeShader(DefaultHighlightShaderString)
        private val shape = Path()
        private val inner = Path()
        private val hole = Path()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

        fun isAt(x: Float, y: Float): Boolean {
            val view = ref.get() ?: return false
            if (!view.isShown || !view.isEnabled || !view.hasWindowFocus()) return false
            val at = IntArray(2).also { view.getLocationOnScreen(it) }
            val slack = 10f * dp
            return x >= at[0] - slack && x <= at[0] + view.width + slack &&
                y >= at[1] - slack && y <= at[1] + view.height + slack
        }

        fun down() {
            touching = true
            dragging = false
            startValue = position(checked)
            drag.press()
        }

        fun startDrag() {
            if (dragging) return
            dragging = true
            ref.get()?.parent?.requestDisallowInterceptTouchEvent(true)
        }

        /** The drop follows the finger. */
        fun move(dx: Float) {
            val view = ref.get() ?: return
            if (!dragging) return
            val track = XposedHelpers.getObjectField(view, "mTrackDrawable") as? Drawable ?: return
            val travel = (track.bounds.width() - track.bounds.height()).coerceAtLeast(1)
            val rtl = view.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            drag.update(startValue + (if (rtl) -dx else dx) / travel)
        }

        fun up() {
            val view = ref.get() ?: return
            touching = false
            if (dragging) {
                dragging = false
                val wanted = drag.target >= 0.5f
                drag.update(position(wanted))
                // The switch or its row may click by itself: only fix up what is left.
                view.postDelayed({
                    if (view.isChecked != wanted) {
                        var target: android.view.View? = view
                        while (target != null && !target.isClickable) {
                            target = target.parent as? android.view.View
                        }
                        target?.performClick()
                    }
                }, 120)
            }
            drag.release()
        }

        fun cancel() {
            touching = false
            dragging = false
            drag.update(position(checked))
            drag.release()
        }

        private var cut = 0

        /** While lifted, the switch is not drawn under the drop: the drop stays see-through. */
        fun cutOut(canvas: Canvas) {
            cut = 0
            if (!lifted || !canvas.isHardwareAccelerated || hole.isEmpty) return
            cut = canvas.save()
            canvas.clipOutPath(hole)
        }

        /** Runs before the switch draws: follow its state and hide the solid knob. */
        fun prepare() {
            val view = ref.get() ?: return
            if (view.isChecked != checked) {
                checked = view.isChecked
                val tapped = SystemClock.uptimeMillis() - tapTime < 700 && view.isShown
                when {
                    dragging -> {} // the finger decides where the drop is
                    touching -> drag.update(position(checked))
                    tapped || active -> drag.animateTo(position(checked))
                    else -> drag.snap(position(checked))
                }
            }
            if (!touching && view.isPressed != pressed) {
                pressed = view.isPressed
                if (pressed) drag.press() else drag.release()
            }
            val thumb = XposedHelpers.getObjectField(view, "mThumbDrawable") as? Drawable ?: return
            if (active != lifted) {
                lifted = active
                if (lifted) {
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
                }
            }
        }

        fun draw(canvas: Canvas) {
            val view = ref.get() ?: return
            if (cut != 0) canvas.restoreToCount(cut)
            cut = 0
            if (!lifted || !canvas.isHardwareAccelerated) return
            val track = XposedHelpers.getObjectField(view, "mTrackDrawable") as? Drawable ?: return
            val thumb = XposedHelpers.getObjectField(view, "mThumbDrawable") as? Drawable ?: return
            val area = track.bounds
            if (area.isEmpty) return

            val rtl = view.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val t = if (rtl) 1f - drag.value else drag.value
            val rest = minOf(thumb.bounds.height(), area.height()).toFloat()
                .takeIf { it > 0f }?.times(0.9f) ?: (area.height() * 0.9f)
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
            // Only the track, colored by where the drop is. Nothing else is painted, so
            // the row shows through the glass and it never turns into a dark disc.
            val night = view.resources.configuration.uiMode and 0x30 == 0x20
            val off = if (night) 0xFF5A5A5F.toInt() else 0xFFCACACF.toInt()
            val on = if (night) 0xFF3D82F7.toInt() else 0xFF387AFF.toInt()
            fill.color = blend(off, on, drag.value)
            val round = area.height() / 2f
            content.drawRoundRect(
                area.left.toFloat(), area.top + area.height() * 0.08f,
                area.right.toFloat(), area.bottom - area.height() * 0.08f, round, round, fill
            )
            lens.endRecording()

            val l = left.toFloat()
            val u = top.toFloat()
            // The next frame leaves this spot free of the original switch.
            hole.rewind()
            hole.addRoundRect(l, u, l + w, u + h, radius, radius, Path.Direction.CW)
            paint.style = Paint.Style.FILL
            canvas.drawRenderNode(lens)
            // White at rest, clear glass when lifted.
            paint.color = Color.argb((255 * (1f - p)).toInt(), 255, 255, 255)
            canvas.drawRoundRect(l, u, l + w, u + h, radius, radius, paint)
            if (p <= 0f) return
            val save = canvas.save()
            canvas.translate(l, u)
            shape.rewind()
            shape.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
            canvas.clipPath(shape)
            inner.rewind()
            inner.fillType = Path.FillType.EVEN_ODD
            inner.addRect(-20f * dp, -20f * dp, w + 20f * dp, h + 20f * dp, Path.Direction.CW)
            inner.addPath(shape, 0f, 4f * dp * p)
            paint.color = Color.argb((60 * p).toInt(), 0, 0, 0)
            paint.maskFilter = BlurMaskFilter(4f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(inner, paint)
            rim.setFloatUniform("size", w.toFloat(), h.toFloat())
            rim.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            rim.setColorUniform("color", Color.WHITE)
            rim.setFloatUniform("angle", (Math.PI / 4).toFloat())
            rim.setFloatUniform("falloff", 1f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f * dp
            paint.color = Color.argb((230 * p).toInt(), 255, 255, 255)
            paint.blendMode = BlendMode.PLUS
            paint.shader = rim
            paint.maskFilter = BlurMaskFilter(0.5f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(shape, paint)
            paint.shader = null
            paint.maskFilter = null
            paint.blendMode = BlendMode.SRC_OVER
            canvas.restoreToCount(save)
        }
    }
}
