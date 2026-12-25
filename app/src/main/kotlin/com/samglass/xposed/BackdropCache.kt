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
 * Two cheap-but-effective performance tradeoffs, since there is no public
 * View-system API to "peek" at content behind a view without re-rendering it:
 *  - Capture is throttled (MIN_CAPTURE_INTERVAL_MS): re-rendering the whole
 *    screen behind the bar every single frame is expensive enough to cause
 *    visible jank on heavier screens; capturing at ~30fps instead of 60fps
 *    trades a little staleness during fast motion for a much smaller
 *    per-frame cost.
 *  - Capture is done at CAPTURE_SCALE resolution (half-size by default) and
 *    the shader samples it with bilinear upscaling - a quarter of the pixels
 *    to rasterize, with no visible quality loss once it's going through the
 *    refraction shader anyway.
 */
object BackdropCache {

    private const val MIN_CAPTURE_INTERVAL_MS = 33L
    private const val CAPTURE_SCALE = 0.5f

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
            return
        }

        val scaledW = (w * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        val scaledH = (h * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        if (entry.bitmap?.width != scaledW || entry.bitmap?.height != scaledH) {
            entry.bitmap = Bitmap.createBitmap(scaledW, scaledH, Bitmap.Config.ARGB_8888)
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
            canvas.scale(CAPTURE_SCALE, CAPTURE_SCALE)
            canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
            decor.draw(canvas)
            canvas.restore()
            entry.lastCaptureAt = now
        } finally {
            floatingRoot.visibility = prevVisibility
        }
    }

    /**
     * Returns the shared (downscaled) bitmap for this floatingRoot, the
     * window offset (segment left/top in window coords) the caller should
     * subtract to find its own sub-rect, and the capture scale that was
     * applied (so the caller can convert full-res coordinates/sizes into
     * this bitmap's smaller pixel space).
     */
    fun bitmapFor(floatingRoot: View): Triple<Bitmap, IntArray, Float>? {
        val entry = entries[floatingRoot] ?: return null
        val bmp = entry.bitmap ?: return null
        return Triple(bmp, intArrayOf(entry.windowX, entry.windowY), CAPTURE_SCALE)
    }

    private fun log(message: String) {
        de.robv.android.xposed.XposedBridge.log("[SamGlass/Backdrop] $message")
    }
}
