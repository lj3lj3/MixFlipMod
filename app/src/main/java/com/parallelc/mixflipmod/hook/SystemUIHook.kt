package com.parallelc.mixflipmod.hook

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.parallelc.mixflipmod.Prefs
import com.parallelc.mixflipmod.hook.util.HookScope
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.createDexKitBridge
import com.parallelc.mixflipmod.hook.util.field
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.getField
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.hookScope
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.method
import com.parallelc.mixflipmod.hook.util.prefInt
import com.parallelc.mixflipmod.hook.util.runWithCleanup
import com.parallelc.mixflipmod.hook.util.setField
import com.parallelc.mixflipmod.module
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedInterface.Invoker.Type
import io.github.libxposed.api.XposedInterface.PRIORITY_LOWEST
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method

object SystemUIHook : BaseHook() {
    override val targetPackages = listOf("com.android.systemui")
    private val controlCenterComponents = setOf(
        ComponentName("miui.systemui.plugin", "miui.systemui.controlcenter.MiuiControlCenter"),
        ComponentName("miui.systemui.plugin", "miui.systemui.quicksettings.LocalMiuiQSTilePlugin"),
    )

    override fun setupHooks(prefKey: String, param: PackageReadyParam) {
        when (prefKey) {
            Prefs.SYSUI_NOTIFICATION -> hookNotification(param)
            Prefs.SYSUI_CONTROL_CENTER -> hookControlCenter(param)
            Prefs.SYSUI_STATUS_BAR_ICON -> hookStatusBarIcon(param)
            Prefs.SYSUI_STATUS_BAR_CLOCK -> hookStatusBarClock(param)
            Prefs.SYSTEMUI_TINY_LOCK_GLASS -> TinyKeyguardGlassHook.install(param.classLoader)
        }
    }

    // tiny-screen 相关分支才依赖 MiuiConfigs，按分支按需取，避免拖累控制中心那组 hook
    private fun miuiConfigs(param: PackageReadyParam): Class<*> =
        param.classLoader.findClass("com.miui.utils.configs.MiuiConfigs")

    private fun hookNotification(param: PackageReadyParam) {
        val miuiConfigs = miuiConfigs(param)
        val clazz = param.classLoader.findClass("com.android.systemui.statusbar.notification.row.MiuiNotificationMenuRow")
        val legacyTinyScreenScopes = listOf("isTinyScreen", "isFlipTinyScreen")
            .mapNotNull { name ->
                runCatching { miuiConfigs.method(name, Context::class.java) }
                    .getOrNull()
            }
            .distinct()
            .map { method -> hookScope(method) { false } }

        val newTinyScreenPath = findNewNotificationTinyScreenPath(param)
        val fakeAppMiniWindowTinyScreens = newTinyScreenPath
            ?.first
            .orEmpty()
            .map { method -> hookScope(method) { false } }

        hook(clazz.method("createMenuViews", Boolean::class.java)) { chain ->
            proceedWithScopes(chain, legacyTinyScreenScopes + fakeAppMiniWindowTinyScreens)
        }

        val (appMiniWindowIsTiny, miniWindowBarUpdates) = newTinyScreenPath ?: return
        log(
            "new notification tiny-screen paths hooked: " +
                "${appMiniWindowIsTiny.joinToString { "${it.declaringClass.name}#${it.name}" }}, " +
                "updateMiniWindowBar=${miniWindowBarUpdates.size}"
        )

        miniWindowBarUpdates.forEach { updateMethod ->
            runCatching { module!!.deoptimize(updateMethod) }
            hook(updateMethod) { chain -> proceedWithScopes(chain, fakeAppMiniWindowTinyScreens) }
        }

        runCatching {
            param.classLoader
                .findClass("com.android.systemui.statusbar.notification.modal.ModalController")
                .declaredMethods
                .filter { it.name == "enterModal" }
                .onEach { it.isAccessible = true }
        }.getOrDefault(emptyList()).forEach { enterModal ->
            runCatching { module!!.deoptimize(enterModal) }
            hook(enterModal) { chain -> proceedWithScopes(chain, fakeAppMiniWindowTinyScreens) }
        }
    }

