package com.samglass.xposed

import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.HorizontalScrollView
import android.view.animation.PathInterpolator
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

private const val SETTLE_MS = 400L

/** How much the lifted drop grows (the original: 78/56). */
private const val PRESSED_SCALE = 1.6f
private const val GIVE_UP_MS = 1500L

private class Moved(
    val view: View, val x: Float, val y: Float, val pivotX: Float, val pivotY: Float
)

private const val GLOW_SHADER = """
uniform float2 size;
layout(color) uniform half4 color;
uniform float radius;
uniform float2 position;

half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = smoothstep(radius, radius * 0.5, dist);
    return half4(color.rgb * color.a, color.a) * intensity;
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
    private val clip = RenderNode("SamGlassDropletClip")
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
    private val drag = DampedDrag(0f, 0f..1f, PRESSED_SCALE) { onFrame() }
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
    private var shown = false
    private var releasedAt = 0L
    private var hopping = false
    private var hopFrom: View? = null
    private var hopTo: View? = null
    private val unhide = mutableListOf<() -> Unit>()
    private var expected: View? = null
    private var downItem: View? = null
    private var bare = false
    private var shiftX = 0f
    private var shiftY = 0f
    private var stretchX = 1f
    private var stretchY = 1f
    private var scrollable = false
    private val moved = mutableListOf<Moved>()
    private var observer: ViewTreeObserver? = null
    private val silenced = WeakHashMap<Drawable, Boolean>()
    private val hidden = mutableListOf<() -> Unit>()

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        val root = rootRef.get()
        if (root != null) {
            if (tabs) {
                root.clipChildren = false
                unclip(root)
            }
            if (!pressed && !hopping) {
                // Sizes are final only now, after Samsung has placed its segments.
                FloatingRoots.glassOwnPill(root)
                FloatingRoots.removeSecondPills(root)
                report(root)
                refresh(root)
            }
            if (tabs && !hopping) recordScene()
        }
        true
    }

    init {
        // The droplet is a value in a weak map: drop child views so the screen can be freed.
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = attach()
            override fun onViewDetachedFromWindow(v: View) {
                if (running) finish()
        if (hopping) endHop()
        hopTo = null
                remove()
                if (hopping) endHop()
                hopTo = null
                hopFrom = null
                items = emptyList()
                expected = null
                restore()
                downTarget = null
                observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
                observer = null
            }
        })
    }

    /** Called after every layout: a tab bar shows its droplet all the time. */
    fun attach() {
        val root = rootRef.get() ?: return
        if (observer?.isAlive == true && observer === root.viewTreeObserver) return
        observer = root.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
    }

    private var reportAt = 0L

    /** Logs the bar once, two seconds after it appeared. */
    private fun report(root: ViewGroup) {
        val now = SystemClock.uptimeMillis()
        if (reportAt == 0L) {
            reportAt = now + 2000
            root.postDelayed({ root.invalidate() }, 2100)
        }
        if (dumped || now < reportAt || root.width == 0) return
        XposedBridge.log(
            "[SamGlass] bar ${root.javaClass.simpleName} segments=" +
                FloatingRoots.segments(root).joinToString { "${it.width}x${it.height}" }
        )
        dump(root)
    }

    /** Finds the selected tab and keeps the resting droplet on it. */
    private fun refresh(root: ViewGroup) {
        val selected = firstView(root) { it !== root && it.isSelected && it.isClickable }
        val group = selected?.parent as? ViewGroup
        items = if (group == null) emptyList() else (0 until group.childCount)
            .map { group.getChildAt(it) }
            .filter { it.isClickable && it.visibility == View.VISIBLE }
        if (selected == null && tabs) return // happens while the app switches pages
        if (selected == null || items.size < 2 || scrolls(group, root) ||
            !selected.isShown || inUpperHalf(selected)
        ) {
            if (tabs) remove()
            return
        }
        val area = RectF().also { rectOf(root, selected, it) }
        val glass = find(root, area.centerX(), area.centerY()) {
            it.background is GlassBackgroundDrawable
        } ?: return
        rectOf(root, glass, segment)
        tabs = true
        hideSelection(root)
        setBounds(0, 0, root.width, root.height)
        val x = centerOf(root, selected)
        restAt(x)
        if (!shown) {
            show(root)
            drag.range = range(root)
            drag.snap(x)
            recordScene()
        } else {
            // The app may switch late: do not travel back to the old tab meanwhile.
            val waited = SystemClock.uptimeMillis() - releasedAt
            if (selected === expected) expected = null
            if (expected == null && waited > SETTLE_MS || waited > GIVE_UP_MS) {
                expected = null
                drag.range = range(root)
                if (abs(drag.target - x) > 1f) {
                    running = true
                    drag.update(x) // slide without lifting, a second lift looks like a jump
                }
            }
        }
    }

    /** Like the original: a tab wide and 4dp inside the bar. */
    private fun restAt(center: Float) {
        val inset = 4f * dp
        val half = (segment.width() - inset * 2) / items.size.coerceAtLeast(1) / 2f
        rest.set(center - half, segment.top + inset, center + half, segment.bottom - inset)
    }

    private fun centerOf(root: ViewGroup, item: View): Float {
        val x = RectF().also { rectOf(root, item, it) }.centerX()
        val inset = 4f * dp
        val half = (segment.width() - inset * 2) / items.size.coerceAtLeast(1) / 2f
        val min = segment.left + inset + half
        return x.coerceIn(min, maxOf(min, segment.right - inset - half))
    }

    private fun range(root: ViewGroup): ClosedFloatingPointRange<Float> {
        val centers = items.map { centerOf(root, it) }
        return centers.min()..centers.max()
    }

    private fun show(root: ViewGroup) {
        if (shown) return
        shown = true
        // Let the capsule and the droplet grow past their parents.
        root.clipChildren = false
        unclip(root)
        setBounds(0, 0, root.width, root.height)
        root.overlay.add(this)
        root.invalidate()
    }

    private fun remove() {
        tabs = false
        shown = false
        rootRef.get()?.overlay?.remove(this)
    }

    fun onTouch(event: MotionEvent) {
        val root = rootRef.get() ?: return
        if (hopTo != null && event.actionMasked != MotionEvent.ACTION_DOWN) {
            tapStrip(root, event)
            return
        }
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
                    val item = if (dragging) nearest(drag.target) else downItem
                    // The item that was pressed clicks by itself if the finger is still on it.
                    if (dragging && item !== downTarget) item?.performClick()
                    // A tap beside the items changes nothing: go back to the selection.
                    val x = item?.let { centerOf(root, it) } ?: rest.centerX()
                    drag.update(x)
                    expected = item
                    releasedAt = SystemClock.uptimeMillis()
                    // If the app did not switch after all, come back to what it selected.
                    root.postDelayed({ root.invalidate() }, SETTLE_MS + 50)
                    root.postDelayed({ root.invalidate() }, GIVE_UP_MS + 50)
                }
                release()
            }
            MotionEvent.ACTION_CANCEL -> if (pressed) {
                // A tap the app takes over still ends on the tapped tab.
                val item = downItem
                if (tabs && !dragging && item != null) {
                    drag.update(centerOf(root, item))
                    expected = item
                    releasedAt = SystemClock.uptimeMillis()
                    root.postDelayed({ root.invalidate() }, GIVE_UP_MS + 50)
                } else if (tabs) {
                    drag.update(rest.centerX())
                }
                release()
            }
        }
    }

    /** A small icon button at the top of the screen that has no glass behind it. */
    private fun bareButton(root: ViewGroup, x: Float, y: Float): View? {
        val button = clickableAt(root, x, y) ?: return null
        val small = button.width <= 80f * dp && button.height <= 80f * dp
        return button.takeIf { small && inUpperHalf(it) }
    }

    private fun down(root: ViewGroup, event: MotionEvent) {
        val glass = find(root, event.x, event.y) { it.background is GlassBackgroundDrawable }
        val found = glass ?: bareButton(root, event.x, event.y) ?: return
        bare = glass == null
        if (running) finish()
        dump(root)
        refresh(root)
        segment.set(boundsIn(root, found))

        downX = event.x
        downRawX = event.rawX
        downRawY = event.rawY
        lastRawX = event.rawX
        touchX = event.x
        touchY = event.y
        // A scrolling tab strip scrolls; on a tap the droplet hops to the tapped tab.
        if (isStrip(root) || isTopTabs(root)) {
            downRawX = event.rawX
            downRawY = event.rawY
            prepareHop(root, event.x, event.y)
            return
        }
        downTarget = items.firstOrNull { boundsIn(root, it).contains(event.x, event.y) }
            ?: clickableAt(root, event.x, event.y)
        downItem = downTarget?.takeIf { it in items }
        dragging = false
        pressed = true
        running = true
        panel.snap(0f)
        press.snap(0f)
        dx.snap(0f)
        dy.snap(0f)
        show(root)

        if (tabs) {
            root.pivotX = segment.centerX()
            root.pivotY = segment.centerY()
            drag.press()
            downTarget?.takeIf { it in items }?.let { drag.update(centerOf(root, it)) }
        } else {
            // The buttons may live outside the glass container, so look around it too.
            // One segment: move the whole container, so its layers cannot come apart.
            // Several (back arrow and menu): move only what lies on the touched one.
            if (!bare && separateSegments(root) < 2) {
                moveWhole(root)
            } else {
                collect(root.rootView, root)
            }
            XposedBridge.log("[SamGlass] press moves: " + moved.joinToString {
                it.view.javaClass.simpleName + " " + it.view.width + "x" + it.view.height
            })
            press.target = 1f
        }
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
        return items.minByOrNull { abs(centerOf(root, it) - x) }
    }

    private fun onFrame() {
        val root = rootRef.get() ?: return
        if (!running) return
        if (hopping) {
            followHop(root)
            return
        }
        if (tabs) transformBar(root) else transformButton()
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

    /** The stretch of LiquidButton, applied to the touched segment and what is on it. */
    private fun transformButton() {
        val w = segment.width()
        val h = segment.height()
        if (w <= 0f || h <= 0f) return
        val scale = 1f + 4f * dp / h * press.value
        val max = minOf(w, h)
        shiftX = max * tanh(0.05f * dx.value / max)
        shiftY = max * tanh(0.05f * dy.value / max)
        val amount = 4f * dp / h
        val angle = atan2(dy.value, dx.value)
        val size = maxOf(w, h)
        stretchX = scale + amount * abs(cos(angle) * dx.value / size) * (w / h).coerceAtMost(1f)
        stretchY = scale + amount * abs(sin(angle) * dy.value / size) * (h / w).coerceAtMost(1f)
        for (part in moved) {
            part.view.scaleX = stretchX
            part.view.scaleY = stretchY
            part.view.translationX = part.x + shiftX
            part.view.translationY = part.y + shiftY
        }
    }

    /** The views lying on the segment: its glass, its buttons, but not its neighbours. */
    private fun collect(view: View, root: ViewGroup) {
        if (view.visibility != View.VISIBLE || view.width == 0) return
        // Scrolling content passes under the capsule and is not part of it.
        val name = view.javaClass.name
        if (name.contains("RecyclerView") || name.contains("ScrollView")) return
        if (view is HorizontalScrollView) return
        val area = boundsIn(root, view)
        // Icons and menu items are often a bit taller than the glass under them.
        val slack = 4f * dp
        val inside = segment.contains(area.centerX(), area.centerY()) &&
            area.width() <= segment.width() + slack && area.height() <= segment.height() * 1.7f
        if (inside) {
            moved.add(Moved(view, view.translationX, view.translationY, view.pivotX, view.pivotY))
            view.pivotX = segment.centerX() - area.left
            view.pivotY = segment.centerY() - area.top
            unclip(view)
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) collect(view.getChildAt(i), root)
        }
    }

    private fun separateSegments(root: ViewGroup): Int {
        val areas = mutableListOf<RectF>()
        for (segment in FloatingRoots.segments(root)) {
            val area = boundsIn(root, segment)
            if (areas.none { RectF.intersects(it, area) }) areas.add(area)
        }
        return areas.size
    }

    private fun moveWhole(root: View) {
        moved.add(Moved(root, root.translationX, root.translationY, root.pivotX, root.pivotY))
        unclip(root)
        forEachView(root) { if (it is ViewGroup) it.clipChildren = false }
        root.pivotX = segment.centerX()
        root.pivotY = segment.centerY()
    }

    private fun unclip(view: View) {
        var parent = view.parent
        while (parent is ViewGroup) {
            parent.clipChildren = false
            parent.clipToPadding = false
            parent = parent.parent
        }
    }

    /** Where a view is, in the coordinates of the glass container. */
    private fun boundsIn(root: View, view: View): RectF {
        val own = IntArray(2).also { view.getLocationInWindow(it) }
        val base = IntArray(2).also { root.getLocationInWindow(it) }
        val left = (own[0] - base[0]).toFloat()
        val top = (own[1] - base[1]).toFloat()
        return RectF(left, top, left + view.width, top + view.height)
    }

    private fun restore() {
        for (part in moved) {
            part.view.scaleX = 1f
            part.view.scaleY = 1f
            part.view.translationX = part.x
            part.view.translationY = part.y
            part.view.pivotX = part.pivotX
            part.view.pivotY = part.pivotY
        }
        moved.clear()
        shiftX = 0f
        shiftY = 0f
        stretchX = 1f
        stretchY = 1f
    }

    /** True if the touched segment holds tabs that scroll sideways. */
    private fun isStrip(root: ViewGroup): Boolean =
        firstView(root.rootView) {
            // Tab bars are often scroll views too: only one that really scrolls counts.
            (it.canScrollHorizontally(1) || it.canScrollHorizontally(-1)) &&
                // Only something as small as the segment, not the pages behind it.
                it.height <= segment.height() * 1.7f && it.width <= segment.width() * 1.2f &&
                RectF.intersects(boundsIn(root, it), segment)
        } != null

    private fun inUpperHalf(view: View): Boolean {
        val at = IntArray(2).also { view.getLocationInWindow(it) }
        return at[1] + view.height / 2 < view.rootView.height / 2
    }

    /** Tabs at the top of the screen: the app's own pill stays, a ring hops on tap. */
    private fun isTopTabs(root: ViewGroup): Boolean =
        firstView(root.rootView) {
            it.isSelected && it.isClickable && it.isShown && inUpperHalf(it) &&
                boundsIn(root, it).let { b -> segment.contains(b.centerX(), b.centerY()) }
        } != null

    private fun scrolls(group: View?, root: View): Boolean {
        var view = group
        while (view != null) {
            if (view.canScrollHorizontally(1) || view.canScrollHorizontally(-1)) {
                scrollable = true
                return true
            }
            if (view === root) break
            view = view.parent as? View
        }
        scrollable = false
        return false
    }

    private fun prepareHop(root: ViewGroup, x: Float, y: Float) {
        val from = firstView(root.rootView) {
            it !== root && it.isSelected && it.isClickable &&
                boundsIn(root, it).let { b -> segment.contains(b.centerX(), b.centerY()) }
        } ?: return
        val group = from.parent as? ViewGroup ?: return
        val to = (0 until group.childCount).map { group.getChildAt(it) }
            .firstOrNull { it.isClickable && boundsIn(root, it).contains(x, y) } ?: return
        if (to === from) return
        hopFrom = from
        hopTo = to
    }

    private fun tapStrip(root: ViewGroup, event: MotionEvent) {
        val moved = abs(event.rawX - downRawX) > slop || abs(event.rawY - downRawY) > slop
        if (moved || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            hopTo = null // the finger is scrolling the strip
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            startHop(root)
        }
    }

    private fun startHop(root: ViewGroup) {
        val from = hopFrom ?: return
        val to = hopTo ?: return
        val start = boundsIn(root, from)
        val end = boundsIn(root, to)
        hopping = true
        running = true
        tabs = true
        items = listOf(from, to)
        rest.set(end.left, segment.top + 4f * dp, end.right, segment.bottom - 4f * dp)
        show(root)
        drag.range = minOf(start.centerX(), end.centerX()) - root.width..
            maxOf(start.centerX(), end.centerX()) + root.width
        drag.snap(start.centerX())
        drag.press()
        drag.update(end.centerX())
        drag.release()
    }

    private fun followHop(root: ViewGroup) {
        val to = hopTo ?: return
        // The strip may scroll the tapped tab into the middle meanwhile.
        val end = boundsIn(root, to)
        rest.set(end.left, rest.top, end.right, rest.bottom)
        if (abs(drag.target - end.centerX()) > 1f) drag.update(end.centerX())
        invalidateSelf()
        if (drag.pressProgress < 0.01f && abs(drag.value - drag.target) < 0.5f) endHop()
    }

    private fun endHop() {
        hopping = false
        running = false
        hopTo = null
        hopFrom = null
        unhide.forEach { it() }
        unhide.clear()
        remove()
    }

    private fun finish() {
        running = false
        pressed = false
        ticker.stop()
        val root = rootRef.get() ?: return
        // Tab bars keep their own vertical position (some slide away on scroll).
        if (tabs) {
            root.scaleX = 1f
            root.scaleY = 1f
            root.translationX = 0f
        }
        restore()
        // The tab bar droplet stays as the selection, button effects go away.
        if (tabs) {
            invalidateSelf()
        } else {
            shown = false
            root.overlay.remove(this)
        }
    }

    /** Hides the app's own grey selection for good: the droplet replaces it. */
    private fun hideSelection(root: ViewGroup) {
        forEachView(root) { view ->
            if (idName(view).contains("indicator") && view.alpha != 0f) view.alpha = 0f
            if (isPill(view, root) && view.alpha != 0f) {
                view.alpha = 0f
                XposedBridge.log("[SamGlass] hid the app's pill: ${view.javaClass.name}")
            }
            val background = view.background
            if (view.isClickable && view !== root && background != null &&
                background !is GlassBackgroundDrawable && silenced[background] == null
            ) {
                val own = background.mutate()
                own.alpha = 0
                silenced[background] = true
                silenced[own] = true
            }
        }
    }

    /** An empty box about the size of a tab: the selection the app slides around itself. */
    private fun isPill(view: View, root: View): Boolean {
        if (view === root || view.isClickable || view.background is GlassBackgroundDrawable) {
            return false
        }
        if (view.background == null || Layers.hasContent(view)) return false
        val tab = segment.width() / items.size.coerceAtLeast(1)
        return view.width >= tab * 0.5f && view.width <= tab * 1.4f &&
            view.height >= segment.height() * 0.45f && view.height <= segment.height()
    }

    private fun recordScene() {
        val root = rootRef.get() ?: return
        if (root.width <= 0 || root.height <= 0) return
        scene.setPosition(0, 0, root.width, root.height)
        val canvas = scene.beginRecording()
        try {
            val surface = if (night) 0x66121212 else 0x66FAFAFA
            val p = drag.pressProgress.coerceIn(0f, 1f)
            Backdrop.of(root).drawScene(
                canvas, root, segment, if (night) 0x66242424 else 0x66F7F7F7, tint,
                1f + 0.1f * p, p
            ) { bar -> drawGlow(bar, p, touchX, touchY, 4f * dp) }
        } finally {
            scene.endRecording()
        }
    }

    override fun draw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated) return
        if (hopping) {
            drawRing(canvas)
        } else if (tabs) {
            // On the dock first: the drop then covers it with its own bent copy.
            drawGlow(canvas, drag.pressProgress, touchX, touchY)
            drawDroplet(canvas)
        } else {
            val save = canvas.save()
            if (moved.none { it.view === rootRef.get() }) {
                canvas.translate(shiftX, shiftY)
                canvas.scale(stretchX, stretchY, segment.centerX(), segment.centerY())
            }
            drawGlow(canvas, press.value, touchX, touchY)
            canvas.restoreToCount(save)
        }
    }

    private fun drawRing(canvas: Canvas) {
        val p = drag.pressProgress.coerceIn(0f, 1f)
        val w = rest.width() * drag.scaleX
        val h = rest.height() * drag.scaleY
        val left = drag.value - w / 2f
        val top = rest.centerY() - h / 2f
        val radius = minOf(w, h) / 2f
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((28 * p).toInt(), 255, 255, 255)
        canvas.drawRoundRect(left, top, left + w, top + h, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * dp
        paint.color = Color.argb((170 * p).toInt(), 255, 255, 255)
        canvas.drawRoundRect(left, top, left + w, top + h, radius, radius, paint)
    }

    /** InteractiveHighlight: a faint flash and a soft light at the finger. */
    private fun drawGlow(
        canvas: Canvas, progress: Float, px: Float, py: Float, inset: Float = 0f
    ) {
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0f) return
        val w = segment.width()
        val h = segment.height() - inset * 2f // the hidden bar is lower than the dock
        val radius = minOf(w, h) / 2f
        val save = canvas.save()
        canvas.translate(segment.left, segment.top + inset)
        paint.style = Paint.Style.FILL
        paint.blendMode = BlendMode.PLUS
        paint.shader = null
        paint.color = Color.argb((0.11f * p * 255).toInt(), 255, 255, 255)
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, paint)
        glowShader.setFloatUniform("size", w, h)
        glowShader.setColorUniform("color", Color.argb((0.24f * p * 255).toInt(), 255, 255, 255))
        glowShader.setFloatUniform("radius", minOf(w, h) * 1.5f)
        glowShader.setFloatUniform(
            "position", (px - segment.left).coerceIn(0f, w), (py - segment.top - inset).coerceIn(0f, h)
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
        // KernelSU: the lens works on the resting size, then the whole layer is scaled.
        val sx = drag.scaleX / (1f - (v * 0.75f).coerceIn(-0.2f, 0.2f))
        val sy = drag.scaleY * (1f - (v * 0.25f).coerceIn(-0.2f, 0.2f))
        val bw = rest.width().toInt()
        val bh = rest.height().toInt()
        if (bw < 2 || bh < 2 || sx <= 0f || sy <= 0f) return
        val cx = drag.value
        val cy = rest.centerY()
        val w = (bw * sx).toInt()
        val h = (bh * sy).toInt()
        val left = (cx - w / 2f).toInt()
        val top = (cy - h / 2f).toInt()
        val radius = minOf(w, h) / 2f
        val baseRadius = minOf(bw, bh) / 2f
        shape.rewind()
        shape.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)

        // lens(10dp * p, 14dp * p, depthEffect = true, chromaticAberration = 0.5)
        val pad = kotlin.math.ceil(14f * dp * p).toInt()
        lensShader.setFloatUniform("size", bw.toFloat(), bh.toFloat())
        lensShader.setFloatUniform("offset", -pad.toFloat(), -pad.toFloat())
        lensShader.setFloatUniform("cornerRadii", baseRadius, baseRadius, baseRadius, baseRadius)
        lensShader.setFloatUniform("refractionHeight", (10f * dp * p).coerceAtLeast(0.01f))
        lensShader.setFloatUniform("refractionAmount", -14f * dp * p)
        lensShader.setFloatUniform("depthEffect", 1f)
        lensShader.setFloatUniform("chromaticAberration", 0.5f)
        lens.setPosition(-pad, -pad, bw + pad, bh + pad)
        lens.setRenderEffect(RenderEffect.createRuntimeShaderEffect(lensShader, "content"))
        val content = lens.beginRecording()
        // The page and the bar stay where they are on screen while the drop is scaled.
        content.translate(pad + bw / 2f, pad + bh / 2f)
        content.scale(1f / sx, 1f / sy)
        content.translate(-cx, -cy)
        content.drawRenderNode(scene)
        lens.endRecording()

        clip.setPosition(0, 0, bw, bh)
        clip.setOutline(Outline().apply { setRoundRect(0, 0, bw, bh, baseRadius) })
        clip.setClipToOutline(true)
        clip.setPivotX(bw / 2f)
        clip.setPivotY(bh / 2f)
        clip.setScaleX(sx)
        clip.setScaleY(sy)
        val clipped = clip.beginRecording()
        clipped.drawRenderNode(lens)
        clip.endRecording()

        val save = canvas.save()
        canvas.translate(cx - bw / 2f, cy - bh / 2f)
        canvas.drawRenderNode(clip)
        canvas.restoreToCount(save)

        val overlay = canvas.save()
        canvas.translate(left.toFloat(), top.toFloat())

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
            paint.color = Color.argb((70 * p).toInt(), 255, 255, 255)
            paint.blendMode = BlendMode.PLUS
            paint.shader = rimShader
            paint.maskFilter = BlurMaskFilter(0.25f * dp, BlurMaskFilter.Blur.NORMAL)
            canvas.drawPath(shape, paint)
            paint.shader = null
            paint.maskFilter = null
            paint.blendMode = BlendMode.SRC_OVER
            canvas.restoreToCount(inside)
        }
        canvas.restoreToCount(overlay)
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
