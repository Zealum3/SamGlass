package com.samglass.xposed

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.sqrt

/** Same parameters as Compose spring(dampingRatio, stiffness). */
internal class Spring(
    damping: Float,
    private val stiffness: Float,
    initial: Float = 0f,
    private val threshold: Float = 0.001f
) {
    private val friction = 2f * damping * sqrt(stiffness)
    var value = initial
        private set
    var velocity = 0f
        private set
    var target = initial

    fun snap(to: Float) {
        value = to
        target = to
        velocity = 0f
    }

    fun step(dt: Float) {
        var left = dt
        while (left > 0f) {
            val h = minOf(left, 0.002f)
            velocity += (stiffness * (target - value) - friction * velocity) * h
            value += velocity * h
            left -= h
        }
        if (abs(target - value) < threshold && abs(velocity) < threshold * 20f) snap(target)
    }

    val settled get() = value == target && velocity == 0f
}

/** Calls [onFrame] every frame until it returns false. */
internal class Ticker(private val onFrame: (dt: Float) -> Boolean) : Choreographer.FrameCallback {
    private var running = false
    private var last = 0L

    fun start() {
        if (running) return
        running = true
        last = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (last == 0L) 0.008f else ((frameTimeNanos - last) / 1e9f).coerceAtMost(0.032f)
        last = frameTimeNanos
        if (onFrame(dt)) Choreographer.getInstance().postFrameCallback(this) else running = false
    }
}

/** Port of the catalog's DampedDragAnimation. */
internal class DampedDrag(
    initial: Float,
    var range: ClosedFloatingPointRange<Float>,
    private val pressedScale: Float,
    private val onChange: (DampedDrag) -> Unit
) {
    private val valueSpring = Spring(1f, 1000f, initial)
    private val velocitySpring = Spring(0.5f, 300f, 0f, 0.01f)
    private val press = Spring(1f, 1000f)
    private val sx = Spring(0.6f, 250f, 1f)
    private val sy = Spring(0.7f, 250f, 1f)
    private var releasing = false

    val value get() = valueSpring.value
    val target get() = valueSpring.target
    val velocity get() = velocitySpring.value
    val pressProgress get() = press.value
    val scaleX get() = sx.value
    val scaleY get() = sy.value
    private val span get() = (range.endInclusive - range.start).coerceAtLeast(1e-6f)
    val progress get() = (value - range.start) / span

    private val ticker = Ticker { dt ->
        valueSpring.step(dt)
        velocitySpring.target = valueSpring.velocity / span
        velocitySpring.step(dt)
        // Like the original: let go only once the value has almost arrived.
        if (releasing && abs(value - target) < span * 0.025f) {
            releasing = false
            press.target = 0f
            sx.target = 1f
            sy.target = 1f
        }
        press.step(dt)
        sx.step(dt)
        sy.step(dt)
        onChange(this)
        releasing || !(valueSpring.settled && velocitySpring.settled &&
            press.settled && sx.settled && sy.settled)
    }

    fun press() {
        releasing = false
        press.target = 1f
        sx.target = pressedScale
        sy.target = pressedScale
        ticker.start()
    }

    fun release() {
        releasing = true
        ticker.start()
    }

    fun update(to: Float) {
        valueSpring.target = to.coerceIn(range)
        ticker.start()
    }

    fun animateTo(to: Float) {
        press()
        update(to)
        release()
    }

    fun snap(to: Float) {
        valueSpring.snap(to.coerceIn(range))
        onChange(this)
    }
}
