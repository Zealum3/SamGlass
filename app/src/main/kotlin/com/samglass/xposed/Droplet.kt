package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.tanh

private class Spring(private val stiffness: Float, damping: Float) {
    private val friction = 2f * damping * kotlin.math.sqrt(stiffness)
    var value = 0f
    var velocity = 0f
    var target = 0f

    fun snap(to: Float) {
        value = to
        target = to
        velocity = 0f
    }

    fun step(dt: Float) {
        velocity += (stiffness * (target - value) - friction * velocity) * dt
        value += velocity * dt
    }

    val settled get() = abs(target - value) < 0.5f && abs(velocity) < 5f
}

/**
 * Touch effects of one capsule, drawn in its ViewOverlay.
 *
 * A capsule with a selected item is a tab bar: a sharp glass droplet grows out of the
 * selection, follows the finger and sinks into the item it is released on.
 * Other capsules (toolbar buttons) only get a "liquid press": a glow under the finger.
 * In both cases the whole capsule leans towards the finger and grows a little.
 */
@RequiresApi(33)
internal class Droplet(root: ViewGroup) : Drawable() {
    private val rootRef = WeakReference(root)
    private val dp = root.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(root.context).scaledTouchSlop

    private val scene = RenderNode("SamGlassScene").apply { setClipToBounds(false) }
    private val lens = RenderNode("SamGlassDroplet")
    private val shader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val x = Spring(500f, 0.75f)
    private val grow = Spring(350f, 0.65f) // 0 = resting in the selection, 1 = lifted
    private val leanX = Spring(300f, 0.55f)
    private val leanY = Spring(300f, 0.55f)

