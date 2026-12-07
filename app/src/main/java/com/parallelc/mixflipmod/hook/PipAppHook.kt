package com.parallelc.mixflipmod.hook

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Rect
import android.view.Display
import android.view.DisplayCutout
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import com.parallelc.mixflipmod.Prefs
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.createDexKitBridge
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.getField
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method
import com.parallelc.mixflipmod.hook.util.safeHook
import com.parallelc.mixflipmod.module
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Modifier

internal object PipAppHook {
    const val PACKAGE = "app.morphe.android.youtube"

    @Volatile
    private var enabled = false
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun hook(param: PackageReadyParam) {
        safeHook("[pip app] ${param.packageName}") {
            val prefs = module!!.getRemotePreferences(Prefs.NAME)
            enabled = prefs.getBoolean(Prefs.SYSTEMUI_PIP_COVER_FULLWIDTH, false)
            if (!enabled) return@safeHook
            val owners = PipInsetsOwners()
            prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
                if (key == Prefs.SYSTEMUI_PIP_COVER_FULLWIDTH) {
                    enabled = preferences.getBoolean(key, false)
                    if (!enabled) owners.clear()
                }
            }.also { prefs.registerOnSharedPreferenceChangeListener(it) }

            val loader = param.classLoader
            val rootClass = loader.findClass("android.view.ViewRootImpl")
            fun Class<*>.optional(name: String, vararg types: Class<*>): java.lang.reflect.Method? =
                runCatching { method(name, *types) }.getOrNull()
            val getRootInsets = rootClass.method("getWindowInsets", Boolean::class.javaPrimitiveType!!)
            val getConfiguration = rootClass.method("getConfiguration")
            val getCutout = WindowInsets::class.java.method("getDisplayCutout")
            val cutoutStub = loader.findClass("android.view.DisplayCutoutStub")
            val getCutoutStub = cutoutStub.method("get")
            // OS4 把 performTraversals 改为 (J)，旧版为无参；两者都存在时都取消内联。
            val traversalMethods = listOfNotNull(
                rootClass.optional("performTraversals"),
                rootClass.optional("performTraversals", Long::class.javaPrimitiveType!!),
            )
            val failures = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            var fallbackLogged = false
            var windowScopeLogged = false

            fun reportFailure(name: String, error: Throwable) {
                if (failures.add(name)) log("[pip app] $name failed", error)
            }

            fun isTarget(root: Any): Boolean = runCatching {
                if (!enabled) return@runCatching false
                val attrs = root.getField("mWindowAttributes") as? WindowManager.LayoutParams
                    ?: return@runCatching false
                if (attrs.type !in 1..4) return@runCatching false
                val display = root.getField("mDisplay") as? Display ?: return@runCatching false
                if (display.displayId < 0) return@runCatching false
                val config = getConfiguration.invoke(root) as? Configuration ?: return@runCatching false
                val windowConfig = config.getField("windowConfiguration") ?: return@runCatching false
                if (windowConfig.callMethod("getWindowingMode") != 2) return@runCatching false
                val folded = getCutoutStub.invoke(null)?.callMethod("isFlipFolded") == true
                val maxBounds = windowConfig.callMethod("getMaxBounds") as? Rect ?: return@runCatching false
                val width = maxBounds.width()
                val height = maxBounds.height()
                val target = PipCutoutInsets.shouldStrip(enabled, folded, display.displayId, attrs.type, true, width, height)
                if (!windowScopeLogged) {
                    windowScopeLogged = true
                    logInfo("[pip app] window scope: folded=$folded display=${display.displayId} " +
                        "size=${width}x$height type=${attrs.type} target=$target")
                }
                target
            }.onFailure { reportFailure("window scope", it) }.getOrDefault(false)

            val lastWindowModes = java.util.WeakHashMap<Any, Int>()
            val pendingRefreshes = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
            fun refreshInsets(root: Any) {
                if (!enabled) return
                val view = root.getField("mView") as? View ?: return
                if (!view.isAttachedToWindow || (view.display?.displayId ?: -1) < 0 ||
                    !pendingRefreshes.add(root)
                ) return
                if (!view.post {
                        pendingRefreshes.remove(root)
                        if (enabled && view.isAttachedToWindow) {
                            runCatching {
                                val insets = getRootInsets.invoke(root, true)
                                owners.remember(insets, root)
                                view.requestApplyInsets()
                                logInfo("[pip app] mode-change insets refresh requested: target=${isTarget(root)}")
                            }.onFailure { reportFailure("mode-change insets refresh", it) }
                        }
                    }
                ) pendingRefreshes.remove(root)
            }

            module!!.deoptimize(View::class.java.method("getRootWindowInsets"))
            module!!.deoptimize(rootClass.method("dispatchApplyInsets", View::class.java))
            traversalMethods.forEach { traversal ->
                safeHook("[pip app] deoptimize traversal") { module!!.deoptimize(traversal) }
            }
            hook(Activity::class.java.method(
                "dispatchPictureInPictureModeChanged", Boolean::class.javaPrimitiveType!!,
                Configuration::class.java,
            ), after { chain, result ->
                if (enabled) {
                    runCatching {
                        val activity = chain.thisObject as? Activity ?: return@runCatching
                        val view = activity.window?.peekDecorView() ?: return@runCatching
                        val root = view.callMethod("getViewRootImpl") ?: return@runCatching
                        refreshInsets(root)
                    }.onFailure { reportFailure("PIP mode callback", it) }
                }
                result
            })
            hook(rootClass.method("updateConfiguration", Int::class.javaPrimitiveType!!), after { chain, result ->
                if (enabled) {
                    runCatching {
                        val root = chain.thisObject ?: return@runCatching
                        val config = getConfiguration.invoke(root) as? Configuration ?: return@runCatching
                        val mode = config.getField("windowConfiguration")?.callMethod("getWindowingMode") as? Int
                            ?: return@runCatching
                        val previousMode = lastWindowModes.put(root, mode)
                        if (previousMode != mode && (previousMode == 2 || mode == 2)) refreshInsets(root)
                    }.onFailure { reportFailure("window configuration callback", it) }
                }
                result
            })
            hook(getRootInsets, after { chain, result ->
                val root = chain.thisObject ?: return@after result
                if (enabled && result is WindowInsets) owners.remember(result, root)
                result
            })
            hook(getCutout, after { chain, result ->
                val root = owners.ownerOf(chain.thisObject) ?: return@after result
                if (!isTarget(root)) return@after result
                val cutout = result as? DisplayCutout
                if (!fallbackLogged && cutout != null &&
                    (cutout.safeInsetLeft > 0 || cutout.safeInsetRight > 0 || cutout.safeInsetTop > 0)
                ) {
                    fallbackLogged = true
                    logInfo("[pip app] physical cutout fallback blocked: left=${cutout.safeInsetLeft} " +
                        "right=${cutout.safeInsetRight} top=${cutout.safeInsetTop}")
                }
                null
            })

            hook(WindowInsets::class.java.getConstructor(WindowInsets::class.java), after { chain, result ->
                owners.inherit(chain.args[0], chain.thisObject)
                result
            })
            val copyMethods = setOf(
                "inset", "insetUnchecked", "consumeDisplayCutout", "consumeSystemWindowInsets",
                "consumeStableInsets", "consumeCutout", "consumeBottomBars", "consumeExtendCutout",
                "replaceSystemWindowInsets",
            )
            WindowInsets::class.java.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == WindowInsets::class.java &&
                    it.name in copyMethods
            }.forEach { method ->
                method.isAccessible = true
                hook(method, after { chain, result ->
                    owners.inherit(chain.thisObject, result)
                    result
                })
            }
            hook(WindowInsets.Builder::class.java.getConstructor(WindowInsets::class.java), after { chain, result ->
                owners.inherit(chain.args[0], chain.thisObject)
                result
            })
            hook(WindowInsets.Builder::class.java.method("build"), after { chain, result ->
                owners.inherit(chain.thisObject, result)
                result
            })

            var deoptimizedCallers = 0
            createDexKitBridge(loader).use { bridge ->
                listOf(
                    "android.view.WindowInsets" to "getDisplayCutout",
                    "android.view.View" to "getRootWindowInsets",
                ).forEach { (ownerClass, methodName) ->
                    bridge.findMethod {
                        matcher {
                            invokeMethods {
                                add {
                                    declaredClass(ownerClass)
                                    name = methodName
                                }
                            }
                        }
                    }.forEach { metadata ->
                        runCatching { module!!.deoptimize(metadata.getMethodInstance(loader)) }
                            .onFailure { reportFailure("insets caller deoptimization", it) }
                            .onSuccess { deoptimizedCallers++ }
                    }
                }
            }
            logInfo("[pip app] window-owned cutout hook installed for ${param.packageName}; " +
                "deoptimized callers=$deoptimizedCallers")
        }
    }
}
