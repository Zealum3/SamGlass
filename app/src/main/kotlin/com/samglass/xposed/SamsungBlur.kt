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

    /** Call right after the glass drawable was set as the background. */
    fun protect(view: View) {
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
                val own = glass[param.thisObject as? View ?: return] ?: return
                param.args[0] = own
            }
        })
        val noBlur = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (glass.containsKey(param.thisObject as? View ?: return)) param.args[0] = null
            }
        }
        for (method in BLUR_METHODS) XposedBridge.hookAllMethods(View::class.java, method, noBlur)
    }
}
