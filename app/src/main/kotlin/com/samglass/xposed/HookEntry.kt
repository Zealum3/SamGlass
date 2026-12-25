package com.samglass.xposed

import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.Collections
import java.util.WeakHashMap

private const val TAG = "SamGlass"

// Real tags found on the capsule's background segments (nc.n instances),
// confirmed via logcat dump - NOT "SeslProjectionBGView" (that string turned
// out to be something else in the library, not an actual View.setTag value).
private val PROJECTION_TAGS = setOf("start_first", "end_first", "start_second", "end_second")

private const val FLOATING_GROUP_LAYOUT_CLASS =
    "com.google.android.material.oneui.floatingactioncontainer.FloatingGroupLayout"

class HookEntry : IXposedHookLoadPackage {

    private val handled: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap())

    private var debugFireCount = 0

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        val floatingGroupLayoutClass = try {
            XposedHelpers.findClass(FLOATING_GROUP_LAYOUT_CLASS, lpparam.classLoader)
        } catch (t: Throwable) {
            return
        }

        log("sesl9-material found in ${lpparam.packageName}, hooking onLayout")

        XposedBridge.hookAllMethods(
            floatingGroupLayoutClass,
            "onLayout",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val root = param.thisObject as? ViewGroup ?: return
                    try {
                        if (debugFireCount < 5) {
                            debugFireCount++
                            log("onLayout fired on ${root.javaClass.name}, childCount=${root.childCount}")
                        }
                        BackdropCache.attach(root)
                        reskinProjectionViews(root)
                    } catch (t: Throwable) {
                        log("reskin failed in ${lpparam.packageName}: $t")
                    }
                }
            }
        )
    }

    private fun reskinProjectionViews(root: ViewGroup) {
        forEachDescendant(root) { view ->
            if (view.tag in PROJECTION_TAGS && !handled.contains(view)) {
                handled.add(view)
                view.setBackground(GlassBackgroundDrawable(view, root))
                log("reskinned a '${view.tag}' segment (${view.width}x${view.height})")
            }
        }
    }

    private fun forEachDescendant(view: View, action: (View) -> Unit) {
        action(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                forEachDescendant(view.getChildAt(i), action)
            }
        }
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }
}
