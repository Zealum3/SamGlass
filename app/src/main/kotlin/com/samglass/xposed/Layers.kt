package com.samglass.xposed

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/** A view background is drawn over everything that comes before the view. */
internal object Layers {

    /**
     * The view that should carry the glass instead of [view]: [view] itself if it covers no
     * text or icons, otherwise the covered container or the parent, or null if neither fits.
     */
    fun hostFor(view: View): View? {
        val parent = view.parent as? ViewGroup ?: return view
        val area = Rect(view.left, view.top, view.right, view.bottom)
        for (i in 0 until parent.indexOfChild(view)) {
            val sibling = parent.getChildAt(i)
            if (sibling.visibility != View.VISIBLE || sibling.z > view.z) continue
            if (!Rect.intersects(area, Rect(sibling.left, sibling.top, sibling.right, sibling.bottom))) {
                continue
            }
            // Big siblings are the screen content behind the capsule.
            if (sibling.height > view.height * 1.3f || sibling.width > view.width * 1.15f) continue
            if (!hasContent(sibling)) continue
            return when {
                sibling.width >= view.width * 0.8f -> sibling
                parent.width <= view.width * 1.15f && parent.height <= view.height * 1.3f -> parent
                else -> null
            }
        }
        return view
    }

    fun hasContent(view: View): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view is TextView && (view.text.isNotEmpty() || !view.hint.isNullOrEmpty())) return true
        if (view is ImageView && view.drawable != null) return true
        return view is ViewGroup && (0 until view.childCount).any { hasContent(view.getChildAt(it)) }
    }
}
