package com.parallelc.mixflipmod.hook

import android.app.Activity
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.SurfaceControl
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.net.toUri
import com.parallelc.mixflipmod.Prefs
import com.parallelc.mixflipmod.module
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.getField
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method
import com.parallelc.mixflipmod.hook.util.prefInt
import com.parallelc.mixflipmod.hook.util.replaceResult
import com.parallelc.mixflipmod.hook.util.setField
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.abs

object FlipHomeHook : BaseHook() {
    override val targetPackages = listOf("com.miui.fliphome")
    private const val SYSTEM_HOME_PACKAGE = "com.miui.home"
    private const val RECENTS_CONTAINER_CLASS = "com.miui.fliphome.recents.views.RecentsContainer"
    private const val TASK_STACK_VIEW_CLASS = "com.miui.fliphome.recents.views.TaskStackView"
    private const val APP_DETAILS_ICON = "shortcut_menu_app_details_icon"
    private const val RECENTS_MENU_BACKGROUND = "recent_menu_bg"
    private const val APP_SHORTCUT_EXTRA_MENU_TAG = "mixflipmod_app_shortcut_extra_menu"
    private const val APP_SHORTCUT_ORIGINAL_MENU_TAG = "mixflipmod_app_shortcut_original_menu"
    private const val WIDGET_ID_PREFIX = "mixflipmod_"
    private const val PA_PACKAGE = "com.miui.personalassistant"
    private const val PA_PICKER_ACTIVITY = "com.miui.personalassistant.picker.business.home.pages.PickerHomeActivity"
    private const val METHOD_IMPORT = "mixflipmod_import"
    private const val LOCK_SCREEN_ACTION = "com.miui.app.ExtraStatusBarManager.action_TRIGGER_TOGGLE"
    private const val LOCK_SCREEN_TOGGLE_EXTRA = "com.miui.app.ExtraStatusBarManager.extra_TOGGLE_ID"
    private const val LOCK_SCREEN_TOGGLE_ID = 10

    // 已挂过双击手势的视图，避免重复 setOnTouchListener
    private val doubleTapAttached = WeakHashMap<View, Boolean>()
    private const val METHOD_PING = "mixflipmod_ping"
    private const val EXTRA_TARGET = "mixflipmod_target"
    private const val TARGET_FLIPHOME = "fliphome"
    private const val PA_PROVIDER_AUTHORITY = "content://com.miui.personalassistant.widget.external"
    private val recentsTaskMenus = WeakHashMap<View, RecentsTaskMenuHandle>()

    private data class TaskViewState(
        val view: View,
        val visibility: Int,
        val alpha: Float,
        val translationZ: Float,
        val importantForAccessibility: Int,
    )

    private data class RecentsMenuState(
        val taskStackView: Any?,
        val taskViews: List<TaskViewState>,
    )

    private data class RecentsTaskMenuHandle(
        val popup: PopupWindow,
        val dismiss: () -> Unit,
    )

    private data class MenuItemPosition(
        val x: Int,
        val y: Int,
        val pivotX: Int,
        val pivotY: Int,
    )

    private data class RecentsMenuAnchor(
        val taskLeft: Int,
        val taskTop: Int,
        val taskRight: Int,
        val taskBottom: Int,
        val taskCenterY: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val itemSize: Int,
        val minMargin: Int,
        val showAtRight: Boolean,
    )

    override fun hook(param: PackageReadyParam) {
        super.hook(param)
        // 「外屏画中画满宽」开关（SystemUI 分组）同时控制时钟卡不遮挡画中画
        runCatching {
            val prefs = module?.getRemotePreferences(Prefs.NAME) ?: return
            if (prefs.getBoolean(Prefs.SYSTEMUI_PIP_COVER_FULLWIDTH, false)) {
                hookPipAboveWidgets(param)
            }
        }.onFailure { log("hook pip above widgets failed", it) }
    }

    override fun setupHooks(prefKey: String, param: PackageReadyParam) {
        when (prefKey) {
            Prefs.FLIPHOME_NO_START_PAGE -> hookNoStartPage(param)
            Prefs.FLIPHOME_DOUBLE_TAP_LOCK -> hookDoubleTapLock(param)
            Prefs.FLIPHOME_RECENTS_STYLE -> hookRecentsStyle(param)
            Prefs.FLIPHOME_RECENTS_LONG_PRESS_MENU -> hookRecentsLongPressMenu(param)
            Prefs.FLIPHOME_APP_LONG_PRESS_MENU -> hookAppLongPressMenu(param)
            Prefs.WIDGET_IMPORT -> hookWidgetImport(param)
        }
    }

    // 外屏画中画置顶：时钟卡窗口（WatchOverlayGroupView）当前是 SEARCH_BAR 系统层，
    // 永远盖过画中画的应用窗口；改为 activity 附属子窗口（1003）后，
    // 它落在桌面之上、画中画任务之下，视频不再被卡片遮挡
    private var widgetWindowRef: WeakReference<View>? = null
    private var launcherDecorRef: WeakReference<View>? = null

    // 时钟卡窗口（WatchOverlayGroupView）是 SEARCH_BAR 系统层，永远盖住画中画。
    // MIUI 的 WMS 禁止添加后改窗口类型，子窗口方案又会因 activity token 未注册而崩溃，
    // 所以直接动图层：SurfaceControl.Transaction.setRelativeLayer 把时钟卡窗口
    // 压到桌面主窗口之上、画中画任务之下，无崩溃风险。
    private fun hookPipAboveWidgets(param: PackageReadyParam) {
        runCatching {
            val launcherClass = param.classLoader.findClass("com.miui.fliphome.FlipLauncher")
            // 缓存桌面主窗口（相对层的锚点）并在焦点变化时重设（WMS 重排后会被覆盖）
            listOf(
                launcherClass.method("onResume"),
                launcherClass.method("onWindowFocusChanged", Boolean::class.javaPrimitiveType!!),
            ).forEach { target ->
                hook(target, after { chain, result ->
                    launcherDecorRef = WeakReference((chain.thisObject as? Activity)?.window?.decorView)
                    Handler(Looper.getMainLooper()).post { applyWidgetLayer() }
                    result
                })
            }
            // 时钟卡窗口出现时立即压层
            val globalClass = param.classLoader.findClass("android.view.WindowManagerGlobal")
            globalClass.declaredMethods
                .filter { it.name == "addView" && it.parameterTypes.firstOrNull() == View::class.java }
                .forEach { method ->
                    method.isAccessible = true
                    hook(method, after { chain, result ->
                        val view = chain.args.getOrNull(0) as? View
                        if (view?.javaClass?.simpleName == "WatchOverlayGroupView") {
                            widgetWindowRef = WeakReference(view)
                            Handler(Looper.getMainLooper()).post { applyWidgetLayer() }
                        }
                        result
                    })
                }
            logInfo("[fliphome] pip above widgets hook installed")
        }.onFailure { log("hook pip above widgets failed", it) }
    }

    // 把时钟卡窗口的 surface 放到桌面主窗口 surface 之上（仍在画中画任务之下）
    private fun applyWidgetLayer() {
        val widget = widgetWindowRef?.get() ?: return
        val launcher = launcherDecorRef?.get() ?: return
        runCatching {
            val widgetSc = viewRootImpl(widget)?.let { root ->
                root.javaClass.getMethod("getSurfaceControl").invoke(root) as? SurfaceControl
            } ?: return@runCatching
            val launcherSc = viewRootImpl(launcher)?.let { root ->
                root.javaClass.getMethod("getSurfaceControl").invoke(root) as? SurfaceControl
            } ?: return@runCatching
            // setRelativeLayer 是隐藏 API，反射调用：时钟卡 surface 放到桌面 surface 之上
            val transaction = SurfaceControl.Transaction()
            SurfaceControl.Transaction::class.java
                .getMethod(
                    "setRelativeLayer",
                    SurfaceControl::class.java,
                    SurfaceControl::class.java,
                    Int::class.javaPrimitiveType!!,
                )
                .invoke(transaction, widgetSc, launcherSc, 1)
            transaction.apply()
            logInfo("[fliphome] widget window layer set above launcher")
        }.onFailure { log("apply widget layer failed", it) }
    }

