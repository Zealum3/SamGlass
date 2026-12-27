package com.samglass.xposed

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * One UI can give a view a system blur with its own grey tint, painted instead of or over the
 * background. Views that carry the glass must not have it.
 */
internal object SamsungBlur {
    private var hooked = false

    fun remove(view: View) {
        try {
            XposedHelpers.callMethod(view, "semSetBlurInfo", null as Any?)
        } catch (t: Throwable) {
            // Not a One UI build.
        }
    }

    fun hook() {
        if (hooked) return
        hooked = true
        XposedBridge.hookAllMethods(View::class.java, "semSetBlurInfo", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (view.background is GlassBackgroundDrawable) param.args[0] = null
            }
        })
    }
}
