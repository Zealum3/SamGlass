package com.samglass.xposed

import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XposedBridge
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

    /**
     * Some bars switch the floating segments off and paint their own grey pill instead
     * (Galaxy Store's bottom bar). Then that pill gets the glass.
     */
    fun glassOwnPill(root: ViewGroup): Boolean {
        if (segments(root).isNotEmpty()) return false
        val dp = root.resources.displayMetrics.density
        fun find(view: View): View? {
            if (view.visibility != View.VISIBLE || view.alpha == 0f) return null
            val bar = view.javaClass.name.endsWith("NavigationView")
            if ((bar || view.background != null) && view.height >= 40 * dp &&
                view.height <= 90 * dp && view.width >= view.height * 2 &&
                view.width < root.rootView.width * 0.96f
            ) {
                return view
            }
            if (view !is ViewGroup) return null
            for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            return null
        }
        val pill = find(root) ?: return false
        val left = pill.paddingLeft
        val top = pill.paddingTop
        val right = pill.paddingRight
        val bottom = pill.paddingBottom
        pill.background = GlassBackgroundDrawable(pill, root)
        pill.setPadding(left, top, right, bottom)
        SamsungBlur.protect(pill)
        add(root)
        XposedBridge.log("[SamGlass] own pill got glass: ${pill.javaClass.name} ${pill.width}x${pill.height}")
        return true
    }

    /** The content often paints its own grey pill over the segment: that one has to go. */
    fun removeSecondPills(root: ViewGroup) {
        val glass = segments(root)
        if (glass.isEmpty()) return
        fun walk(view: View) {
            if (view.visibility != View.VISIBLE || view in glass) return
            val name = view.javaClass.name
            // List rows scroll under the bar and are not part of it.
            if (name.contains("RecyclerView") || name.contains("ScrollView")) return
            val foreign = view.background !is GlassBackgroundDrawable || SearchGlass.made(view)
            if (foreign && glass.any { overlaps(view, it) }) SamsungBlur.silence(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        // The second pill can be a neighbour of the container, so look at the whole window.
        walk(root.rootView)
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
