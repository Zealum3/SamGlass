package com.samglass.xposed

import android.graphics.drawable.Drawable
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/**
 * Keeps the glass on a view. One UI puts its own grey background back after every blur mode
 * change and can add a system blur with a grey tint on top.
 */
internal object SamsungBlur {
    private val glass = WeakHashMap<View, Drawable>()
    private val BLUR_METHODS = listOf("semSetBlurInfo", "hidden_semSetBlurInfo")
    private var hooked = false
    private val silenced = WeakHashMap<View, Boolean>()

    /** Call right after the glass drawable was set as the background. */
    fun protect(view: View) {
        silenced.remove(view)
        val drawable = view.background as? GlassBackgroundDrawable ?: return
        glass[view] = drawable
        for (method in BLUR_METHODS) {
            try {
                XposedHelpers.callMethod(view, method, null as Any?)
            } catch (t: Throwable) {
                // This build uses the other name.
            }
        }
    }

    /** A second pill over or under the glass: no background and no system blur, for good. */
    fun silence(view: View) {
        if (silenced.containsKey(view)) return
        glass.remove(view)
        val left = view.paddingLeft
        val top = view.paddingTop
        val right = view.paddingRight
        val bottom = view.paddingBottom
        view.background = null
        view.setPadding(left, top, right, bottom)
        for (method in BLUR_METHODS) {
            try {
                XposedHelpers.callMethod(view, method, null as Any?)
            } catch (t: Throwable) {
                // This build uses the other name.
            }
        }
        silenced[view] = true
    }

    /** Lets the background of a view be changed again. */
    fun release(view: View) {
        glass.remove(view)
    }

    fun hook() {
        if (hooked) return
        hooked = true
        // setBackground, setBackgroundResource and setBackgroundColor all end up here.
        XposedBridge.hookAllMethods(View::class.java, "setBackgroundDrawable", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (param.args[0] is GlassBackgroundDrawable) silenced.remove(view)
                else if (silenced.containsKey(view)) param.args[0] = null
                else glass[view]?.let { param.args[0] = it }
            }
        })
        val noBlur = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (glass.containsKey(view) || silenced.containsKey(view)) param.args[0] = null
            }
        }
        for (method in BLUR_METHODS) XposedBridge.hookAllMethods(View::class.java, method, noBlur)
    }
}
