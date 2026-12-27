package com.samglass.xposed

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/** One droplet per glass bar, fed with the bar's touch events. */
@RequiresApi(33)
internal object Droplets {
    private val all = WeakHashMap<View, Droplet>()
    private var hooked = false

    fun hook() {
        if (hooked) return
        hooked = true
        XposedHelpers.findAndHookMethod(
            ViewGroup::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val droplet = all[param.thisObject as? View ?: return] ?: return
                    try {
                        droplet.onTouch(param.args[0] as MotionEvent)
                    } catch (t: Throwable) {
                        XposedBridge.log("[SamGlass] droplet failed: $t")
                    }
                }
            }
        )
    }

    fun register(root: ViewGroup) {
        all.getOrPut(root) { Droplet(root) }.attach()
    }
}