    private fun findNewNotificationTinyScreenPath(param: PackageReadyParam): Pair<List<Method>, List<Method>>? =
        runCatching {
            createDexKitBridge(param.classLoader).use { bridge ->
                val isTinyScreen = bridge.findMethod {
                    matcher {
                        name = "isTinyScreen"
                        returnType = "boolean"
                    }
                }.asSequence()
                    .mapNotNull { data -> runCatching { data.getMethodInstance(param.classLoader) }.getOrNull() }
                    .distinct()
                    .toList()
                    .takeIf { it.isNotEmpty() }
                    ?: return@use null

                val updateMiniWindowBar = bridge.findMethod {
                    matcher { name = "updateMiniWindowBar" }
                }.asSequence()
                    .mapNotNull { data -> runCatching { data.getMethodInstance(param.classLoader) }.getOrNull() }
                    .distinct()
                    .toList()

                isTinyScreen to updateMiniWindowBar
            }
        }.onFailure { log("new notification tiny-screen path lookup failed", it) }
            .getOrNull()

    private fun proceedWithScopes(chain: Chain, scopes: List<HookScope>, index: Int = 0): Any? {
        if (index >= scopes.size) return chain.proceed()
        return scopes[index].run { proceedWithScopes(chain, scopes, index + 1) }
    }

