package com.parallelc.mixflipmod.hook

import android.app.ActivityManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.field
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method

internal object PipClockHook {
    private const val WINDOWING_MODE_PINNED = 2
    private const val MAX_RUNNING_TASKS = 20

    fun install(loader: ClassLoader) {
        val clockClass = loader.findClass("com.miui.fliphome.widget.ui.WatchOverlayGroupView")
        val tasksClass = loader.findClass("com.android.systemui.shared.recents.system.TaskStackChangeListeners")
        val setVisibility = clockClass.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
        val attach = clockClass.getDeclaredMethod("onAttachedToWindow")
        val intType = Int::class.javaPrimitiveType!!
        // 按签名解析，避免枚举时加载 ROM 已移除的旧版 TaskSnapshot 参数类型。
        val taskEvents = listOfNotNull(
            tasksClass.method("onTaskStackChanged"),
            runCatching { tasksClass.method("onTaskDisplayChanged", intType, intType) }.getOrNull(),
            runCatching { tasksClass.method("onActivityPinned", String::class.java, intType, intType) }.getOrNull(),
            runCatching { tasksClass.method("onActivityUnpinned") }.getOrNull(),
            runCatching { tasksClass.method("onPinnedStackAnimationEnded") }.getOrNull(),
        )
        val controller = Controller(RunningTasks(loader))

        // 复用外屏桌面的任务监听，回调只通知刷新，当前画中画状态以任务快照为准。
        taskEvents.forEach { method ->
            hook(method, after { _, result ->
                controller.scheduleRefresh()
                result
            })
        }
        hook(setVisibility) { chain ->
            val view = chain.thisObject as View
            val state = controller.clocks[view]
            if (state == null || state.applyingVisibility) return@hook chain.proceed()
            val requested = chain.args[0] as Int
            if (state.hideForPip) {
                state.nativeVisibility = requested
                chain.proceed(arrayOf(state.effectiveVisibility()))
            } else {
                chain.proceed().also { state.nativeVisibility = view.visibility }
            }
        }
        hook(attach, after { chain, result ->
            controller.attach(chain.thisObject as View)
            result
        })
        logInfo("[fliphome] PIP clock visibility hook installed")
    }

    private class ClockState(var nativeVisibility: Int) {
        var hideForPip = false
        var applyingVisibility = false

        fun effectiveVisibility(): Int =
            if (hideForPip && nativeVisibility == View.VISIBLE) View.INVISIBLE else nativeVisibility
    }

    private class Controller(private val runningTasks: RunningTasks) :
        View.OnAttachStateChangeListener, DisplayManager.DisplayListener {
        private val handler = Handler(Looper.getMainLooper())
        private val refresh = Runnable { refreshClocks() }
        private var displayManager: DisplayManager? = null
        private var taskQueryFailed = false
        val clocks = mutableMapOf<View, ClockState>()

        fun attach(view: View) {
            if (view in clocks) return
            if (clocks.isEmpty()) {
                displayManager = view.context.getSystemService(DisplayManager::class.java)
                displayManager?.registerDisplayListener(this, handler)
            }
            clocks[view] = ClockState(view.visibility)
            view.addOnAttachStateChangeListener(this)
            scheduleRefresh()
        }

        override fun onViewAttachedToWindow(view: View) = Unit

        override fun onViewDetachedFromWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            clocks[view]?.let { updateClock(view, it, false) }
            clocks.remove(view)
            if (clocks.isEmpty()) {
                displayManager?.unregisterDisplayListener(this)
                displayManager = null
            }
        }

        override fun onDisplayAdded(displayId: Int) = scheduleRefresh()
        override fun onDisplayRemoved(displayId: Int) = scheduleRefresh()
        override fun onDisplayChanged(displayId: Int) = scheduleRefresh()

        fun scheduleRefresh() {
            if (!handler.hasCallbacks(refresh)) handler.post(refresh)
        }

        private fun refreshClocks() {
            val coverDisplays = clocks.keys.associateWith { coverDisplayId(it.display) }
            val pipDisplays = if (coverDisplays.values.any { it != null }) runCatching {
                runningTasks.visiblePipDisplays().also { taskQueryFailed = false }
            }.getOrElse { error ->
                if (!taskQueryFailed) log("[fliphome] reading PIP tasks failed", error)
                taskQueryFailed = true
                emptySet()
            } else emptySet()
            clocks.forEach { (view, state) -> updateClock(view, state, coverDisplays[view] in pipDisplays) }
        }

        private fun updateClock(view: View, state: ClockState, hide: Boolean) {
            if (state.hideForPip == hide) return
            state.hideForPip = hide
            state.applyingVisibility = true
            try {
                view.visibility = state.effectiveVisibility()
            } finally {
                state.applyingVisibility = false
            }
            logInfo("[fliphome] PIP clock hidden=$hide display=${view.display?.displayId}")
        }

        @Suppress("DEPRECATION")
        private fun coverDisplayId(display: Display?): Int? {
            if (display == null || !display.isValid || display.state != Display.STATE_ON) return null
            val size = Point()
            display.getRealSize(size)
            return display.displayId.takeIf { PipCutoutInsets.isCoverDisplay(size.x, size.y) }
        }
    }

    private class RunningTasks(loader: ClassLoader) {
        private val managerClass = loader.findClass("android.app.ActivityTaskManager")
        private val manager = managerClass.method("getInstance").invoke(null)
        private val getTasks = managerClass.method("getTasks", Int::class.javaPrimitiveType!!)
        private val taskClass = loader.findClass("android.app.TaskInfo")
        private val visible = taskClass.field("isVisible")
        private val displayId = taskClass.field("displayId")
        private val windowingMode = taskClass.method("getWindowingMode")

        fun visiblePipDisplays(): Set<Int> {
            val tasks = getTasks.invoke(manager, MAX_RUNNING_TASKS) as List<*>
            return tasks.filterIsInstance<ActivityManager.RunningTaskInfo>().mapNotNullTo(mutableSetOf()) { task ->
                if (visible.getBoolean(task) && windowingMode.invoke(task) == WINDOWING_MODE_PINNED) {
                    displayId.getInt(task)
                } else null
            }
        }
    }
}