    private fun viewRootImpl(view: View): Any? = runCatching {
        View::class.java
            .getDeclaredMethod("getViewRootImpl")
            .apply { isAccessible = true }
            .invoke(view)
    }.getOrNull()

    private fun hookNoStartPage(param: PackageReadyParam) {
        val cls = param.classLoader.findClass("com.miui.fliphome.utils.PerformLaunchAction")
        hook(
            cls.method("onStartIntercept", UserHandle::class.java, Intent::class.java, Bundle::class.java, View::class.java),
            replaceResult(false)
        )
    }

    // 外屏双击锁屏：复用内屏桌面的同一条通道——向 SystemUI 发 TRIGGER_TOGGLE，id=10 即锁屏。
    // 接收方（ToggleManagerController）会校验发送包是系统应用，fliphome 位于 /product/priv-app 满足条件
    private fun hookDoubleTapLock(param: PackageReadyParam) {
        logInfo("[fliphome] double tap lock hooks installed")
        val launcherClass = param.classLoader.findClass("com.miui.fliphome.FlipLauncher")
        // onCreate 结束时列表可能还没 inflate 完（实测 findViewById 为 null），
        // 三个时机都尝试挂载，视图级去重保证只挂一次
        listOf(
            launcherClass.method("onCreate", Bundle::class.java),
            launcherClass.method("onResume"),
            launcherClass.method("onWindowFocusChanged", Boolean::class.javaPrimitiveType!!),
        ).forEach { target ->
            hook(target, after { chain, result ->
                attachDoubleTapLock(chain.thisObject as? Activity)
                result
            })
        }
        // 触摸路由追踪：记录参与派发的 fliphome 视图（定位时钟卡触摸被谁截走）
        runCatching {
            val viewGroupClass = param.classLoader.findClass("android.view.ViewGroup")
            hook(viewGroupClass.method("dispatchTouchEvent", MotionEvent::class.java)) { chain ->
                val event = chain.args[0] as? MotionEvent
                val receiver = chain.thisObject
                if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    // 时钟 widget 容器是异步 inflate 的：DOWN 到达时当场补挂整棵子树
                    if (receiver.javaClass.simpleName == "WatchOverlayGroupView") {
                        val root = receiver as? View ?: return@hook chain.proceed()
                        doubleTapHelper?.let {
                            it.clockWidgetRoot = root
                            it.attachDeep(root)
                        }
                    }
                }
                chain.proceed()
            }
        }.onFailure { log("hook dispatch trace failed", it) }