    private fun hookControlCenter(param: PackageReadyParam) {
        val factoryClass = param.classLoader.findClass($$"com.android.systemui.shared.plugins.PluginInstance$PluginFactory")
        hook(factoryClass.method("createPluginContext"), object : Hooker {
            private var isHooked = false
            private var isTinyScreen = false

            override fun intercept(chain: Chain): Any? {
                val result = chain.proceed()
                if (isHooked) return result

                val pluginLoader = (result as? ContextWrapper)?.classLoader ?: return result
                val componentName = runCatching {
                    chain.thisObject?.getField("mComponentName") as? ComponentName
                }.getOrNull()
                if (componentName != null && componentName !in controlCenterComponents) return result

                val styleClass = runCatching {
                    pluginLoader.loadClass($$"miui.systemui.controlcenter.panel.main.MainPanelController$Style")
                }.getOrNull() ?: return result
                isHooked = true

                runCatching {
                    val compactStyle = styleClass.field("COMPACT").get(null)
                    val verticalStyle = styleClass.field("VERTICAL").get(null)

                    val panelClass = pluginLoader.loadClass("miui.systemui.controlcenter.panel.main.MainPanelStyleController")
                    hook(panelClass.method("set_style", styleClass)) { styleChain ->
                        isTinyScreen = styleChain.args[0] == compactStyle
                        styleChain.proceed()
                    }
                    val fakeGetStyle = hookScope(panelClass.method("getStyle")) { styleChain ->
                        if (isTinyScreen) verticalStyle else styleChain.proceed()
                    }

                    class HookGetStyle : Hooker {
                        override fun intercept(chain: Chain): Any? = fakeGetStyle.run { chain.proceed() }
                    }

                    listOf(
                        "miui.systemui.controlcenter.panel.main.qs.EditButtonController",
                        "miui.systemui.controlcenter.panel.main.qs.QSListController",
                        "miui.systemui.controlcenter.panel.main.qs.CompactQSListController",
                        "miui.systemui.controlcenter.panel.main.devicecenter.entry.DeviceCenterEntryController",
                        "miui.systemui.controlcenter.panel.main.devicecontrol.DeviceControlsEntryController",
                    ).forEach { cls ->
                        hook(pluginLoader.loadClass(cls).method("available", Boolean::class.java), HookGetStyle())
                    }

                    hook(pluginLoader.loadClass("miui.systemui.controlcenter.qs.tileview.QSTileItemView").method("onFinishInflate"), after { tileChain, tileResult ->
                        (tileChain.thisObject as? FrameLayout)?.setOnLongClickListener { v ->
                            tileChain.thisObject
                                ?.getField("longClickAction")
                                ?.let { it.callMethod("invoke", v) as? Boolean }
                                ?: false
                        }
                        tileResult
                    })

                    val rdimenClass = pluginLoader.loadClass($$"miui.systemui.controlcenter.R$dimen")
                    hook(Resources::class.java.method("getDimensionPixelSize", Int::class.java), after { dimenChain, dimenResult ->
                        if (isTinyScreen && dimenChain.args[0] == rdimenClass.field("device_center_device_item_width").getInt(null)) 245 else dimenResult
                    })

                    hook(
                        pluginLoader.loadClass($$"miui.systemui.controlcenter.panel.main.devicecenter.devices.DeviceCenterCardController$_adapter$1")
                            .method("onCreateViewHolder", ViewGroup::class.java, Int::class.java),
                        after { _, holderResult ->
                            (holderResult?.getField("itemView") as? View)
                                ?.takeIf { isTinyScreen && it.layoutParams.width != -1 }
                                ?.let { it.layoutParams.width = 245 }
                            holderResult
                        }
                    )

                    val modeClass = pluginLoader.loadClass($$"miui.systemui.controlcenter.panel.main.devicecenter.entry.DeviceCenterEntryViewHolder$Mode")
                    val modeCollapsed = modeClass.field("MODE_COLLAPSED").get(null)
                    val mode1row = modeClass.field("MODE_1_ROW").get(null)
                    val mode2row = modeClass.field("MODE_2_ROWS").get(null)

                    hook(pluginLoader.loadClass("miui.systemui.controlcenter.panel.main.devicecenter.devices.DeviceCenterCardController").method("getMode"), Hooker { modeChain ->
                        if (!isTinyScreen) return@Hooker modeChain.proceed()
                        val size = (modeChain.thisObject?.getField("deviceItems") as? ArrayList<*>)?.size ?: return@Hooker modeChain.proceed()
                        when {
                            size == 1 -> modeCollapsed
                            size < 4 -> mode1row
                            else -> mode2row
                        }
                    })

                    hook(
                        pluginLoader.loadClass("miui.systemui.devicecenter.DeviceCenterController")
                            .method("handleDeviceListUpdate", Boolean::class.java),
                        Hooker { deviceChain ->
                            if (!isTinyScreen) return@Hooker deviceChain.proceed()
                            val deviceList = deviceChain.thisObject?.getField("deviceList") as? ArrayList<*> ?: return@Hooker deviceChain.proceed()
                            if (deviceList.size <= 5) return@Hooker deviceChain.proceed()
                            deviceChain.thisObject?.setField("deviceList", deviceList.subList(0, 5).toList())
                            runWithCleanup({ deviceChain.thisObject?.setField("deviceList", deviceList) }) { deviceChain.proceed() }
                        }
                    )
                }.onFailure { log("hookControlCenter plugin init failed", it) }
                return result
            }
        })
    }

    private fun hookStatusBarIcon(param: PackageReadyParam) {
        val miuiConfigs = miuiConfigs(param)
        val containerClass = param.classLoader.findClass("com.android.systemui.statusbar.phone.NotificationIconContainer")
        val isFlipTinyScreen = miuiConfigs.method("isFlipTinyScreen", Context::class.java)
        val originInvoker = module!!.getInvoker(isFlipTinyScreen).setType(Type.ORIGIN)
        val fakeFlipTinyScreen = hookScope(isFlipTinyScreen) { false }

        fun isFolded(thisObject: Any?): Boolean {
            val context = thisObject?.getField("mContext") ?: return false
            return originInvoker.invoke(null, context) as? Boolean ?: false
        }

        fun expandFoldedIcons(chain: Chain): Int? {
            val maxIcons = chain.thisObject?.getField("mMaxIcons") as? Int
            chain.thisObject?.setField("mMaxIcons", statusBarIconMax())
            return maxIcons
        }

        fun restoreFoldedIcons(chain: Chain, maxIcons: Int?) {
            maxIcons?.let { chain.thisObject?.setField("mMaxIcons", it) }
        }

        val foldedIconHooker = Hooker { chain ->
            if (!isFolded(chain.thisObject)) return@Hooker chain.proceed()
            val maxIcons = expandFoldedIcons(chain)
            runWithCleanup({ restoreFoldedIcons(chain, maxIcons) }) {
                fakeFlipTinyScreen.run { chain.proceed() }
            }
        }
        hook(containerClass.method("calculateIconXTranslations"), PRIORITY_LOWEST, foldedIconHooker)
        hook(containerClass.method("onMeasure", Int::class.java, Int::class.java), PRIORITY_LOWEST, foldedIconHooker)

        val statusIconClass = param.classLoader.findClass("com.android.systemui.statusbar.views.MiuiStatusIconContainer")
        hook(statusIconClass.method("onMeasure", Int::class.java, Int::class.java)) { chain ->
            if (isFolded(chain.thisObject)) fakeFlipTinyScreen.run { chain.proceed() }
            else chain.proceed()
        }
    }

