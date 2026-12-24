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
private const val PROJECTION_TAG = "SeslProjectionBGView"
private const val FLOATING_GROUP_LAYOUT_CLASS =
    "com.google.android.material.oneui.floatingactioncontainer.FloatingGroupLayout"

class HookEntry : IXposedHookLoadPackage {

    private val handled: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap())

    // Temporary debug aid: log only the first few onLayout firings per
    // process, so logcat shows whether the hook body runs at all without
    // flooding the log on every frame.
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
                            forEachDescendant(root) { v ->
                                // Dumps every descendant's class and its plain
                                // (unkeyed) tag, so we can see whether
                                // SeslProjectionBGView really shows up here as
                                // a plain View.setTag(Object) - if Samsung
                                // used the keyed setTag(int, Object) variant
                                // instead, v.tag will be null even on the
                                // right view, and this dump is how we'd tell.
                                log("  child: ${v.javaClass.name} tag=${v.tag}")
                            }
                        }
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
            if (view.tag == PROJECTION_TAG && !handled.contains(view)) {
                handled.add(view)
                view.setBackground(GlassBackgroundDrawable(view))
                log("reskinned a $PROJECTION_TAG (${view.width}x${view.height})")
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
