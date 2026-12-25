package com.samglass.xposed

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import java.util.WeakHashMap

/**
 * One shared backdrop capture per FloatingGroupLayout instance, refreshed via
 * an OnPreDrawListener - i.e. BEFORE the real frame is drawn, not from inside
 * the capsule's own draw() call. That separation is what avoids the flicker
 * we saw earlier: toggling the real capsule's visibility while it is itself
 * mid-draw (as part of the live frame) is unsafe and intermittently visible;
 * doing it in a dedicated pre-draw pass, fully resolved before the real frame
 * proceeds, is not.
 *
 * Capture is throttled (MIN_CAPTURE_INTERVAL_MS) because re-rendering the
 * whole screen behind the bar into a bitmap every single frame is expensive
 * enough to cause visible jank on scrolling lists; capturing at ~30fps
 * instead of 60fps trades a little staleness during fast scrolling for a
 * much smaller per-frame cost.
 */
object BackdropCache {

    private const val MIN_CAPTURE_INTERVAL_MS = 33L

    private class Entry(
        var bitmap: Bitmap?,
        var canvas: Canvas?,
        var windowX: Int = 0,
        var windowY: Int = 0,
        var lastCaptureAt: Long = 0L
    )

    private val entries = WeakHashMap<View, Entry>()
    private val listenersAttached = WeakHashMap<View, ViewTreeObserver.OnPreDrawListener>()

    /** Call once per FloatingGroupLayout instance (HookEntry guards this). */
    fun attach(floatingRoot: View) {
        if (listenersAttached.containsKey(floatingRoot)) return

        val listener = ViewTreeObserver.OnPreDrawListener {
            try {
                capture(floatingRoot)
            } catch (t: Throwable) {
                log("capture failed: $t")
            }
            true
        }
        floatingRoot.viewTreeObserver.addOnPreDrawListener(listener)
        listenersAttached[floatingRoot] = listener
    }

    private fun capture(floatingRoot: View) {
        val w = floatingRoot.width
        val h = floatingRoot.height
        if (w <= 0 || h <= 0) return

        val entry = entries.getOrPut(floatingRoot) { Entry(null, null) }

        val now = SystemClock.uptimeMillis()
        if (entry.bitmap != null && now - entry.lastCaptureAt < MIN_CAPTURE_INTERVAL_MS) {
            // Too soon since the last capture: reuse what we already have
            // this frame rather than paying for another full redraw.
            return
        }

        if (entry.bitmap?.width != w || entry.bitmap?.height != h) {
            entry.bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            entry.canvas = Canvas(entry.bitmap!!)
        }
        val bmp = entry.bitmap ?: return
        val canvas = entry.canvas ?: return

        val decor = floatingRoot.rootView
        val rootLoc = IntArray(2)
        floatingRoot.getLocationInWindow(rootLoc)
        val decorLoc = IntArray(2)
        decor.getLocationInWindow(decorLoc)
        entry.windowX = rootLoc[0]
        entry.windowY = rootLoc[1]

        val offsetX = rootLoc[0] - decorLoc[0]
        val offsetY = rootLoc[1] - decorLoc[1]

        val prevVisibility = floatingRoot.visibility
        floatingRoot.visibility = View.INVISIBLE
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            canvas.save()
            canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
            decor.draw(canvas)
            canvas.restore()
            entry.lastCaptureAt = now
        } finally {
            floatingRoot.visibility = prevVisibility
        }
    }

    /**
     * Returns the shared bitmap for this floatingRoot, plus the window
     * offset (segment left/top in window coords) the caller should subtract
     * to find its own sub-rect inside that bitmap.
     */
    fun bitmapFor(floatingRoot: View): Pair<Bitmap, IntArray>? {
        val entry = entries[floatingRoot] ?: return null
        val bmp = entry.bitmap ?: return null
        return bmp to intArrayOf(entry.windowX, entry.windowY)
    }

    private fun log(message: String) {
        de.robv.android.xposed.XposedBridge.log("[SamGlass/Backdrop] $message")
    }
}
