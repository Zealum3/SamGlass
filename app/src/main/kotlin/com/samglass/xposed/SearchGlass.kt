package com.samglass.xposed

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/**
 * Makes the search pill at the bottom of Settings, My Files and the launcher glass.
 * Class names differ between these apps, so the pill is recognised by what it looks like:
 * a wide, low view near the bottom, with its own background and a "search" label inside.
 */
@RequiresApi(31)
internal object SearchGlass {
    val PACKAGES = setOf(
        "com.android.settings",
        "com.sec.android.app.myfiles",
        "com.sec.android.app.launcher"
    )
    private val LABELS = listOf("поиск", "search", "искать")
    private val watched = WeakHashMap<View, Boolean>()

    fun hook() {
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onPostResume",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    watch(activity.window.decorView)
                }
            }
        )
    }

    /** The field may be created or restyled later, so every layout is checked. */
    private fun watch(decor: View) {
        if (watched.put(decor, true) != null) return
        decor.viewTreeObserver.addOnGlobalLayoutListener(
            ViewTreeObserver.OnGlobalLayoutListener {
                try {
                    apply(decor, decor)
                } catch (t: Throwable) {
                    XposedBridge.log("[SamGlass] search glass failed: $t")
                }
            }
        )
    }

    private fun apply(view: View, decor: View) {
        if (view.visibility != View.VISIBLE) return
        if (isPill(view, decor)) {
            if (view.background !is GlassBackgroundDrawable) {
                setGlass(view)
                XposedBridge.log("[SamGlass] search glass on ${view.javaClass.name}")
            }
            if (view is ViewGroup) clearInner(view, view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) apply(view.getChildAt(i), decor)
        }
    }

    private fun isPill(view: View, decor: View): Boolean {
        if (view.background == null) return false
        val dp = view.resources.displayMetrics.density
        if (view.height < 36 * dp || view.height > 76 * dp) return false
        if (view.width < decor.width * 0.5f || view.width > decor.width * 0.92f) return false
        val location = IntArray(2).also { view.getLocationInWindow(it) }
        if (location[1] + view.height / 2 < decor.height * 0.75f) return false
        return isSearch(view)
    }

    private fun isSearch(view: View): Boolean {
        val words = mutableListOf<CharSequence?>(view.contentDescription)
        if (view is TextView) {
            words.add(view.hint)
            words.add(view.text)
        }
        if (view.id != View.NO_ID) {
            words.add(runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull())
        }
        if (words.any { word -> LABELS.any { word?.contains(it, ignoreCase = true) == true } }) {
            return true
        }
        return view is ViewGroup && (0 until view.childCount).any { isSearch(view.getChildAt(it)) }
    }

    private fun setGlass(view: View) {
        val left = view.paddingLeft
        val top = view.paddingTop
        val right = view.paddingRight
        val bottom = view.paddingBottom
        view.background = GlassBackgroundDrawable(view, view)
        view.backgroundTintList = null
        view.setPadding(left, top, right, bottom)
    }

    /** Removes a second grey pill drawn by a child on top of the glass. */
    private fun clearInner(group: ViewGroup, pill: View) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.background != null && child.width >= pill.width * 0.5f &&
                child.height >= pill.height * 0.7f
            ) {
                val left = child.paddingLeft
                val top = child.paddingTop
                val right = child.paddingRight
                val bottom = child.paddingBottom
                child.background = null
                child.setPadding(left, top, right, bottom)
            }
            if (child is ViewGroup) clearInner(child, pill)
        }
    }
}
