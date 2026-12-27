package com.samglass.xposed

import android.view.View
import android.view.ViewGroup
import java.util.WeakHashMap

/** Floating containers that already have glass: nothing else in them may get a second pill. */
internal object FloatingRoots {
    private val roots = WeakHashMap<View, Boolean>()

    fun add(root: View) {
        roots[root] = true
    }

    /** True inside a floating container whose glass can be seen. */
    fun covers(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (roots.containsKey(current) && segments(current).isNotEmpty()) return true
            current = current.parent as? View
        }
        return false
    }

    /** The visible glass views of a container. */
    fun segments(root: View): List<View> {
        val found = mutableListOf<View>()
        fun walk(view: View) {
            if (view.visibility != View.VISIBLE || view.alpha == 0f) return
            if (view.background is GlassBackgroundDrawable && view.width > 0) found.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        return found
    }

    /** The content often paints its own grey pill over the segment: that one has to go. */
    fun removeSecondPills(root: ViewGroup) {
        val glass = segments(root)
        if (glass.isEmpty()) return
        fun walk(view: View) {
            if (view.visibility != View.VISIBLE) return
            val background = view.background
            if (background != null && background !is GlassBackgroundDrawable &&
                glass.any { overlaps(view, it) }
            ) {
                val left = view.paddingLeft
                val top = view.paddingTop
                val right = view.paddingRight
                val bottom = view.paddingBottom
                view.background = null
                view.setPadding(left, top, right, bottom)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
    }

    /** A pill nearly as large as the segment and lying on it. */
    private fun overlaps(view: View, segment: View): Boolean {
        if (view.width < segment.width * 0.7f || view.width > segment.width * 1.2f) return false
        if (view.height < segment.height * 0.6f || view.height > segment.height * 1.2f) return false
        val a = IntArray(2).also { view.getLocationInWindow(it) }
        val b = IntArray(2).also { segment.getLocationInWindow(it) }
        val dx = a[0] + view.width / 2 - (b[0] + segment.width / 2)
        val dy = a[1] + view.height / 2 - (b[1] + segment.height / 2)
        return kotlin.math.abs(dx) < segment.width / 4 && kotlin.math.abs(dy) < segment.height / 2
    }
}
