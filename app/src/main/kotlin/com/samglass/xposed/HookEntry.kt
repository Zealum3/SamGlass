package com.samglass.xposed

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

private const val TAG = "SamGlass"

// Real tags found on the capsule's background segments (nc.n instances),
// confirmed via logcat dump - NOT "SeslProjectionBGView" (that string turned
// out to be something else in the library, not an actual View.setTag value).
private val PROJECTION_TAGS = setOf("start_first", "end_first", "start_second", "end_second")

private const val FLOATING_GROUP_LAYOUT_CLASS =
    "com.google.android.material.oneui.floatingactioncontainer.FloatingGroupLayout"

class HookEntry : IXposedHookLoadPackage {

    private var debugFireCount = 0

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // Search fields are ordinary views, so this runs with or without sesl9-material.
        if (Build.VERSION.SDK_INT >= 31 && lpparam.packageName in SearchGlass.PACKAGES) {
            SearchGlass.hook()
        }

        val floatingGroupLayoutClass = try {
            XposedHelpers.findClass(FLOATING_GROUP_LAYOUT_CLASS, lpparam.classLoader)
        } catch (t: Throwable) {
            return
        }

        log("sesl9-material found in ${lpparam.packageName}, hooking onLayout")

        if (Build.VERSION.SDK_INT >= 33) Droplets.hook()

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
                        reskinProjectionViews(root)
                        if (Build.VERSION.SDK_INT >= 33 && root is ViewGroup) {
                            Droplets.register(root)
                        }
                    } catch (t: Throwable) {
                        log("reskin failed in ${lpparam.packageName}: $t")
                    }
                }
            }
        )
    }

    private fun reskinProjectionViews(root: ViewGroup) {
        forEachDescendant(root) { view ->
            if (view.tag !in PROJECTION_TAGS) return@forEachDescendant
            // Usually the segment itself; its content holder if the segment lies on top of it.
            val host = Layers.hostFor(view) ?: return@forEachDescendant
            if (host.background is GlassBackgroundDrawable) return@forEachDescendant
            val padding = Rect(host.paddingLeft, host.paddingTop, host.paddingRight, host.paddingBottom)
            host.background = GlassBackgroundDrawable(host, root)
            host.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            if (host !== view) view.background = null
            log("reskinned a '${view.tag}' segment (${view.width}x${view.height})")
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
