package com.samglass.xposed

import android.graphics.Canvas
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

    /** The backdrop plus the capsule's own content, in root coordinates. Used by the droplet. */
    fun drawScene(
        canvas: Canvas, root: ViewGroup, surface: Int, tint: Paint, itemScale: Float,
        blurNode: RenderNode, blur: Float
    ) {
        val decor = root.rootView
        val toRoot = Matrix()
        val toGlobal = Matrix().also { root.transformMatrixToGlobal(it) }
        if (!toGlobal.invert(toRoot)) return
        val matrix = Matrix().also { decor.transformMatrixToGlobal(it) }
        matrix.postConcat(toRoot)
        // At rest the selection is frosted, a lifted droplet is perfectly clear.
        // Only what is behind the capsule is blurred, never its icons.
        blurNode.setPosition(0, 0, root.width, root.height)
        blurNode.setRenderEffect(
            if (blur < 0.5f) null
            else RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)
        )
        val behind = blurNode.beginRecording()
        behind.concat(matrix)
        if (node.hasDisplayList()) behind.drawRenderNode(node)
        blurNode.endRecording()
        canvas.drawRenderNode(blurNode)
        // The dock itself, so the droplet shows it and bends its edges.
        if (!drawDock(canvas, root)) canvas.drawColor(surface)
        // Accent colored icons and labels, magnified like the original tabs.
        canvas.saveLayer(null, tint)
        drawSharp(canvas, root, itemScale)
        canvas.restore()
    }

    private fun drawDock(canvas: Canvas, root: ViewGroup): Boolean {
        val toRoot = Matrix()
        val rootToGlobal = Matrix().also { root.transformMatrixToGlobal(it) }
        if (!rootToGlobal.invert(toRoot)) return false
        var drawn = false
        for (segment in FloatingRoots.segments(root)) {
            val glass = segment.background as? GlassBackgroundDrawable ?: continue
            val matrix = Matrix().also { segment.transformMatrixToGlobal(it) }
            matrix.postConcat(toRoot)
            val save = canvas.save()
            canvas.concat(matrix)
            if (glass.copyTo(canvas)) drawn = true
            canvas.restoreToCount(save)
        }
        return drawn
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
