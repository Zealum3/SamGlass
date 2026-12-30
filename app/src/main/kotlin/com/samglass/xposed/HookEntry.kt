package com.samglass.xposed

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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

private val SWITCH_PACKAGES = setOf("com.android.settings")

private const val FLOATING_PACKAGE =
    "com.google.android.material.oneui.floatingactioncontainer"

class HookEntry : IXposedHookLoadPackage {

    private var debugFireCount = 0

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // Shows in the LSPosed log whether the module runs in an app at all.
        log("v0.35 loaded in ${lpparam.packageName}")
        if (Build.VERSION.SDK_INT >= 33 && lpparam.packageName in SWITCH_PACKAGES) {
            SwitchGlass.hook(lpparam.classLoader)
            SliderGlass.hook(lpparam.classLoader)
        }

        // Search fields are ordinary views, so this runs with or without sesl9-material.
        if (Build.VERSION.SDK_INT >= 31 && lpparam.packageName in SearchGlass.PACKAGES) {
            SearchGlass.hook()
        }

        val floatingGroupLayoutClass = findFloatingLayout(lpparam.classLoader) ?: return
        log("floating layout in ${lpparam.packageName}: ${floatingGroupLayoutClass.name}")

        log("sesl9-material found in ${lpparam.packageName}, hooking onLayout")

        SamsungBlur.hook()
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
                        if (root is ViewGroup) FloatingRoots.removeSecondPills(root)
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

    /**
     * Apps built with R8 rename FloatingGroupLayout (the gallery calls it "lw0"). The layouts
     * used from XML keep their names, so the base class is found through them.
     */
    private fun findFloatingLayout(loader: ClassLoader?): Class<*>? {
        fun find(name: String): Class<*>? =
            try {
                XposedHelpers.findClass("$FLOATING_PACKAGE.$name", loader)
            } catch (t: Throwable) {
                null
            }
        find("FloatingGroupLayout")?.let { return it }
        for (name in listOf("FloatingBottomLayout", "FloatingTopLayout")) {
            var layout = find(name) ?: continue
            while (true) {
                val parent = layout.superclass ?: break
                if (parent == FrameLayout::class.java) return layout
                layout = parent
            }
        }
        return null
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
            if (host !== view) {
                SamsungBlur.release(view)
                view.background = null
            }
            SamsungBlur.protect(host)
            FloatingRoots.add(root)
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