    private val segment = RectF()
    private val rest = RectF() // the grey selection the droplet comes from and returns to
    private var tabs = false
    private var downX = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var touchX = 0f
    private var touchY = 0f
    private var downTarget: View? = null
    private var dragging = false
    private var pressed = false
    private var running = false
    private var lastFrame = 0L
    private var dumped = false
    private val hidden = mutableListOf<() -> Unit>()

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (tabs) recordScene()
        true
    }

    private val frame = object : Runnable {
        override fun run() {
            val root = rootRef.get() ?: return
            if (!running) return
            val now = System.nanoTime()
            val dt = ((now - lastFrame) / 1e9f).coerceIn(0f, 0.032f)
            lastFrame = now
            // Small substeps keep the springs stable.
            repeat(4) {
                x.step(dt / 4)
                grow.step(dt / 4)
                leanX.step(dt / 4)
                leanY.step(dt / 4)
            }
            transform(root)
            val done = !pressed && grow.value < 0.02f && abs(grow.velocity) < 0.5f &&
                leanX.settled && leanY.settled && (!tabs || x.settled)
            if (done) {
                finish()
                return
            }
            invalidateSelf()
            root.postOnAnimation(this)
        }
    }

    fun onTouch(event: MotionEvent) {
        val root = rootRef.get() ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(root, event)
            MotionEvent.ACTION_MOVE -> if (pressed) {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (abs(dx) > slop || abs(dy) > slop) {
                    dragging = true
                    root.parent?.requestDisallowInterceptTouchEvent(true)
                }
                touchX = event.x
                touchY = event.y
                leanX.target = rubber(dx)
                leanY.target = rubber(dy)
                if (tabs) x.target = clampX(event.x)
            }
            MotionEvent.ACTION_UP -> if (pressed) {
                val item =
                    if (tabs && dragging) clickableAt(root, clampX(event.x), segment.centerY())
                    else downTarget
                // The item that was pressed clicks by itself if the finger is still on it.
                if (dragging && item != null && item !== downTarget) item.performClick()
                if (tabs && item != null) {
                    rectOf(root, item, rest)
                    x.target = rest.centerX()
                }
                release()
            }
            MotionEvent.ACTION_CANCEL -> if (pressed) {
                if (tabs) x.target = rest.centerX()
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
        tabs = selected != null
        downX = event.x
        downRawX = event.rawX
        downRawY = event.rawY
        touchX = event.x
        touchY = event.y
        downTarget = clickableAt(root, event.x, event.y)
        dragging = false
        pressed = true

        // Let the capsule and the droplet grow past their parents.
        root.clipChildren = false
        (root.parent as? ViewGroup)?.clipChildren = false
        root.pivotX = segment.centerX()
        root.pivotY = segment.centerY()
        setBounds(0, 0, root.width, root.height)

        grow.snap(0f)
        leanX.snap(0f)
        leanY.snap(0f)
        grow.target = 1f
        if (selected != null) {
            rectOf(root, selected, rest)
            x.snap(rest.centerX())
            x.target = clampX(event.x)
            recordScene()
            hideSelection(root)
        }
        root.overlay.add(this)
        root.viewTreeObserver.addOnPreDrawListener(preDraw)
        running = true
        lastFrame = System.nanoTime()
        root.postOnAnimation(frame)
        root.invalidate()
    }

    private fun release() {
        pressed = false
        grow.target = 0f
        leanX.target = 0f
        leanY.target = 0f
    }

    /** Follows the finger with growing resistance, never further than 10dp. */
    private fun rubber(delta: Float): Float {
        val max = 10f * dp
        return max * tanh(delta / (max * 6f))
    }

    private fun transform(root: View) {
        val amount = if (tabs) 0.04f else 0.12f
        val scale = 1f + amount * grow.value
        root.scaleX = scale + abs(leanX.value) / root.width.coerceAtLeast(1) * 0.6f
        root.scaleY = scale + abs(leanY.value) / root.height.coerceAtLeast(1) * 0.3f
        root.translationX = leanX.value
        root.translationY = leanY.value
    }

    private fun finish() {
        running = false
        pressed = false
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
            val name = idName(view)
            if (name.contains("indicator")) {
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

    private fun clampX(value: Float): Float {
        val half = rest.width() / 2f
        return if (segment.width() <= half * 2) segment.centerX()
        else value.coerceIn(segment.left + half, segment.right - half)
    }

    private fun recordScene() {
        val root = rootRef.get() ?: return
        if (root.width <= 0 || root.height <= 0) return
        scene.setPosition(0, 0, root.width, root.height)
        val canvas = scene.beginRecording()
        try {
            Backdrop.of(root).drawScene(canvas, root)
        } finally {
            scene.endRecording()
        }
    }

    override fun draw(canvas: Canvas) {
        if (tabs) drawDroplet(canvas) else drawGlow(canvas)
    }

    private fun drawGlow(canvas: Canvas) {
        val alpha = (grow.value.coerceIn(0f, 1f) * 70).toInt()
        if (alpha == 0) return
        val reach = segment.height() * 1.2f
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            touchX, touchY, reach,
            Color.argb(alpha, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        val radius = minOf(segment.width(), segment.height()) / 2f
        canvas.drawRoundRect(segment, radius, radius, paint)
        paint.shader = null
    }

    private fun drawDroplet(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || !scene.hasDisplayList()) return
        val lift = grow.value.coerceAtLeast(0f)
        // Faster movement stretches the drop horizontally and flattens it.
        val stretch = (abs(x.velocity) / (4000f * dp)).coerceAtMost(0.3f)
        val fullW = rest.width() * 1.2f
        val fullH = segment.height() * 1.25f
        val w = ((rest.width() + (fullW - rest.width()) * lift) * (1f + stretch)).toInt()
        val h = ((rest.height() + (fullH - rest.height()) * lift) * (1f - stretch * 0.4f)).toInt()
        if (w < 2 || h < 2) return
        val left = (x.value - w / 2f).toInt()
        val top = (rest.centerY() - h / 2f).toInt()
        val radius = minOf(w, h) / 2f
        val strength = lift.coerceAtMost(1f)

        // No blur: only the rim bends light and splits it into colors.
        shader.setFloatUniform("size", w.toFloat(), h.toFloat())
        shader.setFloatUniform("offset", 0f, 0f)
        shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
        shader.setFloatUniform("refractionHeight", (radius * 0.4f).coerceAtLeast(1f))
        shader.setFloatUniform("refractionAmount", -radius * 0.6f * strength)
        shader.setFloatUniform("depthEffect", 0f)
        shader.setFloatUniform("chromaticAberration", 0.6f)

        lens.setPosition(left, top, left + w, top + h)
        lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
        lens.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
        lens.setClipToOutline(true)
        val content = lens.beginRecording()
        content.translate(-left.toFloat(), -top.toFloat())
        content.drawRenderNode(scene)
        lens.endRecording()
        canvas.drawRenderNode(lens)

        val l = left.toFloat()
        val t = top.toFloat()
        // Grey like the selection at rest, clear glass when lifted.
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((40 - 30 * strength).toInt(), 255, 255, 255)
        canvas.drawRoundRect(l, t, l + w, t + h, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * dp
        paint.color = Color.argb((110 * strength).toInt(), 255, 255, 255)
        canvas.drawRoundRect(l, t, l + w, t + h, radius, radius, paint)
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
