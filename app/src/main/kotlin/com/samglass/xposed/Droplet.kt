package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

private const val GLOW_SHADER = """
uniform float2 size;
layout(color) uniform half4 color;
uniform float radius;
uniform float2 position;

half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = smoothstep(radius, radius * 0.5, dist);
    return color * intensity;
}"""

/**
 * Touch effects of one capsule, ported from the AndroidLiquidGlass catalog and drawn in the
 * capsule's ViewOverlay.
 *
 * A capsule with a selected item behaves like LiquidBottomTabs: a droplet grows out of the
 * selection, follows the finger, squashes with speed and sinks into the released item.
 * Other capsules behave like LiquidButton: they grow, lean and stretch towards the finger.
 */
@RequiresApi(33)
internal class Droplet(root: ViewGroup) : Drawable() {
    private val rootRef = WeakReference(root)
    private val dp = root.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(root.context).scaledTouchSlop
    private val night = root.resources.configuration.uiMode and 0x30 == 0x20

    private val scene = RenderNode("SamGlassScene").apply { setClipToBounds(false) }
    private val lens = RenderNode("SamGlassDroplet")
    private val lensShader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
    private val rimShader = RuntimeShader(DefaultHighlightShaderString)
    private val glowShader = RuntimeShader(GLOW_SHADER)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()
    private val inverse = Path()
    private val tint = Paint().apply {
        val accent = if (night) 0xFF0091FF.toInt() else 0xFF0088FF.toInt()
        colorFilter = PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN)
    }

    // DampedDragAnimation of the droplet: its value is the center x in pixels.
    private val drag = DampedDrag(0f, 0f..1f, 78f / 56f) { onFrame() }
    private val panel = Spring(1f, 300f, 0f, 0.5f) // tab bar offset
    private val press = Spring(0.5f, 300f) // button press
    private val dx = Spring(0.5f, 300f, 0f, 0.5f)
    private val dy = Spring(0.5f, 300f, 0f, 0.5f)
    private val easeOut = PathInterpolator(0f, 0f, 0.58f, 1f)
    private val ticker = Ticker { dt ->
        panel.step(dt)
        press.step(dt)
        dx.step(dt)
        dy.step(dt)
        onFrame()
        running && !(panel.settled && press.settled && dx.settled && dy.settled)
    }

    private val segment = RectF()
    private val rest = RectF() // the grey selection
    private var items = emptyList<View>()
    private var tabs = false
    private var downX = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var touchX = 0f
    private var touchY = 0f
    private var downTarget: View? = null
    private var dragging = false
    private var pressed = false
    private var running = false
    private var dumped = false
    private val hidden = mutableListOf<() -> Unit>()

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (tabs) recordScene()
        true
    }

    fun onTouch(event: MotionEvent) {
        val root = rootRef.get() ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(root, event)
            MotionEvent.ACTION_MOVE -> if (pressed) {
                val movedX = event.rawX - downRawX
                val movedY = event.rawY - downRawY
                if (abs(movedX) > slop || abs(movedY) > slop) {
                    dragging = true
                    root.parent?.requestDisallowInterceptTouchEvent(true)
                }
                touchX = event.x
                touchY = event.y
                if (tabs) {
                    if (dragging) drag.update(event.x)
                    panel.snap(panel.value + event.rawX - lastRawX)
                } else {
                    dx.snap(movedX)
                    dy.snap(movedY)
                }
                lastRawX = event.rawX
                ticker.start()
            }
            MotionEvent.ACTION_UP -> if (pressed) {
                if (tabs) {
                    val item = if (dragging) nearest(drag.target) else downTarget
                    // The item that was pressed clicks by itself if the finger is still on it.
                    if (dragging && item !== downTarget) item?.performClick()
                    if (item != null) {
                        rectOf(root, item, rest)
                        drag.update(rest.centerX())
                    }
                }
                release()
            }
            MotionEvent.ACTION_CANCEL -> if (pressed) {
                if (tabs) drag.update(rest.centerX())
                release()
            }
        }
    }

    private fun down(root: ViewGroup, event: MotionEvent) {
        val found = find(root, event.x, event.y) { it.background is GlassBackgroundDrawable }
            ?: return
        if (running) finish()
        dump(root)
        rectOf(root, found, segment)

        val selected = firstView(root) { it !== root && it.isSelected && it.isClickable }
        val group = selected?.parent as? ViewGroup
        items = if (group == null) emptyList() else (0 until group.childCount)
            .map { group.getChildAt(it) }
            .filter { it.isClickable && it.visibility == View.VISIBLE }
        tabs = selected != null && items.size > 1

        downX = event.x
        downRawX = event.rawX
        downRawY = event.rawY
        lastRawX = event.rawX
        touchX = event.x
        touchY = event.y
        downTarget = clickableAt(root, event.x, event.y)
        dragging = false
        pressed = true
        running = true

        // Let the capsule and the droplet grow past their parents.
        root.clipChildren = false
        (root.parent as? ViewGroup)?.clipChildren = false
        setBounds(0, 0, root.width, root.height)
        panel.snap(0f)
        press.snap(0f)
        dx.snap(0f)
        dy.snap(0f)

        if (tabs && selected != null) {
            root.pivotX = segment.centerX()
            root.pivotY = segment.centerY()
            val centers = items.map { item -> RectF().also { rectOf(root, item, it) }.centerX() }
            rectOf(root, selected, rest)
            drag.range = centers.min()..centers.max()
            drag.snap(rest.centerX())
            drag.press()
            drag.update(downTarget?.takeIf { it in items }?.let { item ->
                RectF().also { rectOf(root, item, it) }.centerX()
            } ?: event.x)
            recordScene()
            hideSelection(root)
        } else {
            press.target = 1f
        }
        root.overlay.add(this)
        root.viewTreeObserver.addOnPreDrawListener(preDraw)
        ticker.start()
        root.invalidate()
    }

    private fun release() {
        pressed = false
        if (tabs) drag.release()
        panel.target = 0f
        press.target = 0f
        dx.target = 0f
        dy.target = 0f
        ticker.start()
    }

    private fun nearest(x: Float): View? {
        val root = rootRef.get() ?: return null
        return items.minByOrNull { abs(RectF().also { r -> rectOf(root, it, r) }.centerX() - x) }
    }

    private fun onFrame() {
        val root = rootRef.get() ?: return
        if (!running) return
        if (tabs) transformBar(root) else transformButton(root)
        invalidateSelf()
        val done = !pressed && panel.settled && dx.settled && dy.settled && press.settled &&
            (!tabs || drag.pressProgress < 0.01f && abs(drag.scaleX - 1f) < 0.01f &&
                abs(drag.value - drag.target) < 0.5f)
        if (done) finish()
    }

    private fun transformBar(root: View) {
        val width = segment.width().coerceAtLeast(1f)
        val scale = 1f + 16f * dp / width * drag.pressProgress
        val fraction = (panel.value / width).coerceIn(-1f, 1f)
        root.scaleX = scale
        root.scaleY = scale
        root.translationX = 4f * dp * sign(fraction) * easeOut.getInterpolation(abs(fraction))
    }

    /** The stretch of LiquidButton. */
    private fun transformButton(root: View) {
        val w = segment.width()
        val h = segment.height()
        if (w <= 0f || h <= 0f) return
        root.pivotX = segment.centerX()
        root.pivotY = segment.centerY()
        val scale = 1f + 4f * dp / h * press.value
        val max = minOf(w, h)
        root.translationX = max * tanh(0.05f * dx.value / max)
        root.translationY = max * tanh(0.05f * dy.value / max)
        val amount = 4f * dp / h
        val angle = atan2(dy.value, dx.value)
        val size = maxOf(w, h)
        root.scaleX = scale + amount * abs(cos(angle) * dx.value / size) * (w / h).coerceAtMost(1f)
        root.scaleY = scale + amount * abs(sin(angle) * dy.value / size) * (h / w).coerceAtMost(1f)
    }

    private fun finish() {
        running = false
        pressed = false
        ticker.stop()
        hidden.forEach { it() }
        hidden.clear()
        val root = rootRef.get() ?: return
        root.scaleX = 1f
        root.scaleY = 1f
        root.translationX = 0f
        root.translationY = 0f
        root.viewTreeObserver.removeOnPreDrawListener(preDraw)
        root.overlay.remove(this)
    }

    /** Hides the grey selection while the droplet stands in for it. */
    private fun hideSelection(root: ViewGroup) {
        forEachView(root) { view ->
            if (idName(view).contains("indicator")) {
                val alpha = view.alpha
                view.alpha = 0f
                hidden.add { view.alpha = alpha }
            }
            val background = view.background
            if ((view.isSelected || view.isPressed || view.isClickable) && view !== root &&
                background != null && background !is GlassBackgroundDrawable
            ) {
                val alpha = background.alpha
                background.mutate().alpha = 0
                hidden.add { view.background?.alpha = alpha }
            }
        }
    }

    private fun recordScene() {
        val root = rootRef.get() ?: return
        if (root.width <= 0 || root.height <= 0) return
        scene.setPosition(0, 0, root.width, root.height)
        val canvas = scene.beginRecording()
        try {
            val surface = if (night) 0x66121212 else 0x66FAFAFA
            Backdrop.of(root).drawScene(
                canvas, root, surface, tint, 1f + 0.2f * drag.pressProgress
            )
        } finally {
            scene.endRecording()
        }
    }

    override fun draw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated) return
        if (tabs) {
            drawGlow(canvas, drag.pressProgress, drag.value, segment.centerY())
            drawDroplet(canvas)
        } else {
            drawGlow(canvas, press.value, touchX, touchY)
        }
    }

    /** InteractiveHighlight: a faint flash and a soft light at the finger. */
    private fun drawGlow(canvas: Canvas, progress: Float, px: Float, py: Float) {
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0f) return
        val w = segment.width()
        val h = segment.height()
        val radius = minOf(w, h) / 2f
        val save = canvas.save()
        canvas.translate(segment.left, segment.top)
        paint.style = Paint.Style.FILL
        paint.blendMode = BlendMode.PLUS
        paint.shader = null
        paint.color = Color.argb((0.08f * p * 255).toInt(), 255, 255, 255)
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, paint)
        glowShader.setFloatUniform("size", w, h)
        glowShader.setColorUniform("color", Color.argb((0.15f * p * 255).toInt(), 255, 255, 255))
        glowShader.setFloatUniform("radius", minOf(w, h) * 1.5f)
        glowShader.setFloatUniform(
            "position", (px - segment.left).coerceIn(0f, w), (py - segment.top).coerceIn(0f, h)
        )
        paint.color = Color.WHITE
        paint.shader = glowShader
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, paint)
        paint.shader = null
        paint.blendMode = BlendMode.SRC_OVER
        canvas.restoreToCount(save)
    }

    private fun drawDroplet(canvas: Canvas) {
        if (!scene.hasDisplayList()) return
        val p = drag.pressProgress.coerceIn(0f, 1f)
        val v = drag.velocity / 10f
        val w = (rest.width() * drag.scaleX / (1f - (v * 0.75f).coerceIn(-0.2f, 0.2f))).toInt()
        val h = (rest.height() * drag.scaleY * (1f - (v * 0.25f).coerceIn(-0.2f, 0.2f))).toInt()
        if (w < 2 || h < 2) return
        val left = (drag.value - w / 2f).toInt()
        val top = (rest.centerY() - h / 2f).toInt()
        val radius = minOf(w, h) / 2f
        shape.rewind()
        shape.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)

        val save = canvas.save()
        canvas.translate(left.toFloat(), top.toFloat())

        // Outer shadow, only outside of the droplet.
        if (p > 0f) {
            val outside = canvas.save()
            canvas.clipOutPath(shape)
            canvas.translate(0f, 4f * dp)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb((26 * p).toInt(), 0, 0, 0)
            paint.maskFilter = BlurMaskFilter(24f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(shape, paint)
            paint.maskFilter = null
            canvas.restoreToCount(outside)
        }

        // lens(10dp * p, 14dp * p, chromaticAberration = true), no blur.
        lensShader.setFloatUniform("size", w.toFloat(), h.toFloat())
        lensShader.setFloatUniform("offset", 0f, 0f)
        lensShader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
        lensShader.setFloatUniform("refractionHeight", (10f * dp * p).coerceAtLeast(0.01f))
        lensShader.setFloatUniform("refractionAmount", -14f * dp * p)
        lensShader.setFloatUniform("depthEffect", 0f)
        lensShader.setFloatUniform("chromaticAberration", 1f)
        lens.setPosition(0, 0, w, h)
        lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(lensShader, "content"))
        lens.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
        lens.setClipToOutline(true)
        val content = lens.beginRecording()
        content.translate(-left.toFloat(), -top.toFloat())
        content.drawRenderNode(scene)
        lens.endRecording()
        canvas.drawRenderNode(lens)

        // Grey like the selection at rest, clear glass when lifted.
        val grey = if (night) 255 else 0
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((26 * (1f - p)).toInt(), grey, grey, grey)
        canvas.drawPath(shape, paint)
        paint.color = Color.argb((8 * p).toInt(), 0, 0, 0)
        canvas.drawPath(shape, paint)

        if (p > 0f) {
            val inside = canvas.save()
            canvas.clipPath(shape)
            // Inner shadow of 8dp.
            val margin = 32f * dp
            inverse.rewind()
            inverse.fillType = Path.FillType.EVEN_ODD
            inverse.addRect(-margin, -margin, w + margin, h + margin, Path.Direction.CW)
            inverse.addPath(shape, 0f, 8f * dp * p)
            paint.color = Color.argb((38 * p).toInt(), 0, 0, 0)
            paint.maskFilter = BlurMaskFilter((8f * dp * p).coerceAtLeast(0.01f), BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(inverse, paint)
            // Highlight on the rim.
            rimShader.setFloatUniform("size", w.toFloat(), h.toFloat())
            rimShader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            rimShader.setColorUniform("color", Color.WHITE)
            rimShader.setFloatUniform("angle", (Math.PI / 4).toFloat())
            rimShader.setFloatUniform("falloff", 1f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = kotlin.math.ceil(0.5f * dp) * 2f
            paint.color = Color.argb((128 * p).toInt(), 255, 255, 255)
            paint.blendMode = BlendMode.PLUS
            paint.shader = rimShader
            paint.maskFilter = BlurMaskFilter(0.25f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(shape, paint)
            paint.shader = null
            paint.maskFilter = null
            paint.blendMode = BlendMode.SRC_OVER
            canvas.restoreToCount(inside)
        }
        canvas.restoreToCount(save)
    }

    private fun rectOf(root: ViewGroup, view: View, out: RectF) {
        val rect = Rect(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, rect)
        out.set(rect)
    }

    private fun clickableAt(root: ViewGroup, px: Float, py: Float) =
        find(root, px, py) { it.isClickable && it !== root }

    /** Topmost, deepest visible view at the point that matches. */
    private fun find(view: View, px: Float, py: Float, match: (View) -> Boolean): View? {
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val cx = px + view.scrollX - child.left - child.translationX
                val cy = py + view.scrollY - child.top - child.translationY
                if (cx < 0 || cy < 0 || cx >= child.width || cy >= child.height) continue
                find(child, cx, cy, match)?.let { return it }
            }
        }
        return view.takeIf(match)
    }

    private fun forEachView(view: View, action: (View) -> Unit) {
        if (view.visibility != View.VISIBLE) return
        action(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) forEachView(view.getChildAt(i), action)
        }
    }

    private fun firstView(root: View, match: (View) -> Boolean): View? {
        var result: View? = null
        forEachView(root) { if (result == null && match(it)) result = it }
        return result
    }

    private fun idName(view: View): String =
        if (view.id == View.NO_ID) ""
        else runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")

    /** One-time view tree dump, to tune the effect for a particular app. */
    private fun dump(root: View) {
        if (dumped) return
        dumped = true
        forEachView(root) {
            XposedBridge.log(
                "[SamGlass] ${it.javaClass.name} id=${idName(it)} ${it.width}x${it.height} " +
                    "sel=${it.isSelected} click=${it.isClickable} " +
                    "bg=${it.background?.javaClass?.simpleName}"
            )
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
