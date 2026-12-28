package com.samglass.xposed

import android.app.Activity
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.AbsListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/**
 * Makes the pills at the bottom of some Samsung apps glass: search fields, the calendar's
 * "add" bar.
 * Class names differ between these apps, so the pill is recognised by what it looks like:
 * a wide, low view near the bottom, with its own background and a "search" label inside.
 */
@RequiresApi(31)
internal object SearchGlass {
    val PACKAGES = setOf(
        "com.android.settings",
        "com.sec.android.app.myfiles",
        "com.sec.android.app.launcher",
        "com.samsung.android.app.galaxyfinder",
        "com.android.settings.intelligence",
        "com.samsung.android.settings.intelligence",
        "com.samsung.android.calendar",
        "com.sec.android.app.samsungapps"
    )
    private val LABELS = listOf("поиск", "search", "искать", "добав", "add on")
    private val watched = WeakHashMap<View, Boolean>()

    private const val STORE = "com.sec.android.app.samsungapps"

    fun hook() {
        XposedBridge.log("[SamGlass] pill glass loaded")
        SamsungBlur.hook()
        if (Build.VERSION.SDK_INT >= 33) Droplets.hook()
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
        // Two seconds later the screen is filled: log it to see what the pills are made of.
        decor.postDelayed({ dump(decor, 0) }, 2000)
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
        // The floating container has its own glass under this content.
        if (FloatingRoots.covers(view)) return
        // Settings search: the grey pill is its own layer behind a transparent SearchView.
        // Known by class name, so no guessing by shape is needed.
        if (view.javaClass.name.endsWith(".VisualEffectView")) {
            if (view.width > 0 && view.background !is GlassBackgroundDrawable) {
                setGlass(view)
                XposedBridge.log("[SamGlass] search glass on ${view.javaClass.name}")
            }
            clearPlate(view)
            return
        }
        // Galaxy Store's bottom bar is a plain BottomNavigationView outside any floating layout.
        if (view.context.packageName == STORE &&
            view.javaClass.name.endsWith(".BottomNavigationView")
        ) {
            if (view is ViewGroup && view.width > 0) {
                if (view.background !is GlassBackgroundDrawable) {
                    setGlass(view)
                    XposedBridge.log("[SamGlass] glass on the store's bottom bar")
                }
                clearInner(view, view)
                if (Build.VERSION.SDK_INT >= 33) Droplets.register(view)
            }
            return
        }
        if (isPill(view, decor)) {
            if (view.background !is GlassBackgroundDrawable) {
                setGlass(view)
                XposedBridge.log("[SamGlass] search glass on ${view.javaClass.name}")
            }
            if (view is ViewGroup) {
                clearInner(view, view)
                // A pill with tabs also gets the droplet.
                if (Build.VERSION.SDK_INT >= 33) Droplets.register(view)
            }
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) apply(view.getChildAt(i), decor)
        }
    }

    /** The SearchView above the pill must not paint its own plate over the glass. */
    private fun clearPlate(pill: View) {
        val parent = pill.parent as? ViewGroup ?: return
        for (i in parent.indexOfChild(pill) + 1 until parent.childCount) {
            val sibling = parent.getChildAt(i) as? ViewGroup ?: continue
            clearInner(sibling, pill)
        }
    }

    private fun isPill(view: View, decor: View): Boolean {
        val background = view.background ?: return false
        // A ripple without layers is an invisible touch area, often lying over the text.
        if (background is RippleDrawable && background.numberOfLayers == 0) return false
        val dp = view.resources.displayMetrics.density
        if (view.height < 36 * dp || view.height > 76 * dp) return false
        if (view.width > decor.width * 0.96f) return false
        if (isInList(view)) return false
        if (view.width < decor.width * 0.5f) return false
        val location = IntArray(2).also { view.getLocationInWindow(it) }
        // With the keyboard open the field sits around the middle of the screen.
        if (location[1] + view.height / 2 < decor.height * 0.4f) return false
        // The label must be drawn above this background: inside it or in a later sibling.
        if (hasLabel(view)) return true
        val parent = view.parent as? ViewGroup ?: return false
        if (parent.height > view.height * 1.5f) return false
        return (parent.indexOfChild(view) + 1 until parent.childCount)
            .any { hasLabel(parent.getChildAt(it)) }
    }

    private fun dump(view: View, depth: Int) {
        if (view.visibility != View.VISIBLE) return
        val at = IntArray(2).also { view.getLocationInWindow(it) }
        val id = if (view.id == View.NO_ID) "" else
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        XposedBridge.log(
            "[SamGlass] ${"  ".repeat(depth)}${view.javaClass.name} id=$id " +
                "${at[0]},${at[1]} ${view.width}x${view.height} " +
                "bg=${view.background?.javaClass?.simpleName} click=${view.isClickable}"
        )
        // Lists are skipped: their rows would flood the log.
        if (view is ViewGroup && !view.javaClass.name.contains("RecyclerView")) {
            for (i in 0 until view.childCount) dump(view.getChildAt(i), depth + 1)
        }
    }

    /** Settings rows such as "search field on the home screen" must stay as they are. */
    private fun isInList(view: View): Boolean {
        var parent = view.parent
        while (parent is View) {
            val name = parent.javaClass.name
            if (parent is AbsListView || parent is ScrollView || name.contains("RecyclerView") ||
                name.contains("NestedScrollView")
            ) return true
            parent = parent.parent
        }
        return false
    }

    private fun hasLabel(view: View): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val words = mutableListOf<CharSequence?>(view.contentDescription)
        if (view is TextView) {
            words.add(view.hint)
            words.add(view.text)
        }
        if (words.any { word -> LABELS.any { word?.contains(it, ignoreCase = true) == true } }) {
            return true
        }
        return view is ViewGroup && (0 until view.childCount).any { hasLabel(view.getChildAt(it)) }
    }

    private val pills = WeakHashMap<View, Boolean>()

    fun made(view: View): Boolean = pills.containsKey(view)

    private fun setGlass(view: View) {
        pills[view] = true
        val left = view.paddingLeft
        val top = view.paddingTop
        val right = view.paddingRight
        val bottom = view.paddingBottom
        view.background = GlassBackgroundDrawable(view, view)
        SamsungBlur.protect(view)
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
