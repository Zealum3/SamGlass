package com.samglass.xposed

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.RenderNode
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Everything drawn behind one FloatingGroupLayout, kept in a RenderNode in decor coordinates.
 *
 * The host app's layout cannot be changed, so instead of wrapping the content we walk from the
 * decor view down to the capsule and record each ancestor's background and the siblings drawn
 * before the path. The capsule is never part of the recording, so nothing has to be hidden.
 */
@RequiresApi(31)
internal class Backdrop private constructor(root: View) {
    private val rootRef = WeakReference(root)
    private val node = RenderNode("SamGlassBackdrop")
    private val barNode = RenderNode("SamGlassBar")
    private val barClip = RenderNode("SamGlassBarClip")
    private var barLens: RuntimeShader? = null
    private val barEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val segments = WeakHashMap<GlassBackgroundDrawable, Matrix>()
    private var observer: ViewTreeObserver? = null
    private var failed = false

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        record()
        // Moving or scaling a segment does not redraw its background by itself.
        for ((drawable, last) in segments) {
            val now = drawable.backdropMatrix() ?: continue
            if (now != last) drawable.invalidateSelf()
        }
        true
    }

    private fun observe() {
        val root = rootRef.get() ?: return
        if (observer?.isAlive == true) return
        observer = root.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
    }

    private fun stop() {
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        observer = null
    }

    private fun record() {
        val root = rootRef.get() ?: return
        val path = generateSequence(root) { it.parent as? View }.toList().asReversed()
        val decor = path.first()
        if (decor.width <= 0 || decor.height <= 0) return
        node.setPosition(0, 0, decor.width, decor.height)
        val canvas = node.beginRecording()
        try {
            drawBehind(canvas, path, 0)
        } catch (t: Throwable) {
            if (!failed) XposedBridge.log("[SamGlass] backdrop capture failed: $t")
            failed = true
        } finally {
            node.endRecording()
        }
    }

    private fun drawBehind(canvas: Canvas, path: List<View>, depth: Int) {
        val parent = path[depth] as? ViewGroup ?: return
        val next = path.getOrNull(depth + 1) ?: return
        parent.background?.let {
            val save = canvas.save()
            canvas.translate(parent.scrollX.toFloat(), parent.scrollY.toFloat())
            it.draw(canvas)
            canvas.restoreToCount(save)
        }
        val nextIndex = parent.indexOfChild(next)
        (0 until parent.childCount)
            .filter { i ->
                val z = parent.getChildAt(i).z
                z < next.z || (z == next.z && i < nextIndex)
            }
            .sortedBy { parent.getChildAt(it).z }
            .forEach { drawChild(canvas, parent.getChildAt(it)) { c, v -> v.draw(c) } }
        drawChild(canvas, next) { c, _ -> drawBehind(c, path, depth + 1) }
    }

    internal fun drawChild(canvas: Canvas, child: View, content: (Canvas, View) -> Unit) {
        if (child.visibility != View.VISIBLE || child.alpha <= 0f) return
        val parent = child.parent as View
        val save = canvas.save()
        canvas.translate(
            (child.left - parent.scrollX).toFloat(),
            (child.top - parent.scrollY).toFloat()
        )
        canvas.concat(child.matrix)
        if (child.alpha < 1f) {
            canvas.saveLayerAlpha(
                0f, 0f, child.width.toFloat(), child.height.toFloat(),
                (child.alpha * 255).toInt()
            )
        }
        canvas.translate(-child.scrollX.toFloat(), -child.scrollY.toFloat())
        content(canvas, child)
        canvas.restoreToCount(save)
    }

    fun register(drawable: GlassBackgroundDrawable) {
        segments[drawable] = Matrix()
    }

    /** Draws the backdrop into segment-local coordinates. */
    fun draw(canvas: Canvas, drawable: GlassBackgroundDrawable, matrix: Matrix) {
        segments[drawable]?.set(matrix)
        if (!node.hasDisplayList()) return
        val save = canvas.save()
        canvas.concat(matrix)
        canvas.drawRenderNode(node)
        canvas.restoreToCount(save)
    }

    /**
     * What the droplet looks at, as in KernelSU's FloatingBottomBar: the sharp page, over it
     * a 56dp copy of the bar (vibrancy, 4dp blur, 24dp lens, container color) and on top the
     * accent colored icons. The bar copy is lower than the droplet, so its edges bend in it.
     * Coordinates are those of the capsule.
     */
    @RequiresApi(33)
    fun drawScene(
        canvas: Canvas, root: ViewGroup, segment: RectF, surface: Int, tint: Paint,
        itemScale: Float, lift: Float, onBar: (Canvas) -> Unit
    ) {
        val decor = root.rootView
        val toRoot = Matrix()
        val toGlobal = Matrix().also { root.transformMatrixToGlobal(it) }
        if (!toGlobal.invert(toRoot)) return
        val matrix = Matrix().also { decor.transformMatrixToGlobal(it) }
        matrix.postConcat(toRoot)

        val save = canvas.save()
        canvas.concat(matrix)
        if (node.hasDisplayList()) canvas.drawRenderNode(node)
        canvas.restoreToCount(save)

        drawBar(canvas, root.resources.displayMetrics.density, segment, matrix, surface, lift)
        // As in KernelSU the light also lies on the hidden bar, so the drop bends it.
        onBar(canvas)

        canvas.saveLayer(null, tint)
        drawSharp(canvas, root, itemScale)
        canvas.restore()
    }

    @RequiresApi(33)
    private fun drawBar(
        canvas: Canvas, dp: Float, segment: RectF, matrix: Matrix, surface: Int, lift: Float
    ) {
        val w = segment.width().toInt()
        val h = (segment.height() - 8f * dp).toInt()
        if (w <= 0 || h <= 0) return
        val top = segment.top + 4f * dp
        val pad = (24f * dp).toInt()
        val radius = h / 2f
        val shader = barLens ?: RuntimeShader(RoundedRectRefractionShaderString).also { barLens = it }
        shader.setFloatUniform("size", w.toFloat(), h.toFloat())
        shader.setFloatUniform("offset", -pad.toFloat(), -pad.toFloat())
        shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
        shader.setFloatUniform("refractionHeight", 24f * dp)
        shader.setFloatUniform("refractionAmount", -24f * dp)
        shader.setFloatUniform("depthEffect", 0f)

        val vibrancy = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
        )
        val blurred =
            RenderEffect.createBlurEffect(4f * dp, 4f * dp, vibrancy, Shader.TileMode.CLAMP)
        barNode.setPosition(-pad, -pad, w + pad, h + pad)
        barNode.setRenderEffect(
            RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(shader, "content"), blurred
            )
        )
        val behind = barNode.beginRecording()
        behind.translate(pad - segment.left, pad - top)
        behind.concat(matrix)
        if (node.hasDisplayList()) behind.drawRenderNode(node)
        barNode.endRecording()

        barClip.setPosition(0, 0, w, h)
        barClip.setOutline(Outline().apply { setRoundRect(0, 0, w, h, radius) })
        barClip.setClipToOutline(true)
        val clipped = barClip.beginRecording()
        clipped.drawRenderNode(barNode)
        clipped.drawColor(surface)
        // A thin edge that appears as the drop lifts, so there is a line to see bending.
        barEdge.strokeWidth = 2.4f * dp // half is cut off by the outline
        barEdge.color = Color.argb((110 * lift).toInt(), 255, 255, 255)
        clipped.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, barEdge)
        barClip.endRecording()

        val save = canvas.save()
        // Smaller inside the lifted drop (like the track in LiquidToggle): its edges no longer
        // continue the dock outside, which makes the glass visible even when it stands still.
        canvas.scale(1f, 1f - 0.16f * lift, segment.centerX(), segment.centerY())
        canvas.translate(segment.left, top)
        canvas.drawRenderNode(barClip)
        canvas.restoreToCount(save)
    }

    /**
     * Draws a view's content without any glass background, which is blurred. The droplet must
     * show a sharp picture. View.draw reuses cached background display lists, so glass views
     * have to be walked by hand.
     */
    private fun drawSharp(canvas: Canvas, view: View, itemScale: Float) {
        if (view.isClickable && view !== rootRef.get()) {
            canvas.scale(itemScale, itemScale, view.width / 2f, view.height / 2f)
        }
        if (view !is ViewGroup && !hasGlass(view)) {
            view.draw(canvas)
            return
        }
        if (view.background !is GlassBackgroundDrawable) view.background?.draw(canvas)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                drawChild(canvas, view.getChildAt(i)) { c, v -> drawSharp(c, v, itemScale) }
            }
        }
    }

    private fun hasGlass(view: View): Boolean =
        view.background is GlassBackgroundDrawable ||
            view is ViewGroup && (0 until view.childCount).any { hasGlass(view.getChildAt(it)) }

    val decorView: View? get() = rootRef.get()?.rootView

    companion object {
        private val all = WeakHashMap<View, Backdrop>()

        fun of(root: View): Backdrop = all.getOrPut(root) {
            Backdrop(root).also { backdrop ->
                root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = backdrop.observe()
                    override fun onViewDetachedFromWindow(v: View) = backdrop.stop()
                })
                if (root.isAttachedToWindow) backdrop.observe()
            }
        }
    }
}