    private fun statusBarIconMax(): Int {
        return prefInt(Prefs.SYSUI_STATUS_BAR_ICON_MAX, 3).coerceIn(1, 15)
    }

    private fun hookStatusBarClock(param: PackageReadyParam) {
        val miuiConfigs = miuiConfigs(param)
        val isFlipTinyScreen = miuiConfigs.method("isFlipTinyScreen", Context::class.java)
        val originInvoker = module!!.getInvoker(isFlipTinyScreen).setType(Type.ORIGIN)

        fun isTiny(thisObject: Any?): Boolean {
            val ctx = thisObject?.callMethod("getContext") as? Context ?: return false
            return originInvoker.invoke(null, ctx) as? Boolean ?: false
        }

        val fragmentClass = param.classLoader.findClass("com.android.systemui.statusbar.phone.MiuiCollapsedStatusBarFragment")

        // hideClock uses clockHiddenMode() return value as the visibility constant for setPolicyVisibility
        hook(fragmentClass.method("clockHiddenMode")) { chain ->
            if (isTiny(chain.thisObject)) 8 else chain.proceed()
        }

        // updateStatusBarVisibilities never calls hideClock on tiny screen because
        // z14 == mLastModifiedVisibility.showClock (both true), so we force it ourselves
        hook(fragmentClass.method("updateStatusBarVisibilities", Boolean::class.java)) { chain ->
            chain.proceed()
            if (isTiny(chain.thisObject)) chain.thisObject?.callMethod("hideClock", false)
        }

        hook(fragmentClass.method("showClock", Boolean::class.java)) { chain ->
            if (isTiny(chain.thisObject) && chain.args[0] == true) {
                chain.thisObject?.callMethod("hideClock", false)
            } else {
                chain.proceed()
            }
        }

        val isTinyScreen = miuiConfigs.method("isTinyScreen", Context::class.java)
        val tinyScreenInvoker = module!!.getInvoker(isTinyScreen).setType(Type.ORIGIN)
        val notificationCallbackClass =
            param.classLoader.findClass($$"com.android.systemui.controlcenter.shade.NotificationHeaderExpandController$notificationCallback$1")

        fun updateFlipNotificationClockSize(callback: Any?) {
            val controller = callback?.getField($$"this$0") ?: return
            val ctx = controller.getField("context") as? Context ?: return
            val tiny = tinyScreenInvoker.invoke(null, ctx) as? Boolean ?: false
            if (!tiny) return

            val resId = ctx.resources.getIdentifier(
                "qs_control_header_clock_flip_size",
                "dimen",
                ctx.packageName
            )
            if (resId == 0) return

            val size = ctx.resources.getDimensionPixelSize(resId)
            if (controller.getField("bigTimeSize") != size) {
                controller.setField("bigTimeSize", size)
                controller.setField("lastSetTextSizeExpansion", -1f)
            }
        }

        hook(notificationCallbackClass.method("onExpansionChanged", Float::class.java)) { chain ->
            updateFlipNotificationClockSize(chain.thisObject)
            chain.proceed()
        }
    }
}
