package com.samglass.xposed

import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

private const val TAG = "SamGlass"
private const val PROJECTION_TAG = "SeslProjectionBGView"
private const val FLOATING_GROUP_LAYOUT_CLASS =
    "com.google.android.material.oneui.floatingactioncontainer.FloatingGroupLayout"

class HookEntry : IXposedHookLoadPackage {

    // Tracks which views we've already re-skinned, so repeated onLayout calls
    // don't redo the work every frame. Weak so we don't leak detached views.
    private val handled: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap())

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // Cheap bail-out: most Samsung apps on the device will NOT have this
        // library on their classpath, and findClass below throws for those -
        // that's expected and fine, we just skip them silently.
        val floatingGroupLayoutClass = try {
            XposedHelpers.findClass(FLOATING_GROUP_LAYOUT_CLASS, lpparam.classLoader)
        } catch (t: Throwable) {
            return
        }

        log("sesl9-material found in ${lpparam.packageName}, hooking onLayout")

        // onLayout is called on every layout pass of the capsule container,
        // which is exactly when its children (including the projection
        // background view) are guaranteed to exist and be measured.
        XposedBridge.hookAllMethods(
            floatingGroupLayoutClass,
            "onLayout",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val root = param.thisObject as? ViewGroup ?: return
                    try {
                        reskinProjectionViews(root)
                    } catch (t: Throwable) {
                        // Never let a bug here crash the host app.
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

    private inline fun forEachDescendant(view: View, action: (View) -> Unit) {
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
