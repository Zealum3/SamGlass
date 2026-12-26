package com.samglass.xposed

import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.WeakHashMap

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

        val droplets = WeakHashMap<View, Droplet>()
        if (Build.VERSION.SDK_INT >= 33) hookTouches(floatingGroupLayoutClass, droplets)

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
                            droplets.getOrPut(root) { Droplet(root) }.attach()
                        }
                    } catch (t: Throwable) {
                        log("reskin failed in ${lpparam.packageName}: $t")
                    }
                }
            }
        )
    }

    @RequiresApi(33)
    private fun hookTouches(capsuleClass: Class<*>, droplets: WeakHashMap<View, Droplet>) {
        XposedHelpers.findAndHookMethod(
            ViewGroup::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val root = param.thisObject as? ViewGroup ?: return
                    if (!capsuleClass.isInstance(root)) return
                    try {
                        droplets.getOrPut(root) { Droplet(root) }
                            .onTouch(param.args[0] as MotionEvent)
                    } catch (t: Throwable) {
                        log("droplet failed: $t")
                    }
                }
            }
        )
    }

    private fun reskinProjectionViews(root: ViewGroup) {
        forEachDescendant(root) { view ->
            if (view.tag in PROJECTION_TAGS && view.background !is GlassBackgroundDrawable) {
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
