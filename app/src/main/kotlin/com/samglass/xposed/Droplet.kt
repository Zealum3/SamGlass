package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference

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
}

/**
 * Liquid droplet that follows a finger held on the capsule. It lives in the capsule's
 * ViewOverlay and refracts the capsule with its icons. Releasing after a drag clicks
 * the item under the droplet.
 */
@RequiresApi(33)
internal class Droplet(root: ViewGroup) : Drawable() {
    private val rootRef = WeakReference(root)
    private val dp = root.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(root.context).scaledTouchSlop

    private val scene = RenderNode("SamGlassScene")
    private val lens = RenderNode("SamGlassDroplet")
    private val shader = RuntimeShader(RoundedRectRefractionWithDispersionShaderString)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
        color = 0x80FFFFFF.toInt()
    }

    private val x = Spring(500f, 0.7f)
    private val grow = Spring(350f, 0.6f)
    private val segment = RectF()
    private var downX = 0f
    private var downTarget: View? = null
    private var dragging = false
    private var running = false
    private var lastFrame = 0L

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        recordScene()
        true
    }

    private val frame = object : Runnable {
        override fun run() {
            val view = rootRef.get() ?: return
            if (!running) return
            val now = System.nanoTime()
            val dt = ((now - lastFrame) / 1e9f).coerceIn(0f, 0.032f)
            lastFrame = now
            // Small substeps keep the springs stable.
            repeat(4) {
                x.step(dt / 4)
                grow.step(dt / 4)
            }
            if (grow.target == 0f && grow.value < 0.02f) {
                hide()
                return
            }
            invalidateSelf()
            view.postOnAnimation(this)
        }
    }

    fun onTouch(event: MotionEvent) {
        val root = rootRef.get() ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!findSegment(root, event.x, event.y)) return
                downX = event.x
                downTarget = clickableAt(root, event.x, event.y)
                dragging = false
                show(root, event.x)
            }
            MotionEvent.ACTION_MOVE -> if (running) {
                if (kotlin.math.abs(event.x - downX) > slop) {
                    dragging = true
                    root.parent?.requestDisallowInterceptTouchEvent(true)
                }
                x.target = clampX(event.x)
            }
            MotionEvent.ACTION_UP -> if (running) {
                grow.target = 0f
                if (dragging) {
                    val item = clickableAt(root, clampX(event.x), segment.centerY())
                    // The item that was pressed clicks by itself if the finger is still on it.
                    if (item != null && item !== downTarget) item.performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> grow.target = 0f
        }
    }

    private fun clampX(value: Float): Float {
        val half = segment.height() / 2f
        return if (segment.width() <= half * 2) segment.centerX()
        else value.coerceIn(segment.left + half, segment.right - half)
    }

    private fun show(root: ViewGroup, touchX: Float) {
        // Let the droplet bulge out of the capsule.
        root.clipChildren = false
        (root.parent as? ViewGroup)?.clipChildren = false
        setBounds(0, 0, root.width, root.height)
        if (!running) {
            x.snap(clampX(touchX))
            grow.snap(0f)
            root.overlay.add(this)
            root.viewTreeObserver.addOnPreDrawListener(preDraw)
            running = true
            lastFrame = System.nanoTime()
            root.postOnAnimation(frame)
        }
        x.target = clampX(touchX)
        grow.target = 1f
        root.invalidate()
    }

    private fun hide() {
        running = false
        val root = rootRef.get() ?: return
        root.viewTreeObserver.removeOnPreDrawListener(preDraw)
        root.overlay.remove(this)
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
        if (!canvas.isHardwareAccelerated || !scene.hasDisplayList()) return
        val size = grow.value.coerceAtLeast(0f)
        // Faster movement stretches the drop horizontally and flattens it.
        val stretch = (kotlin.math.abs(x.velocity) / (4000f * dp)).coerceAtMost(0.35f)
        val h = (segment.height() * 1.2f * size * (1f - stretch * 0.5f)).toInt()
        val w = (segment.height() * 1.55f * size * (1f + stretch)).toInt()
        if (w < 2 || h < 2) return
        val left = (x.value - w / 2f).toInt()
        val top = (segment.centerY() - h / 2f).toInt()
        val radius = minOf(w, h) / 2f

        shader.setFloatUniform("size", w.toFloat(), h.toFloat())
        shader.setFloatUniform("offset", 0f, 0f)
        shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
        shader.setFloatUniform("refractionHeight", minOf(14f * dp, radius))
        shader.setFloatUniform("refractionAmount", -18f * dp)
        shader.setFloatUniform("depthEffect", 1f)
        shader.setFloatUniform("chromaticAberration", 0.5f)

        lens.setPosition(left, top, left + w, top + h)
        lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
        lens.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
        lens.setClipToOutline(true)
        val content = lens.beginRecording()
        content.translate(-left.toFloat(), -top.toFloat())
        content.drawRenderNode(scene)
        lens.endRecording()

        canvas.drawRenderNode(lens)
        canvas.drawRoundRect(
            left.toFloat(), top.toFloat(), (left + w).toFloat(), (top + h).toFloat(),
            radius, radius, rim
        )
    }

    private fun findSegment(root: ViewGroup, px: Float, py: Float): Boolean {
        val found = find(root, px, py) { it.background is GlassBackgroundDrawable } ?: return false
        val rect = Rect(0, 0, found.width, found.height)
        root.offsetDescendantRectToMyCoords(found, rect)
        segment.set(rect)
        return true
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

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