        // 时钟卡等 widget 的内容是异步挂载/刷新的，宿主每次 updateAppWidget 后
        // 立即补挂监听，保证新 inflate 出来的内部视图也在覆盖范围内
        runCatching {
            val hostClass = param.classLoader.findClass("android.appwidget.AppWidgetHostView")
            hook(hostClass.method("updateAppWidget", RemoteViews::class.java), after { chain, result ->
                val host = chain.thisObject as? View
                val grid = doubleTapOwner
                val helper = doubleTapHelper
                val inGrid = host != null && grid != null && isDescendantOf(host, grid)
                if (host != null && grid != null && helper != null && inGrid) {
                    helper.attachDeep(host)
                }
                result
            })
        }.onFailure { log("hook app widget host failed", it) }
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    // 网格项内是否包含小部件宿主视图（时钟卡等 widget 单元格），向下遍历
    private fun containsWidgetHost(view: View?): Boolean {
        if (view == null) return false
        if (view is android.appwidget.AppWidgetHostView) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsWidgetHost(view.getChildAt(i))) return true
            }
        }
        return false
    }

    // 时钟卡 = 标题为「时钟」的应用图标单元格（FlipHome 时钟图标带实时时间渲染）
    private fun isClockCard(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current.javaClass.name == "com.miui.fliphome.view.LauncherAppItem") {
                return containsTitle(current, "时钟")
            }
            current = current.parent as? View
        }
        return false
    }

    private fun containsTitle(view: View, title: String): Boolean {
        if (view is TextView && view.text.toString().trim() == title) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsTitle(view.getChildAt(i) ?: continue, title)) return true
            }
        }
        return false
    }

    // 时钟卡实际是 MAML 宿主（FlipMaMlHostView）渲染的独立 widget 容器，不在网格里
    private fun isInsideClockWidget(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current.javaClass.simpleName == "FlipMaMlHostView") return true
            current = current.parent as? View
        }
        return false
    }

    private fun findViewByClassName(root: View, simpleName: String): View? {
        if (root.javaClass.simpleName == simpleName) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewByClassName(root.getChildAt(i) ?: continue, simpleName)?.let { return it }
            }
        }
        return null
    }

    // 触摸目标是否位于小部件内部（宿主是祖先，向上遍历）
    private fun isInsideWidget(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current is android.appwidget.AppWidgetHostView) return true
            current = current.parent as? View
        }
        return false
    }

    private var doubleTapHelper: DoubleTapHelper? = null
    private var doubleTapOwner: View? = null
    private var gridLayoutHooked = false

    private fun attachDoubleTapLock(activity: Activity?) {
        val context = activity ?: return
        val gridId = context.resources.getIdentifier("recycle_view", "id", context.packageName)
        val touchTarget = runCatching { context.findViewById<View>(gridId) }.getOrNull()
        if (gridId == 0 || touchTarget == null) {
            log("double tap attach skipped: gridId=$gridId target=$touchTarget")
            return
        }
        if (doubleTapOwner === touchTarget && doubleTapHelper != null) {
            // 每次 attach 都重走子树：widget 内容是异步挂载的，新视图补挂监听
            doubleTapHelper!!.attachDeep(touchTarget)
            return
        }
        logInfo("[fliphome] double tap attached: ${touchTarget.javaClass.simpleName}")

        // 一个网格一个助手：深度挂到网格整棵子树，widget 内消费触摸并延迟转发单击，
        // 双击到来时取消单击并锁屏；图标与空白处保持原有行为
        val helper = DoubleTapHelper(context, touchTarget)
        doubleTapOwner = touchTarget
        doubleTapHelper = helper
        helper.attachDeep(touchTarget)
        // 时钟卡在独立的 widget 容器里（WatchOverlayGroupView/WidgetPagerView），
        // 和网格一起挂载，双击同样锁屏
        runCatching { context.window?.decorView }.getOrNull()?.let { decor ->
            val widgetRoot = findViewByClassName(decor, "WatchOverlayGroupView")
            if (widgetRoot != null) {
                helper.attachDeep(widgetRoot)
                logInfo("[fliphome] clock widget attached: ${widgetRoot.javaClass.simpleName}")
            }
        }
        // 网格子视图（含时钟卡单元格）是异步填充的，首次挂载时还不存在；
        // 每次网格布局后重走子树，新视图自动补挂（视图级去重保证开销恒定）
        if (!gridLayoutHooked) {
            gridLayoutHooked = true
            runCatching {
                val gridClass = touchTarget.javaClass
                hook(
                    gridClass.method(
                        "onLayout",
                        Boolean::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                    ),
                    after { chain, result ->
                        val grid = chain.thisObject as? View ?: return@after Unit
                        val helper = doubleTapHelper
                        if (grid === doubleTapOwner && helper != null) {
                            helper.attachDeep(grid)
                        }
                        result
                    },
                )
            }.onFailure { log("hook grid onLayout failed", it) }
        }
    }

    private class DoubleTapHelper(private val context: Context, private val grid: View) : View.OnTouchListener {
        private val handler = Handler(Looper.getMainLooper())
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var activeView: View? = null
        private var consumeMode = false
        private var doubleTapped = false
        private var pendingClick: Runnable? = null
        // 滑动重放：超过 touch slop 判定为滑动，把整段手势重放给时钟容器，翻页/滚动恢复原生行为
        var clockWidgetRoot: View? = null
        private var swiped = false
        private var replaying = false
        private var bufferedDown: MotionEvent? = null
        private var bufferedUp: MotionEvent? = null
        private var downRawX = 0f
        private var downRawY = 0f

        private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(event: MotionEvent): Boolean {
                // 双击确定：取消待转发的单击
                pendingClick?.let { handler.removeCallbacks(it) }
                pendingClick = null
                bufferedDown?.recycle()
                bufferedDown = null
                bufferedUp?.recycle()
                bufferedUp = null
                doubleTapped = true

                // widget / 时钟卡内的双击：直接锁屏
                if (consumeMode) {
                    grid.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    context.sendBroadcast(
                        Intent(LOCK_SCREEN_ACTION).putExtra(LOCK_SCREEN_TOGGLE_EXTRA, LOCK_SCREEN_TOGGLE_ID)
                    )
                    return true
                }

                // 坐标换算到网格空间再做命中检测
                val gridLocation = IntArray(2)
                grid.getLocationOnScreen(gridLocation)
                val gridX = event.rawX - gridLocation[0]
                val gridY = event.rawY - gridLocation[1]

                val hit = runCatching { grid.callMethod("findChildViewUnder", gridX, gridY) }.getOrNull()
                if (hit != null) {
                    val isWidget = containsWidgetHost(hit as? View)
                    val clickable = runCatching {
                        hit.callMethod("isClickable") as? Boolean == true ||
                            hit.callMethod("hasOnClickListeners") as? Boolean == true
                    }.getOrDefault(false)
                    // 应用图标不锁屏；时钟卡、widget 卡片与空白允许
                    val clockCard = isClockCard(hit as? View)
                    if (clickable && !isWidget && !clockCard) return false
                }
                grid.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                context.sendBroadcast(
                    Intent(LOCK_SCREEN_ACTION).putExtra(LOCK_SCREEN_TOGGLE_EXTRA, LOCK_SCREEN_TOGGLE_ID)
                )
                return true
            }
        })

        fun attachDeep(view: View) {
            if (doubleTapAttached.putIfAbsent(view, true) == null) {
                view.setOnTouchListener(this)
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) {
                        attachDeep(view.getChildAt(i) ?: continue)
                    }
                }
            } else if (view is ViewGroup) {
                // 根视图已挂过时仍要遍历孩子：子视图可能是异步填充后新加的
                for (i in 0 until view.childCount) {
                    attachDeep(view.getChildAt(i) ?: continue)
                }
            }
        }

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            // 重放中的事件放行，避免自己递归消费
            if (replaying) return false
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                doubleTapped = false
                consumeMode = isInsideWidget(view) || isClockCard(view) || isInsideClockWidget(view)
                activeView = view
                if (consumeMode) {
                    swiped = false
                    bufferedDown?.recycle()
                    bufferedDown = MotionEvent.obtain(event)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    detector.onTouchEvent(event)
                    return true
                }
            }
            if (!consumeMode) {
                detector.onTouchEvent(event)
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!swiped &&
                        (abs(event.rawX - downRawX) > slop || abs(event.rawY - downRawY) > slop)
                    ) {
                        swiped = true
                        replayDown()
                    }
                    if (swiped) forward(event) else detector.onTouchEvent(event)
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (swiped) {
                        forward(event)
                        swiped = false
                        return true
                    }
                    detector.onTouchEvent(event)
                    if (!doubleTapped) {
                        if (isInsideClockWidget(view)) {
                            // MAML 时钟卡没有标准 OnClickListener：延迟重放 DOWN+UP 给容器，
                            // 双击到来时取消（重放即触发原生单击行为）
                            bufferedUp = MotionEvent.obtain(event)
                            val down = bufferedDown
                            val up = bufferedUp
                            val runnable = Runnable {
                                if (down != null && up != null) {
                                    replayPair(down, up)
                                    down.recycle()
                                    up.recycle()
                                }
                                bufferedDown = null
                                bufferedUp = null
                            }
                            pendingClick = runnable
                            handler.postDelayed(runnable, 320L)
                        } else {
                            // 单击：延迟转发给可点击的祖先（双击时会取消）
                            val clickable = findClickableAncestor(view)
                            if (clickable != null) {
                                val runnable = Runnable { clickable.performClick() }
                                pendingClick = runnable
                                handler.postDelayed(runnable, 320L)
                            }
                        }
                    }
                    doubleTapped = false
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    swiped = false
                    bufferedDown?.recycle()
                    bufferedDown = null
                    bufferedUp?.recycle()
                    bufferedUp = null
                    return true
                }
            }
            return true
        }

        // 把事件换算到目标容器坐标后重放（绕过我们的监听，走原生派发）
        private fun replayPair(down: MotionEvent, up: MotionEvent) {
            val target = clockWidgetRoot ?: activeView ?: return
            replaying = true
            try {
                val downCopy = MotionEvent.obtain(down)
                rebase(downCopy, activeView, target)
                target.dispatchTouchEvent(downCopy)
                downCopy.recycle()
                val upCopy = MotionEvent.obtain(up)
                rebase(upCopy, activeView, target)
                target.dispatchTouchEvent(upCopy)
                upCopy.recycle()
            } finally {
                replaying = false
            }
        }

        private fun replayDown() {
            val target = clockWidgetRoot ?: activeView ?: return
            bufferedDown?.let { down ->
                val copy = MotionEvent.obtain(down)
                rebase(copy, activeView, target)
                replaying = true
                try {
                    target.dispatchTouchEvent(copy)
                } finally {
                    replaying = false
                }
                copy.recycle()
            }
            bufferedDown?.recycle()
            bufferedDown = null
        }

        private fun forward(event: MotionEvent) {
            val target = clockWidgetRoot ?: activeView ?: return
            val copy = MotionEvent.obtain(event)
            rebase(copy, activeView, target)
            replaying = true
            try {
                target.dispatchTouchEvent(copy)
            } finally {
                replaying = false
            }
            copy.recycle()
        }

        private fun rebase(event: MotionEvent, from: View?, to: View?) {
            if (from == null || to == null) return
            val fromLocation = IntArray(2)
            val toLocation = IntArray(2)
            from.getLocationOnScreen(fromLocation)
            to.getLocationOnScreen(toLocation)
            event.offsetLocation(
                (fromLocation[0] - toLocation[0]).toFloat(),
                (fromLocation[1] - toLocation[1]).toFloat(),
            )
        }

        private fun findClickableAncestor(view: View): View? {
            var current: View? = view
            while (current != null) {
                if (current.isClickable) return current
                current = current.parent as? View
            }
            return null
        }
    }

    private fun hookRecentsStyle(param: PackageReadyParam) {
        val layoutStyleClass = param.classLoader.findClass("com.miui.fliphome.recents.TaskStackViewLayoutStyle")
        val horizontalClass = param.classLoader.findClass("com.miui.fliphome.recents.TaskStackViewLayoutStyleHorizontal")
        val horizontalConstructor = horizontalClass.getDeclaredConstructor(Context::class.java).also {
            it.isAccessible = true
        }
        val verticalClass = param.classLoader.findClass("com.miui.fliphome.recents.TaskStackViewLayoutStyleVertical")
        val verticalConstructor = verticalClass.getDeclaredConstructor(Context::class.java).also {
            it.isAccessible = true
        }
        hook(layoutStyleClass.method("create", Int::class.java, Context::class.java), Hooker { chain ->
            val context = chain.args[1] as? Context ?: return@Hooker chain.proceed()
            when (prefInt(Prefs.FLIPHOME_RECENTS_STYLE, Prefs.RecentsLayoutStyle.DEFAULT.prefValue)) {
                Prefs.RecentsLayoutStyle.HORIZONTAL.prefValue -> horizontalConstructor.newInstance(context)
                Prefs.RecentsLayoutStyle.VERTICAL.prefValue -> verticalConstructor.newInstance(context)
                else -> chain.proceed()
            }
        })

        setupRecentsLayoutDetection(param.classLoader)
        hookRecentsHorizontalTargetTaskIndex(param)
        hookRecentsHorizontalSwipeDismissDirection(param)
    }

    private fun hookRecentsHorizontalTargetTaskIndex(param: PackageReadyParam) {
        val algorithmClass = param.classLoader.findClass("com.miui.fliphome.recents.views.TaskStackViewsAlgorithmHorizontal")
        hook(
            algorithmClass.method(
                "getTargetTaskViewIndex",
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ),
            Hooker { chain ->
                if (recentsLayoutStyle() != Prefs.RecentsLayoutStyle.HORIZONTAL) return@Hooker chain.proceed()
                val quickSwitch = chain.args.getOrNull(0) as? Boolean
                val target = chain.args.getOrNull(1) as? Int
                val running = chain.args.getOrNull(2) as? Int
                if (quickSwitch == false && target == -1 && running != null && running >= 0) {
                    running
                } else {
                    chain.proceed()
                }
            },
        )
    }

    private fun hookRecentsHorizontalSwipeDismissDirection(param: PackageReadyParam) {
        val verticalSwipeClass = param.classLoader.findClass("com.miui.fliphome.recents.views.VerticalSwipe")
        hook(verticalSwipeClass.method("getCurTransY"), Hooker { chain ->
            val result = chain.proceed()
            if (recentsLayoutStyle() != Prefs.RecentsLayoutStyle.HORIZONTAL) return@Hooker result
            val transY = result as? Float ?: return@Hooker result
            val scale = chain.thisObject.getField("mCurScale") as? Float ?: return@Hooker result
            if (scale < 0.999f) {
                -abs(transY)
            } else {
                result
            }
        })
    }

    private fun hookRecentsLongPressMenu(param: PackageReadyParam) {
        setupRecentsLayoutDetection(param.classLoader)
        val taskViewClass = param.classLoader.findClass("com.miui.fliphome.recents.views.TaskView")
        val taskStackViewClass = param.classLoader.findClass(TASK_STACK_VIEW_CLASS)
        val recentsContainerClass = param.classLoader.findClass(RECENTS_CONTAINER_CLASS)
        val taskClass = param.classLoader.findClass("com.android.systemui.shared.recents.model.Task")
        val utilsClass = param.classLoader.findClass("com.miui.fliphome.RecentsAndFSGestureUtils")
        val lockOrUnlockApp = utilsClass.method(
            "lockOrUnlockApp",
            taskClass,
            Boolean::class.javaPrimitiveType!!,
            Runnable::class.java,
        )

        hook(taskViewClass.method("onFinishInflate"), after { chain, result ->
            val taskView = chain.thisObject as? View ?: return@after result
            taskView.isLongClickable = true
            taskView.setOnLongClickListener {
                val task = runCatching { taskView.callMethod("getTask") }
                    .onFailure { log("getTask failed", it) }
                    .getOrNull()
                    ?: return@setOnLongClickListener false
                runCatching {
                    val packageName = task.packageName() ?: return@runCatching
                    if (recentsLayoutStyle() == Prefs.RecentsLayoutStyle.HORIZONTAL) {
                        taskView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        openApplicationInfo(taskView.context, packageName)
                    } else {
                        showRecentsTaskMenu(taskView, task, packageName, lockOrUnlockApp)
                    }
                }.onFailure { log("recents long press menu failed", it) }
                true
            }
            result
        })

        hook(taskViewClass.method("onDetachedFromWindow"), after { chain, result ->
            (chain.thisObject as? View)?.let { dismissRecentsTaskMenu(it) }
            result
        })

        hook(taskStackViewClass.method("setVisibility", Int::class.javaPrimitiveType!!), after { chain, result ->
            if (chain.args.firstOrNull() != View.VISIBLE) {
                dismissAllRecentsTaskMenus()
            }
            result
        })

        hook(recentsContainerClass.method("onBackPressed")) { chain ->
            if (hasRecentsTaskMenu()) {
                dismissAllRecentsTaskMenus()
            } else {
                chain.proceed()
            }
        }
    }

    private fun hookAppLongPressMenu(param: PackageReadyParam) {
        val fragmentClass = param.classLoader.findClass("com.miui.FlipLauncherFragment")
        val viewHolderClass = param.classLoader.findClass($$"com.miui.fliphome.adapter.FlipLauncherAdapter$FlipLauncherViewHolder")
        hook(fragmentClass.method("showShortcutMenu", viewHolderClass), after { chain, result ->
            val fragment = chain.thisObject
            val holder = chain.args.firstOrNull() ?: return@after result
            val shortcutInfo = holder.getField("mShortcutInfo") ?: return@after result
            val packageName = shortcutInfo.callString("getPackageName") ?: return@after result
            val componentName = shortcutInfo.callMethod("getComponentName") as? ComponentName
            val user = shortcutInfo.callMethod("getUser") as? UserHandle
            val shortcutMenu = fragment.getField("mShortcutMenu") as? LinearLayout ?: return@after result
            extendNativeAppShortcutMenu(shortcutMenu, fragment, packageName, componentName, user)
            result
        })
    }

    private fun hookWidgetImport(param: PackageReadyParam) {
        val flipAppClass = param.classLoader.findClass("com.miui.fliphome.FlipApplication")
        val flipMaMlWidgetCompatClass = param.classLoader.findClass("com.miui.fliphome.widget.ui.maml.FlipMaMlWidgetCompat")
        val getFlipAppInstance: Method = flipAppClass.method("getInstance")
        val getResDirMethod: Method = flipMaMlWidgetCompatClass.method("getResDir", Context::class.java)

        var widgetSettingsActivityRef = java.lang.ref.WeakReference<Activity>(null)

        var cachedResDir: File? = null
        fun getResDir(): File {
            return cachedResDir ?: run {
                val app = getFlipAppInstance.invoke(null)
                val dpCtx = (app as Context).createDeviceProtectedStorageContext()
                File(getResDirMethod.invoke(null, dpCtx) as String).also { cachedResDir = it }
            }
        }

        fun deleteWidgetFiles(id: String) {
            runCatching {
                val resDir = getResDir()
                resDir.listFiles()?.forEach { file ->
                    if (file.nameWithoutExtension.equals(id, ignoreCase = true)) {
                        if (file.isDirectory) file.deleteRecursively() else file.delete()
                    }
                }
            }.onFailure { log("deleteWidgetFiles failed: $id", it) }
        }

        fun isImportedWidget(id: String): Boolean = id.startsWith(WIDGET_ID_PREFIX, ignoreCase = true)

        // append custom widgets to loadAllWidget result
        val flipWatchDefaultConfigClass = param.classLoader.findClass("com.miui.fliphome.widget.model.FlipWatchDefaultConfig")
        val loadSingleWidgetMethod: java.lang.reflect.Method = flipWatchDefaultConfigClass.method("loadSingleWidget", String::class.java)
        hook(flipWatchDefaultConfigClass.method("loadAllWidget"), after { _, result ->
            @Suppress("UNCHECKED_CAST")
            val list = (result as? MutableList<Any?>)
                ?: (result as? List<Any?>)?.toMutableList()
                ?: return@after result
            val resDir = runCatching { getResDir() }.getOrNull() ?: return@after list
            val existingIds = list.mapNotNullTo(HashSet()) { (it?.getField("mFileName") as? String)?.lowercase() }
            val importedIds = resDir.listFiles { f ->
                f.isFile && f.name.startsWith(WIDGET_ID_PREFIX, ignoreCase = true) && f.extension.equals("mtz", ignoreCase = true)
            }?.map { it.nameWithoutExtension } ?: emptyList()

            importedIds.forEach { id ->
                val idKey = id.lowercase()
                if (idKey in existingIds) return@forEach
                val extractedDir = File(resDir, id)
                if (extractedDir.isDirectory) {
                    runCatching { extractedDir.deleteRecursively() }
                        .onFailure { log("delete extracted widget dir failed: $id", it) }
                }
                val widgetInfo = runCatching {
                    loadSingleWidgetMethod.invoke(null, id)
                }.onFailure { log("loadSingleWidget failed: $id", it) }.getOrNull()
                if (widgetInfo != null) {
                    runCatching { widgetInfo.setField("mShowInSetPage", list.size) }
                    existingIds.add(idKey)
                    list.add(widgetInfo)
                } else {
                    deleteWidgetFiles(id)
                }
            }
            list
        })

        // receive import requests from PA via ContentProvider IPC
        val flipHomeProviderClass = param.classLoader.findClass("com.miui.fliphome.FlipHomeProvider")
        hook(flipHomeProviderClass.method("call", String::class.java, String::class.java, android.os.Bundle::class.java), Hooker { chain ->
            val callingPackage = chain.thisObject.callMethod("getCallingPackage") as? String
            if (callingPackage != PA_PACKAGE) return@Hooker chain.proceed()
            val method = chain.args[0] as? String
            if (method != METHOD_IMPORT) return@Hooker chain.proceed()
            val destName = chain.args[1] as? String
            @Suppress("DEPRECATION")
            val uri = (chain.args[2] as? android.os.Bundle)?.getParcelable<Uri>("uri")
            if (destName == null || uri == null) {
                log("FlipHomeProvider import: missing destName or uri")
                return@Hooker android.os.Bundle().apply { putBoolean("success", false) }
            }
            val context = chain.thisObject.callMethod("getContext") as? Context
                ?: return@Hooker android.os.Bundle().apply { putBoolean("success", false) }
            runCatching {
                val resDir = getResDir()
                resDir.mkdirs()
                if (!copyMtzFromUri(uri, context.contentResolver, resDir, destName)) {
                    log("FlipHomeProvider import: rejected input destName=$destName")
                    return@Hooker android.os.Bundle().apply { putBoolean("success", false) }
                }
            }.onFailure {
                log("FlipHomeProvider import failed", it)
                return@Hooker android.os.Bundle().apply { putBoolean("success", false) }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val vm = runCatching { widgetSettingsActivityRef.get()?.getField("mViewModel") }.getOrNull() ?: return@post
                vm.setField("mAllWidgets", null)
                vm.callMethod("refreshShowListAsync")
            }
            android.os.Bundle().apply { putBoolean("success", true) }
        })

        // add import entry point to action bar; track current Activity for IPC refresh
        val widgetSettingsActivityClass = param.classLoader.findClass("com.miui.fliphome.settings.widget.WidgetSettingsActivity")
        hook(widgetSettingsActivityClass.method("onCreate", android.os.Bundle::class.java), after { chain, result ->
            val activity = chain.thisObject as? Activity ?: return@after result
            widgetSettingsActivityRef = java.lang.ref.WeakReference(activity)
            val actionBar = runCatching { activity.callMethod("getAppCompatActionBar") }.getOrNull()
            if (actionBar != null) {
                val actions = createPickerButton(activity) {
                    Thread {
                        val active = runCatching {
                            val result = activity.contentResolver.call(
                                PA_PROVIDER_AUTHORITY.toUri(),
                                METHOD_PING,
                                null,
                                null
                            )
                            result?.getBoolean("active", false) == true
                        }.getOrElse { false }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (!active) {
                                Toast.makeText(activity, "智能助理外屏小部件选择器未开启！", Toast.LENGTH_SHORT).show()
                            } else {
                                runCatching { startPersonalAssistantPicker(activity) }
                                    .onFailure { e -> log("startPersonalAssistantPicker failed", e) }
                            }
                        }
                    }.start()
                }
                runCatching { actionBar.callMethod("setEndView", actions) }
                    .onFailure { log("setEndView failed", it) }
            }
            result
        })

        // add long-press delete on custom widget items
        val widgetChildAdapterClass = param.classLoader.findClass("com.miui.fliphome.settings.widget.WidgetChildAdapter")
        val childViewHolderClass = param.classLoader.findClass($$"com.miui.fliphome.settings.widget.WidgetChildAdapter$ChildViewHolder")
        hook(widgetChildAdapterClass.method("onBindViewHolder", childViewHolderClass, Int::class.javaPrimitiveType!!), after { chain, result ->
            val adapter = chain.thisObject
            val holder = chain.args[0] ?: return@after result
            val position = chain.args[1] as? Int ?: return@after result
            val ivPreview = holder.getField("ivPreview") as? ImageView ?: return@after result
            @Suppress("UNCHECKED_CAST")
            val list = adapter.getField("mList") as? List<Any?> ?: return@after result
            val item = list.getOrNull(position) ?: return@after result
            val id = item.getField("id") as? String ?: return@after result
            if (!isImportedWidget(id)) {
                ivPreview.setOnLongClickListener(null)
                return@after result
            }

            ivPreview.setOnLongClickListener { view ->
                runCatching {
                    val builderClass = view.context.classLoader.findClass($$"miuix.appcompat.app.AlertDialog$Builder")
                    val builder = builderClass.getConstructor(Context::class.java).newInstance(view.context)
                    val listener = DialogInterface.OnClickListener { _, _ ->
                        runCatching {
                            deleteWidgetFiles(id)
                            adapter.getField("mEditor")?.callMethod("removeWidget", item)
                            val vm = widgetSettingsActivityRef.get()?.getField("mViewModel")
                            if (vm != null) {
                                vm.setField("mAllWidgets", null)
                                vm.callMethod("refreshShowListAsync")
                            }
                        }.onFailure { log("delete widget failed: $id", it) }
                    }
                    builder.callMethod("setTitle", "删除小部件")
                    builder.callMethod("setMessage", "确认删除小部件？")
                    builder.callMethod("setPositiveButton", "删除", listener)
                    builder.callMethod("setNegativeButton", "取消", null)
                    builder.callMethod("show")
                }.onFailure {
                    log("delete confirm dialog failed", it)
                    Toast.makeText(view.context, "删除确认框打开失败", Toast.LENGTH_SHORT).show()
                }
                true
            }
            result
        })

        // imported widgets may not provide zh_CN/en_US preview variants
        val widgetViewModelClass = param.classLoader.findClass("com.miui.fliphome.settings.widget.WidgetViewModel")
        val flipWidgetInfoClass = param.classLoader.findClass("com.miui.fliphome.widget.FlipWidgetInfo")
        hook(widgetViewModelClass.method("getPreviewPathOfLanguage", flipWidgetInfoClass), Hooker { chain ->
            val info = chain.args[0] ?: return@Hooker chain.proceed()
            val id = info.getField("mFileName") as? String ?: return@Hooker chain.proceed()
            if (!isImportedWidget(id)) return@Hooker chain.proceed()
            val isDarkMode = chain.thisObject.getField("isDarkMode") as? Boolean ?: false
            val path = if (isDarkMode) {
                info.getField("mDarkPreviewPath") as? String
            } else {
                info.getField("mLightPreviewPath") as? String
            }
            path ?: chain.proceed()
        })
    }

    private fun createPickerButton(context: Context, onClick: () -> Unit): LinearLayout {
        val tv = TypedValue()
        context.theme.resolveAttribute(android.R.attr.colorPrimary, tv, true)
        val density = context.resources.displayMetrics.density
        val button = TextView(context).apply {
            text = "添加"
            textSize = 15f
            setTextColor(tv.data)
            gravity = Gravity.CENTER
            val hPad = (16 * density).toInt()
            val minSize = (48 * density).toInt()
            setPadding(hPad, 0, hPad, 0)
            minWidth = minSize
            minHeight = minSize
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(button)
        }
    }

    private fun startPersonalAssistantPicker(context: Context) {
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                component = ComponentName(PA_PACKAGE, PA_PICKER_ACTIVITY)
                putExtra("openSource", 2)
                putExtra("isCanDrag", true)
                putExtra("picker_tip_source", 10)
                putExtra(EXTRA_TARGET, TARGET_FLIPHOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    private fun copyMtzFromUri(uri: Uri, contentResolver: ContentResolver, resDir: File, destName: String): Boolean {
        val baseName = destName.substringBeforeLast('.')
        val destFile = File(resDir, destName)
        File(resDir, baseName).takeIf { it.isDirectory }?.deleteRecursively()
        val input = contentResolver.openInputStream(uri) ?: return false
        input.use { destFile.outputStream().use { out -> it.copyTo(out) } }
        return true
    }

    private fun extendNativeAppShortcutMenu(
        shortcutMenu: LinearLayout,
        fragment: Any,
        packageName: String,
        componentName: ComponentName?,
        user: UserHandle?,
    ) {
        val context = shortcutMenu.context
        val originalRow = prepareNativeAppShortcutMenu(shortcutMenu)
        shortcutMenu.setOnClickListener(null)
        shortcutMenu.isClickable = false
        originalRow?.apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                removeNativeAppShortcut(shortcutMenu, fragment)
            }
        }
        shortcutMenu.removeTaggedChildren(APP_SHORTCUT_EXTRA_MENU_TAG)
        shortcutMenu.addView(createNativeAppShortcutMenuRow(
            context = context,
            referenceRow = originalRow,
            title = "应用信息",
            onClick = {
                openApplicationInfo(context, packageName, componentName, user)
                runCatching { fragment.callMethod("hideShortcutMenu") }
            },
        ))
    }

    private fun removeNativeAppShortcut(shortcutMenu: View, fragment: Any) {
        runCatching {
            val shortcut = shortcutMenu.callMethod("getCurrentShortcut") ?: return@runCatching
            val holderPosition = shortcutMenu.callMethod("getHolderPosition") as? Int ?: -1
            fragment.getField("mAppPresenter")?.callMethod("removeApp", shortcut)
            fragment.getField("mAdapter")?.callMethod("onDeleteAppItem", holderPosition, shortcut)
        }.onFailure { log("removeNativeAppShortcut failed", it) }
        runCatching { fragment.callMethod("hideShortcutMenu") }
            .onFailure { log("hideShortcutMenu failed", it) }
    }

    private fun prepareNativeAppShortcutMenu(shortcutMenu: LinearLayout): LinearLayout? {
        (0 until shortcutMenu.childCount)
            .map { shortcutMenu.getChildAt(it) }
            .filterIsInstance<LinearLayout>()
            .firstOrNull { it.tag == APP_SHORTCUT_ORIGINAL_MENU_TAG }
            ?.let {
                shortcutMenu.orientation = LinearLayout.VERTICAL
                return it
            }
        if ((0 until shortcutMenu.childCount).any { shortcutMenu.getChildAt(it).tag == APP_SHORTCUT_ORIGINAL_MENU_TAG }) {
            shortcutMenu.orientation = LinearLayout.VERTICAL
            return null
        }
        val originalChildren = (0 until shortcutMenu.childCount).map { shortcutMenu.getChildAt(it) }
        if (originalChildren.isEmpty()) {
            shortcutMenu.orientation = LinearLayout.VERTICAL
            return null
        }
        shortcutMenu.removeAllViews()
        shortcutMenu.orientation = LinearLayout.VERTICAL
        val originalRow = LinearLayout(shortcutMenu.context).apply {
            tag = APP_SHORTCUT_ORIGINAL_MENU_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            originalChildren.forEach { child ->
                addView(child, child.layoutParams ?: LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
            }
        }
        shortcutMenu.addView(originalRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return originalRow
    }

    private fun ViewGroup.removeTaggedChildren(tag: String) {
        for (index in childCount - 1 downTo 0) {
            if (getChildAt(index).tag == tag) {
                removeViewAt(index)
            }
        }
    }

    private inline fun <reified T : View> ViewGroup.firstChildOfType(): T? {
        return (0 until childCount).firstNotNullOfOrNull { getChildAt(it) as? T }
    }

    private fun ViewGroup.LayoutParams.copyLayoutParams(): LinearLayout.LayoutParams {
        return when (this) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(this)
            is ViewGroup.MarginLayoutParams -> LinearLayout.LayoutParams(width, height).also {
                it.setMargins(leftMargin, topMargin, rightMargin, bottomMargin)
            }
            else -> LinearLayout.LayoutParams(width, height)
        }
    }

    private fun createNativeAppShortcutMenuRow(
        context: Context,
        referenceRow: LinearLayout?,
        title: String,
        onClick: () -> Unit,
    ): View {
        val referenceIcon = referenceRow?.firstChildOfType<ImageView>()
        val referenceText = referenceRow?.firstChildOfType<TextView>()
        return LinearLayout(context).apply {
            tag = APP_SHORTCUT_EXTRA_MENU_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = referenceRow?.gravity ?: Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(
                referenceRow?.paddingLeft ?: 0,
                referenceRow?.paddingTop ?: 0,
                referenceRow?.paddingRight ?: 0,
                referenceRow?.paddingBottom ?: 0,
            )
            setOnClickListener { onClick() }

            addView(ImageView(context).apply {
                setImageDrawable(context.systemHomeDrawable(APP_DETAILS_ICON))
                scaleType = referenceIcon?.scaleType ?: ImageView.ScaleType.CENTER_INSIDE
                imageTintList = referenceIcon?.imageTintList
                setPadding(
                    referenceIcon?.paddingLeft ?: 0,
                    referenceIcon?.paddingTop ?: 0,
                    referenceIcon?.paddingRight ?: 0,
                    referenceIcon?.paddingBottom ?: 0,
                )
            }, referenceIcon?.layoutParams?.copyLayoutParams() ?: LinearLayout.LayoutParams(24.dp(context), 24.dp(context)))
            addView(TextView(context).apply {
                text = title
                if (referenceText != null) {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, referenceText.textSize)
                    setTextColor(referenceText.textColors)
                    typeface = referenceText.typeface
                    includeFontPadding = referenceText.includeFontPadding
                    gravity = referenceText.gravity
                    maxLines = referenceText.maxLines
                    setPadding(
                        referenceText.paddingLeft,
                        referenceText.paddingTop,
                        referenceText.paddingRight,
                        referenceText.paddingBottom,
                    )
                } else {
                    textSize = 14f
                    setTextColor(context.getColorId("shortcut_menu_text_color", Color.rgb(32, 32, 32)))
                    maxLines = 1
                    includeFontPadding = false
                    gravity = Gravity.CENTER_VERTICAL
                }
            }, referenceText?.layoutParams?.copyLayoutParams() ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                leftMargin = 8.dp(context)
            })
            layoutParams = (referenceRow?.layoutParams?.copyLayoutParams()
                ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)).apply {
                topMargin = 16.dp(context)
            }
        }
    }

    private fun showRecentsTaskMenu(
        taskView: View,
        task: Any,
        packageName: String,
        lockOrUnlockApp: Method,
    ) {
        val context = taskView.context
        dismissRecentsTaskMenu(taskView)
        val menuState = enterRecentsMenuMode(taskView)
        val cleanupAutoDismiss = installRecentsTaskMenuAutoDismiss(taskView)

        lateinit var popup: PopupWindow
        var isDismissing = false
        val dismissWithAnimation = {
            if (!isDismissing) {
                isDismissing = true
                animateMenuContainerDismiss(popup.contentView) {
                    popup.dismiss()
                }
            }
        }
        val contentView = createRecentsTaskMenuView(
            context = context,
            task = task,
            packageName = packageName,
            taskView = taskView,
            lockOrUnlockApp = lockOrUnlockApp,
            dismissWithAnimation = dismissWithAnimation,
        )
        popup = PopupWindow(context).apply {
            this.contentView = contentView
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.MATCH_PARENT
            isFocusable = false
            isOutsideTouchable = true
            elevation = 12.dp(context).toFloat()
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            setOnDismissListener {
                cleanupAutoDismiss()
                restoreRecentsMenuMode(menuState)
                if (recentsTaskMenus[taskView]?.popup === popup) {
                    recentsTaskMenus.remove(taskView)
                }
            }
        }
        recentsTaskMenus[taskView] = RecentsTaskMenuHandle(popup, dismissWithAnimation)
        popup.showAtLocation(taskView.rootView, Gravity.TOP or Gravity.START, 0, 0)
        taskView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun installRecentsTaskMenuAutoDismiss(taskView: View): () -> Unit {
        val rootView = taskView.rootView
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                dismissRecentsTaskMenu(taskView)
            }
        }
        val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!taskView.isAttachedToWindow || !taskView.isShown || !rootView.isShown) {
                dismissRecentsTaskMenu(taskView)
            }
        }
        taskView.addOnAttachStateChangeListener(attachListener)
        rootView.viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)
        return {
            taskView.removeOnAttachStateChangeListener(attachListener)
            rootView.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(globalLayoutListener)
        }
    }

    private fun dismissRecentsTaskMenu(taskView: View) {
        recentsTaskMenus[taskView]?.dismiss()
    }

    private fun dismissAllRecentsTaskMenus() {
        recentsTaskMenus.keys.toList().forEach { dismissRecentsTaskMenu(it) }
    }

    private fun hasRecentsTaskMenu(): Boolean {
        return recentsTaskMenus.values.any { it.popup.isShowing }
    }

    private fun createRecentsTaskMenuView(
        context: Context,
        task: Any,
        packageName: String,
        taskView: View,
        lockOrUnlockApp: Method,
        dismissWithAnimation: () -> Unit,
    ): View {
        val isLocked = task.isLocked()
        return FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dismissWithAnimation() }

            val itemSize = 56.dp(context)
            val minMargin = 8.dp(context)
            val positions = calculateRecentsMenuPositions(context, taskView, itemSize, minMargin)
            addView(
                createMenuItem(
                    context = context,
                    iconRes = context.drawableId(
                        if (isLocked) "ic_task_unlock" else "ic_task_lock",
                        if (isLocked) android.R.drawable.ic_menu_revert else android.R.drawable.ic_lock_idle_lock,
                    ),
                    contentDescription = if (isLocked) "解锁" else "锁定",
                    itemSize = itemSize,
                    pivotX = positions[0].pivotX,
                    pivotY = positions[0].pivotY,
                    onClick = {
                        toggleTaskLock(taskView, task, lockOrUnlockApp, !isLocked)
                        dismissWithAnimation()
                    },
                ),
                FrameLayout.LayoutParams(itemSize, itemSize).apply {
                    leftMargin = positions[0].x
                    topMargin = positions[0].y
                },
            )
            addView(
                createMenuItem(
                    context = context,
                    iconRes = context.drawableId("ic_task_setting", android.R.drawable.ic_menu_info_details),
                    contentDescription = "应用信息",
                    itemSize = itemSize,
                    pivotX = positions[1].pivotX,
                    pivotY = positions[1].pivotY,
                    onClick = {
                        openApplicationInfo(context, packageName)
                        dismissRecentsToHome(taskView)
                        dismissWithAnimation()
                    },
                ),
                FrameLayout.LayoutParams(itemSize, itemSize).apply {
                    leftMargin = positions[1].x
                    topMargin = positions[1].y
                },
            )
        }
    }

    private fun calculateRecentsMenuPositions(
        context: Context,
        taskView: View,
        itemSize: Int,
        minMargin: Int,
    ): List<MenuItemPosition> {
        val anchor = createRecentsMenuAnchor(context, taskView, itemSize, minMargin)
        val centerBaseY = (anchor.taskCenterY + anchor.itemSize * 0.14f).toInt()
        val centerFirstY = (centerBaseY - anchor.itemSize * 1.2f).toInt()
        val rawPositions = when {
            centerFirstY < anchor.minMargin -> {
                val y1 = (anchor.taskBottom - anchor.itemSize * 0.3f).toInt()
                val y2 = (y1 + anchor.itemSize * 0.8f).toInt()
                if (anchor.showAtRight) {
                    listOf(
                        anchor.positionNearRight(y1, 0.5f, anchor.taskBottom - y1 - anchor.itemSize * 2),
                        anchor.positionNearRight(y2, -0.5f, anchor.taskBottom - y2 - anchor.itemSize * 2),
                    )
                } else {
                    listOf(
                        anchor.positionNearLeft(y1, -1.5f, anchor.taskBottom - y1 - anchor.itemSize * 2),
                        anchor.positionNearLeft(y2, -0.5f, anchor.taskBottom - y2 - anchor.itemSize * 2),
                    )
                }
            }
            centerBaseY + anchor.itemSize > anchor.screenHeight - anchor.minMargin -> {
                val y2 = (anchor.taskTop - anchor.itemSize * 0.7f).toInt()
                val y1 = (y2 - anchor.itemSize * 0.8f).toInt()
                if (anchor.showAtRight) {
                    listOf(
                        anchor.positionNearRight(y1, -0.5f, anchor.taskTop - y1 + anchor.itemSize * 2),
                        anchor.positionNearRight(y2, 0.5f, anchor.taskTop - y2 + anchor.itemSize * 2),
                    )
                } else {
                    listOf(
                        anchor.positionNearLeft(y1, -0.5f, anchor.taskTop - y1 + anchor.itemSize * 2),
                        anchor.positionNearLeft(y2, -1.5f, anchor.taskTop - y2 + anchor.itemSize * 2),
                    )
                }
            }
            else -> {
                val x = if (anchor.showAtRight) {
                    (anchor.taskRight + anchor.itemSize * 0.8f).toInt()
                } else {
                    (anchor.taskLeft - anchor.itemSize * 1.8f).toInt()
                }
                listOf(
                    anchor.positionCentered(x, centerFirstY),
                    anchor.positionCentered(x, centerBaseY),
                )
            }
        }
        val maxX = (anchor.screenWidth - anchor.itemSize - anchor.minMargin).coerceAtLeast(anchor.minMargin)
        val maxY = (anchor.screenHeight - anchor.itemSize - anchor.minMargin).coerceAtLeast(anchor.minMargin)
        return rawPositions.map { position ->
            position.copy(
                x = position.x.coerceIn(anchor.minMargin, maxX),
                y = position.y.coerceIn(anchor.minMargin, maxY),
            )
        }
    }

    private fun createRecentsMenuAnchor(
        context: Context,
        taskView: View,
        itemSize: Int,
        minMargin: Int,
    ): RecentsMenuAnchor {
        val rootView = taskView.rootView
        val rootGroup = rootView as? ViewGroup
        val taskBounds = Rect(0, 0, taskView.width, taskView.height)
        rootGroup?.offsetDescendantRectToMyCoords(taskView, taskBounds)
        val screenWidth = rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val screenHeight = rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val stackBounds = (taskView.findTaskStackView() as? View)?.let { stackView ->
            Rect(0, 0, stackView.width, stackView.height).also {
                rootGroup?.offsetDescendantRectToMyCoords(stackView, it)
            }
        }
        val taskCenterX = taskBounds.left + taskView.width / 2
        return RecentsMenuAnchor(
            taskLeft = taskBounds.left,
            taskTop = taskBounds.top,
            taskRight = taskBounds.right,
            taskBottom = taskBounds.bottom,
            taskCenterY = taskBounds.top + taskView.height / 2,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            itemSize = itemSize,
            minMargin = minMargin,
            showAtRight = taskCenterX <= (stackBounds?.centerX() ?: (screenWidth / 2)),
        )
    }

    private fun RecentsMenuAnchor.positionNearRight(y: Int, xOffsetItems: Float, pivotY: Int): MenuItemPosition {
        val x = (taskRight + itemSize * xOffsetItems).toInt()
        return MenuItemPosition(
            x = x,
            y = y,
            pivotX = taskRight - itemSize * 2 - x,
            pivotY = pivotY,
        )
    }

    private fun RecentsMenuAnchor.positionNearLeft(y: Int, xOffsetItems: Float, pivotY: Int): MenuItemPosition {
        val x = (taskLeft + itemSize * xOffsetItems).toInt()
        return MenuItemPosition(
            x = x,
            y = y,
            pivotX = taskLeft + itemSize * 2 - x,
            pivotY = pivotY,
        )
    }

    private fun RecentsMenuAnchor.positionCentered(x: Int, y: Int): MenuItemPosition {
        return MenuItemPosition(
            x = x,
            y = y,
            pivotX = if (showAtRight) taskRight - itemSize - x else taskLeft + itemSize - x,
            pivotY = taskCenterY - y,
        )
    }

    private fun animateMenuContainerDismiss(contentView: View?, endAction: () -> Unit) {
        val container = contentView as? ViewGroup ?: return endAction()
        val menuItems = (0 until container.childCount).map { container.getChildAt(it) }
            .filter { it is ImageView || it is LinearLayout }
        if (menuItems.isEmpty()) {
            endAction()
            return
        }
        var remaining = menuItems.size
        menuItems.forEach { item ->
            item.animate().cancel()
            item.animate()
                .alpha(0f)
                .scaleX(0.6f)
                .scaleY(0.6f)
                .setDuration(125L)
                .withEndAction {
                    remaining -= 1
                    if (remaining == 0) {
                        endAction()
                    }
                }
                .start()
        }
    }

    private fun openApplicationInfo(
        context: Context,
        packageName: String,
        componentName: ComponentName? = null,
        user: UserHandle? = null,
    ) {
        if (componentName != null && user != null) {
            val launcherApps = context.getSystemService(LauncherApps::class.java)
            val started = runCatching {
                launcherApps?.startAppDetailsActivity(componentName, user, null, null)
            }.isSuccess
            if (started) return
        }
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = "package:$packageName".toUri()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    private fun enterRecentsMenuMode(taskView: View): RecentsMenuState {
        val taskStackView = taskView.findTaskStackView()
        val taskViews = taskStackView?.taskViews().orEmpty().map { view ->
            TaskViewState(
                view = view,
                visibility = view.visibility,
                alpha = view.alpha,
                translationZ = view.translationZ,
                importantForAccessibility = view.importantForAccessibility,
            )
        }
        runCatching { taskStackView?.callMethod("setIsShowingMenu", true) }
        taskViews.forEach { state ->
            state.view.animate().cancel()
            if (state.view === taskView) {
                state.view.translationZ = 10f
            } else {
                state.view.alpha = 0f
                state.view.visibility = View.INVISIBLE
                state.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }
        return RecentsMenuState(taskStackView, taskViews)
    }

    private fun restoreRecentsMenuMode(state: RecentsMenuState) {
        runCatching { state.taskStackView?.callMethod("setIsShowingMenu", false) }
        state.taskViews.forEach { viewState ->
            viewState.view.animate().cancel()
            viewState.view.visibility = viewState.visibility
            viewState.view.alpha = viewState.alpha
            viewState.view.translationZ = viewState.translationZ
            viewState.view.importantForAccessibility = viewState.importantForAccessibility
        }
    }

    private fun createMenuItem(
        context: Context,
        iconRes: Int,
        contentDescription: String,
        itemSize: Int,
        pivotX: Int,
        pivotY: Int,
        onClick: () -> Unit,
    ): View {
        return ImageView(context).apply {
            isClickable = true
            isFocusable = true
            this.contentDescription = contentDescription
            setPadding(14.dp(context), 14.dp(context), 14.dp(context), 14.dp(context))
            background = context.drawableOrCircle(RECENTS_MENU_BACKGROUND, itemSize)
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setOnClickListener { onClick() }
            this.pivotX = pivotX.toFloat()
            this.pivotY = pivotY.toFloat()
            alpha = 0f
            scaleX = 0.6f
            scaleY = 0.6f
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180L).start()
        }
    }

    private fun toggleTaskLock(
        taskView: View,
        task: Any,
        lockOrUnlockApp: Method,
        toLock: Boolean,
    ) {
        runCatching {
            lockOrUnlockApp.invoke(null, task, toLock, Runnable {
                runCatching {
                    taskView.callMethod("getHeaderView")?.callMethod("showOrHideLockImageView", toLock)
                    taskView.performHapticFeedback(1)
                }.onFailure { log("toggleTaskLock callback failed", it) }
            })
        }.onFailure { log("toggleTaskLock failed", it) }
    }

    private fun Any.packageName(): String? {
        return listOf("key", "cti1Key", "cti2Key").firstNotNullOfOrNull { fieldName ->
            val key = runCatching { getField(fieldName) }.getOrNull()
            (runCatching { key?.callMethod("getComponent") }.getOrNull() as? ComponentName)?.packageName
        }
    }

    private fun Any.isLocked(): Boolean = getField("isLocked") as? Boolean ?: false

    private fun Any.callString(methodName: String): String? {
        return runCatching { callMethod(methodName) as? String }.getOrNull()
    }

    private var getFlipAppInstance: Method? = null
    private var getBaseGesture: Method? = null
    private var getLayoutStyle: Method? = null
    private var horizontalStyleClass: Class<*>? = null
    private var verticalStyleClass: Class<*>? = null
    private var recentsLayoutDetectionReady = false

    private fun setupRecentsLayoutDetection(cl: ClassLoader) {
        if (recentsLayoutDetectionReady) return

        val appClass = cl.loadClass("com.miui.fliphome.FlipApplication")
        getFlipAppInstance = appClass.getMethod("getInstance")
        getBaseGesture = appClass.getMethod("getBaseGestureImpl")
        getLayoutStyle = cl.loadClass("com.miui.fliphome.gesture.BaseGestureImpl")
            .getMethod("getTaskStackViewLayoutStyle")
        horizontalStyleClass = cl.loadClass("com.miui.fliphome.recents.TaskStackViewLayoutStyleHorizontal")
        verticalStyleClass = cl.loadClass("com.miui.fliphome.recents.TaskStackViewLayoutStyleVertical")
        recentsLayoutDetectionReady = true
    }

    private fun recentsLayoutStyle(): Prefs.RecentsLayoutStyle {
        if (!recentsLayoutDetectionReady) return Prefs.RecentsLayoutStyle.DEFAULT
        return runCatching {
            val app = getFlipAppInstance?.invoke(null) ?: return Prefs.RecentsLayoutStyle.DEFAULT
            val gesture = getBaseGesture?.invoke(app) ?: return Prefs.RecentsLayoutStyle.DEFAULT
            val style = getLayoutStyle?.invoke(gesture)
            if (horizontalStyleClass?.isInstance(style) == true) Prefs.RecentsLayoutStyle.HORIZONTAL
            else if (verticalStyleClass?.isInstance(style) == true) Prefs.RecentsLayoutStyle.VERTICAL
            else Prefs.RecentsLayoutStyle.DEFAULT
        }.getOrDefault(Prefs.RecentsLayoutStyle.DEFAULT)
    }

    private fun View.findTaskStackView(): Any? {
        return findParentByClassName(TASK_STACK_VIEW_CLASS)
    }

    private fun View.findRecentsContainer(): Any? {
        return findParentByClassName(RECENTS_CONTAINER_CLASS)
    }

    private fun View.findParentByClassName(className: String): Any? {
        var currentParent = this.parent
        while (currentParent != null) {
            if (currentParent.javaClass.name == className) {
                return currentParent
            }
            currentParent = currentParent.parent
        }
        return null
    }

    private fun dismissRecentsToHome(taskView: View) {
        runCatching {
            taskView.findRecentsContainer()?.callMethod("dismissRecentsToHome", true)
        }
    }

    private fun Any.taskViews(): List<View> {
        return (runCatching { callMethod("getTaskViews") }.getOrNull() as? Iterable<*>)
            ?.filterIsInstance<View>()
            .orEmpty()
    }

    private fun Context.drawableId(name: String, fallback: Int): Int {
        return resources.getIdentifier(name, "drawable", packageName).takeIf { it != 0 } ?: fallback
    }

    private fun Context.systemHomeDrawable(name: String): android.graphics.drawable.Drawable? {
        return runCatching {
            val homeContext = createPackageContext(SYSTEM_HOME_PACKAGE, 0)
            val resId = homeContext.resources.getIdentifier(name, "drawable", SYSTEM_HOME_PACKAGE)
            if (resId != 0) homeContext.getDrawable(resId) else null
        }.getOrNull()
    }

    private fun Context.getColorId(name: String, fallback: Int): Int {
        val resId = resources.getIdentifier(name, "color", packageName)
        return if (resId != 0) getColor(resId) else fallback
    }

    private fun Context.drawableOrCircle(name: String, itemSize: Int): android.graphics.drawable.Drawable {
        val resId = drawableId(name, 0)
        if (resId != 0) {
            return getDrawable(resId)!!
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = itemSize / 2f
            setColor(Color.argb(235, 245, 245, 245))
        }
    }

    private fun Int.dp(context: Context): Int {
        return (this * context.resources.displayMetrics.density + 0.5f).toInt()
    }
}
