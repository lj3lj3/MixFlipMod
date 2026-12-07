package com.parallelc.mixflipmod.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.AttributeSet
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.ViewAnimationUtils
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.parallelc.mixflipmod.Prefs
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.getField
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method
import com.parallelc.mixflipmod.hook.util.safeHook
import com.parallelc.mixflipmod.hook.util.setField
import com.parallelc.mixflipmod.module
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.ref.WeakReference
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 外屏锁屏快捷按钮：在原生相机圆按钮右侧追加手电筒 / 静音两个按钮。
 *
 * 与相机实现保持一致：
 * - 触摸走面板管道（TouchHandler.onInterceptTouchEvent → onTouchEvent），子 View 分发拿不到手势；
 * - 拖动动画画在独立的 type=2017 半透明覆盖窗口里（与 MiuiTinyKeyguardCameraView 相同），
 *   永远盖在通知之上；
 * - 背景虚化用 SystemUI 的 BlurUtils.applyBlur 作用于覆盖窗口自己的 ViewRootImpl，松手渐隐；
 * - 过半叠加相机 startActiveAnim 同款弹簧动画与 mesh_heavy 触感；
 * - 手电筒触发走控制中心同源控制器（本机弹"翻转手机"引导），状态以 Settings.Global torch_state 为准。
 */
object TinyKeyguardShortcutHook : BaseHook() {
    override val targetPackages = listOf("com.android.systemui")

    internal const val TAG_SHORTCUT_ROW = "mixflipmod_lock_shortcuts"

    // 整行宽度对齐通知列表（tiny_keyguard_notif_list_width = 248.85dp）：18 + 69×3 + 12×2 = 249dp
    private const val BUTTON_SIZE_DP = 69f
    private const val BUTTON_GAP_DP = 12f
    private const val ICON_SIZE_DP = 34f
    private const val ROW_LEFT_DP = 18f + BUTTON_SIZE_DP + BUTTON_GAP_DP
    private const val ROW_BOTTOM_DP = 18f

    // 与 MiuiTinyKeyguardCameraView 相同的覆盖窗口参数
    private const val OVERLAY_WINDOW_TYPE = 2017
    private const val OVERLAY_WINDOW_FLAGS = 218171160

    private var torchOn = false
    private var torchCameraId: String? = null
    @Volatile
    private var pipDisplayLayoutStateRef: WeakReference<Any>? = null
    private var flashlightController: Any? = null
    private var nativeCameraBgWidthId = 0
    private var nativeCameraBgSizePx = 0

    private var rowRef: WeakReference<ViewGroup>? = null
    private var cameraIconRef: WeakReference<View>? = null
    private var shortcuts: List<ShortcutSpec> = emptyList()
    private var blurUtils: Any? = null
    private var lastBlurRatio = 0f
    private var blurAnimator: ValueAnimator? = null
    private var activeAnimPer = 0f
    private var activeAnimator: ValueAnimator? = null

    private var activeButton: View? = null
    private var activeIcon: View? = null
    private var cameraDragActive = false
    private var armed = false
    private var downX = 0f
    private var downY = 0f
    private var maxPer = 0f

    private var overlay: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private var overlayWm: WindowManager? = null
    private var glassAnimation: TinyKeyguardGlassHook.ShortcutAnimation? = null
    private var overlayStartCenterX = 0f
    private var overlayStartCenterY = 0f

    // 按钮定义：图标/动作/状态全部收口在这里，所有按钮共用同一套拖动与动画管道。
    // 后续接入模块设置后，改为按配置生成（开关、顺序、自定义应用）即可
    private class ShortcutSpec(
        val action: (Context) -> Unit,
        val isActive: (Context) -> Boolean,
        val iconOn: String,
        val iconOff: String,
    )

    private fun buildShortcuts(): List<ShortcutSpec> = listOf(
        ShortcutSpec(
            action = { ctx -> toggleTorch(ctx) },
            isActive = { isTorchOn() },
            iconOn = "ic_qs_flashlight_enabled",
            iconOff = "ic_qs_flashlight_disabled",
        ),
        ShortcutSpec(
            action = { ctx -> toggleMute(ctx) },
            isActive = { ctx -> isMuted(ctx) },
            iconOn = "ic_qs_mute_on",
            iconOff = "ic_qs_mute_off",
        ),
    )

    override fun setupHooks(prefKey: String, param: PackageReadyParam) {
        when (prefKey) {
            Prefs.SYSTEMUI_TINY_LOCK_SHORTCUTS -> installShortcutHooks(param)
            Prefs.SYSTEMUI_PIP_COVER_FULLWIDTH -> hookPipCoverInsets(param)
        }
    }

    private fun installShortcutHooks(param: PackageReadyParam) {
        val cameraViewClass = param.classLoader.findClass("com.android.keyguard.widget.TinyCameraView")
        hookCameraSize(cameraViewClass)

        val ctor = cameraViewClass
            .getDeclaredConstructor(Context::class.java, AttributeSet::class.java)
            .also { it.isAccessible = true }
        hook(ctor) { chain ->
            val result = chain.proceed()
            runCatching { inject(chain.thisObject as? ViewGroup) }
                .onFailure { log("inject tiny lock shortcuts failed", it) }
            result
        }
        hookPanelTouch(param)
        hookBlurUtils(param)
        hookFlashlightController(param)
        hookRingerMode(param)
        hookNativeCameraOverlaySize(param)
        logInfo("[sysui] tiny lock shortcuts hook installed")
    }

    // OS4 把 WMShell 拆到独立 jar，并启用 pip2 管线。同一份代码需兼容
    // legacy(com.android.wm.shell.pip.*) 与 pip2(com.android.wm.shell.pip2.phone.*)；
    // 解析全部可选、每个钩子独立安装，避免任一 ROM 变体缺失方法导致整组失效。
    private fun hookPipCoverInsets(param: PackageReadyParam) {
        val loader = param.classLoader
        fun optionalClass(name: String): Class<*>? = runCatching { loader.findClass(name) }.getOrNull()
        fun Class<*>?.optional(name: String, vararg types: Class<*>): java.lang.reflect.Method? =
            this?.let { owner -> runCatching { owner.method(name, *types) }.getOrNull() }
        fun install(name: String, method: java.lang.reflect.Method?, hooker: Hooker) {
            if (method == null) {
                logInfo("[pip] $name unavailable on this ROM")
                return
            }
            safeHook("[pip] $name") { hook(method, hooker) }
        }

        val intType = Int::class.javaPrimitiveType!!
        val boolType = Boolean::class.javaPrimitiveType!!
        val floatType = Float::class.javaPrimitiveType!!
        val rectType = Rect::class.java
        val layoutStateClass = optionalClass("com.android.wm.shell.common.pip.PipDisplayLayoutState")
        val sizeSpecClass = optionalClass("com.android.wm.shell.common.pip.PhoneSizeSpecSource")
        val boundsAlgoClass = optionalClass("com.android.wm.shell.common.pip.PipBoundsAlgorithm")
        val stateClass = optionalClass("com.android.wm.shell.common.pip.PipBoundsState")
        val pinchClass = optionalClass("com.android.wm.shell.common.pip.PipPinchResizingAlgorithm")
        val resizeClasses = listOfNotNull(
            optionalClass("com.android.wm.shell.pip.phone.PipResizeGestureHandler"),
            optionalClass("com.android.wm.shell.pip2.phone.PipResizeGestureHandler"),
        )
        val motionClasses = listOfNotNull(
            optionalClass("com.android.wm.shell.pip.phone.PipMotionHelper"),
            optionalClass("com.android.wm.shell.pip2.phone.PipMotionHelper"),
        )
        val organizerClass = optionalClass("com.android.wm.shell.pip.PipTaskOrganizer")
        val schedulerClass = optionalClass("com.android.wm.shell.pip2.phone.PipScheduler")
        val shellClasses = listOfNotNull(
            optionalClass("com.android.wm.shell.pip.PipShellImpl"),
            optionalClass("com.android.wm.shell.pip.Pip2ShellImpl"),
        )

        val insetMethod = layoutStateClass.optional("getInsetBounds")
        val displayMethod = layoutStateClass.optional("getDisplayBounds")
        val foldedMethod = organizerClass.optional("isFlipFolded")
        val maxSizeMethod = sizeSpecClass.optional("getMaxSize", floatType)
        val nativeSizeMethods = listOfNotNull(
            sizeSpecClass.optional("getDefaultSize", floatType),
            sizeSpecClass.optional("getMinSize", floatType),
        )
        val nativeSizeCallers = listOfNotNull(
            boundsAlgoClass.optional("getDefaultBounds", floatType, Size::class.java),
            boundsAlgoClass.optional("transformBoundsToAspectRatio", rectType, floatType, boolType, boolType),
            stateClass.optional("updateMinMaxSize", floatType),
        )
        val nativeSizeCalculation = ThreadLocal<Any>()
        val reportedNativeSizes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val pinchMethod = pinchClass.optional(
            "calculateBoundsAndAngle", PointF::class.java, PointF::class.java,
            PointF::class.java, PointF::class.java, Point::class.java, Point::class.java,
            rectType, rectType,
        )
        // OS3: (int, Rect, Rect, Rect)；OS4: (Rect, Rect, Rect, int)，参数顺序与静态性均变化。
        val movementMethods = listOfNotNull(
            boundsAlgoClass.optional("getMovementBounds", intType, rectType, rectType, rectType),
            boundsAlgoClass.optional("getMovementBounds", rectType, rectType, rectType, intType),
        )
        val resizeMethods = resizeClasses.mapNotNull { it.optional("finishResize") }
        val animateMethods = listOfNotNull(
            organizerClass.optional(
                "scheduleAnimateResizePip", rectType, rectType, intType, floatType,
                Consumer::class.java, Runnable::class.java,
            ),
            schedulerClass.optional("scheduleAnimateResizePip", rectType, boolType, intType),
            schedulerClass.optional("scheduleAnimateResizePip", rectType, boolType),
        )
        val moveTargetMethods = motionClasses.flatMap { cls ->
            listOfNotNull(
                cls.optional("movetoTarget\$1", floatType, floatType, Runnable::class.java, boolType),
                cls.optional("movetoTarget", floatType, floatType, Runnable::class.java, boolType),
            )
        }
        val cancelMethods = motionClasses.flatMap { cls ->
            listOfNotNull(
                cls.optional("cancelPhysicsAnimation\$1"),
                cls.optional("cancelPhysicsAnimation"),
            )
        }
        val conflictMethods = motionClasses.mapNotNull { it.optional("moveToBounds", rectType) }
        val finishMethods = listOfNotNull(
            organizerClass.optional("scheduleFinishResizePip", rectType),
            schedulerClass.optional("scheduleFinishPipBoundsChange", rectType),
        )
        // OS4 pip2 实际走 DefaultPipTouchGesture.shouldStash(PointF, Rect, int)，
        // 旧版则走 PipShellImpl.shouldStash(state, PointF, Rect)；两者都需覆盖。
        val gestureClasses = listOfNotNull(
            optionalClass("com.android.wm.shell.pip.phone.PipTouchHandler\$DefaultPipTouchGesture"),
            optionalClass("com.android.wm.shell.pip2.phone.PipTouchHandler\$DefaultPipTouchGesture"),
        )
        val stashMethods = shellClasses.flatMap { cls ->
            listOfNotNull(
                stateClass?.let { cls.optional("shouldStash", it, PointF::class.java, rectType) },
                cls.optional("shouldStash", floatType, floatType, floatType, floatType),
            )
        } + gestureClasses.flatMap { cls ->
            listOfNotNull(
                cls.optional("shouldStash", PointF::class.java, rectType),
                cls.optional("shouldStash", PointF::class.java, rectType, intType),
            )
        }
        val setStashedMethod = stateClass.optional("setStashed", intType)
        // 缩放松手的回弹来自这两步贴边；pip2 走 postState，不经过 animate 钩子，
        // 所以必须直接在贴边入口上按「是否超过 100%」门控。
        val displayLayoutClass = optionalClass("com.android.wm.shell.common.DisplayLayout")
        val snapMethods = listOfNotNull(
            boundsAlgoClass.optional("snapToMovementBoundsEdge", rectType),
            displayLayoutClass?.let { boundsAlgoClass.optional("snapToMovementBoundsEdge", rectType, it) },
            boundsAlgoClass.optional("applySnapFraction", rectType, floatType),
        ) + resizeClasses.mapNotNull { it.optional("snapToMovementBoundsEdge", rectType, rectType) }
        val resizeRelease = ThreadLocal<Pair<Any, Rect>>()
        val reportedErrors = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        data class DragRelease(
            val state: Any,
            val owner: Any,
            val finish: java.lang.reflect.Method,
            val bounds: Rect,
            val inMotion: Rect,
            val animating: Rect,
            val coordinator: Any,
        )

        fun reportFailure(name: String, error: Throwable) {
            if (reportedErrors.add(name)) log("[pip] $name failed", error)
        }

        // OS4 的 pip2 管线可能不再实例化 legacy PipTaskOrganizer，用框架 stub 兜底。
        val cutoutStubClass = optionalClass("android.view.DisplayCutoutStub")
        val getCutoutStub = cutoutStubClass.optional("get")
        val stubIsFolded = cutoutStubClass.optional("isFlipFolded")
        fun folded(): Boolean =
            runCatching { foldedMethod?.invoke(null) == true }.getOrDefault(false) ||
                runCatching {
                    val stub = getCutoutStub?.invoke(null)
                    stub != null && stubIsFolded?.invoke(stub) == true
                }.onFailure { reportFailure("folded state", it) }.getOrDefault(false)

        // OS4 的内外屏 displayId 分配与旧版不同，改由「合盖 + 显示几何」判定外屏。
        fun coverDisplay(layoutState: Any?): Rect? = runCatching {
            if (layoutState == null || !folded()) return@runCatching null
            val display = displayMethod?.invoke(layoutState) as? Rect
            display?.takeIf { PipCoverBounds.isCoverDisplay(it) }?.let { Rect(it) }
        }.onFailure { reportFailure("cover display", it) }.getOrNull()

        fun stateDisplay(state: Any?): Rect? = runCatching {
            coverDisplay(state?.getField("mPipDisplayLayoutState"))
        }.onFailure { reportFailure("state display", it) }.getOrNull()

        fun motionBounds(state: Any?): Rect? = runCatching {
            val motionState = runCatching { state?.getField("mMotionBoundsState") }.getOrNull()
                ?: runCatching { state?.callMethod("getMotionBoundsState") }.getOrNull()
            val inMotion = runCatching { motionState?.getField("mBoundsInMotion") as? Rect }.getOrNull()
            val bounds = inMotion?.takeUnless { it.isEmpty }
                ?: (state?.callMethod("getBounds") as? Rect)
            bounds?.takeUnless { it.isEmpty }?.let { Rect(it) }
        }.onFailure { reportFailure("motion bounds", it) }.getOrNull()

        install("inset bounds", insetMethod, after { chain, result ->
            val state = chain.thisObject ?: return@after result
            val rect = result as? Rect ?: return@after result
            pipDisplayLayoutStateRef = WeakReference(state)
            val display = coverDisplay(state) ?: return@after result
            rect.left = display.left
            rect.right = display.right
            rect.bottom = display.bottom
            result
        })
        nativeSizeCallers.forEach { caller ->
            safeHook("[pip] deoptimize ${caller.name}") { module!!.deoptimize(caller) }
        }
        nativeSizeMethods.forEach { sizeMethod ->
            safeHook("[pip] native ${sizeMethod.name}") {
                module!!.deoptimize(sizeMethod)
                hook(sizeMethod) { chain ->
                    val source = chain.thisObject ?: return@hook chain.proceed()
                    val previous = nativeSizeCalculation.get()
                    nativeSizeCalculation.set(source)
                    try {
                        val result = chain.proceed()
                        val key = "${sizeMethod.name}:${chain.args.getOrNull(0)}"
                        if (result is Size && reportedNativeSizes.add(key)) {
                            logInfo("[pip] ${sizeMethod.name} native baseline=$result aspect=${chain.args.getOrNull(0)}")
                        }
                        result
                    } finally {
                        if (previous == null) nativeSizeCalculation.remove() else nativeSizeCalculation.set(previous)
                    }
                }
            }
        }
        install("max size", maxSizeMethod, after { chain, result ->
            if (nativeSizeCalculation.get() === chain.thisObject) return@after result
            val size = result as? Size ?: return@after result
            val display = runCatching {
                coverDisplay(chain.thisObject?.getField("pipDisplayLayoutState"))
            }.onFailure { reportFailure("max size", it) }.getOrNull()
                ?: return@after result
            val scale = minOf(
                PipCoverBounds.MAX_SCALE,
                display.width() * PipCoverBounds.MAX_SCALE / size.width.coerceAtLeast(1),
                display.height() * PipCoverBounds.MAX_SCALE / size.height.coerceAtLeast(1),
            )
            Size((size.width * scale).toInt(), (size.height * scale).toInt())
        })
        // OS3: (int ime, Rect pip, Rect insets, Rect out)；OS4: (Rect pip, Rect insets, Rect out, int ime)。
        movementMethods.forEach { movementMethod ->
            install("movement bounds", movementMethod) { chain ->
                val legacy = chain.args.getOrNull(0) is Int
                val bounds = ((if (legacy) chain.args.getOrNull(1) else chain.args.getOrNull(0)) as? Rect)
                    ?.let { Rect(it) }
                val insets = ((if (legacy) chain.args.getOrNull(2) else chain.args.getOrNull(1)) as? Rect)
                    ?.let { Rect(it) }
                val movement = (if (legacy) chain.args.getOrNull(3) else chain.args.getOrNull(2)) as? Rect
                val imeOffset = (if (legacy) chain.args.getOrNull(0) else chain.args.getOrNull(3)) as? Int ?: 0
                val result = chain.proceed()
                val display = coverDisplay(pipDisplayLayoutStateRef?.get())
                if (bounds != null && insets != null && movement != null && display != null) {
                    PipCoverBounds.relaxMovementBounds(display, bounds, insets, imeOffset, movement)
                }
                result
            }
        }
        install("pinch bounds", pinchMethod, after { chain, result ->
            val display = coverDisplay(pipDisplayLayoutStateRef?.get()) ?: return@after result
            val bounds = chain.args.getOrNull(7) as? Rect ?: return@after result
            val maxSize = chain.args.getOrNull(5) as? Point ?: return@after result
            PipCoverBounds.limitResizeBounds(display, bounds, maxSize)
            result
        })
        // 统一从手势/壳对象解析 PIP 状态，兼容三类 shouldStash 签名与 setStashed。
        fun stashState(owner: Any?, explicitState: Any? = null): Any? = runCatching {
            explicitState?.takeIf { stateClass?.isInstance(it) == true }
                ?: owner?.takeIf { stateClass?.isInstance(it) == true }
                ?: runCatching { owner?.getField("mPipBoundsState") }.getOrNull()
                ?: runCatching { owner?.getField("this\$0")?.getField("mPipBoundsState") }.getOrNull()
        }.onFailure { reportFailure("stash state lookup", it) }.getOrNull()

        fun disableAutoStash(owner: Any?, bounds: Rect?, explicitState: Any? = null): Boolean =
            runCatching {
                val state = stashState(owner, explicitState)
                val pip = bounds
                    ?: runCatching { state?.callMethod("getBounds") as? Rect }.getOrNull()
                val stashed = runCatching { state?.callMethod("isStashed") as? Boolean }.getOrNull() ?: false
                val display = stateDisplay(state) ?: coverDisplay(pipDisplayLayoutStateRef?.get())
                PipCoverBounds.shouldDisableAutoStash(pip, display, stashed)
            }.onFailure { reportFailure("stash decision", it) }.getOrDefault(false)

        // 超屏时任何位置都不自动收纳；已收纳窗口的还原流程保持原生。
        stashMethods.forEach { stashMethod ->
            install("auto stash", stashMethod, after { chain, result ->
                if (result != true) return@after result
                val bounds = chain.args.firstOrNull { it is Rect } as? Rect
                if (!disableAutoStash(chain.thisObject, bounds, chain.args.getOrNull(0))) {
                    return@after result
                }
                logInfo("[pip] automatic stash disabled for oversized PIP")
                false
            })
        }
        // 兜底：无论哪条管线写入收纳状态，超屏且当前未收纳时一律忽略。
        install("stash state", setStashedMethod) { chain ->
            val target = chain.args.getOrNull(0) as? Int
            if (target != null && target != 0 &&
                disableAutoStash(chain.thisObject, null, chain.thisObject)
            ) {
                logInfo("[pip] automatic stash state $target ignored")
                null
            } else {
                chain.proceed()
            }
        }
        resizeMethods.forEach { resizeMethod ->
            install("resize release", resizeMethod) { chain ->
                val handler = chain.thisObject ?: return@install chain.proceed()
                val release = runCatching {
                    val state = handler.getField("mPipBoundsState")
                    val bounds = handler.getField("mLastResizeBounds") as? Rect
                    val owner = runCatching { handler.getField("mPipTaskOrganizer") }.getOrNull()
                        ?: runCatching { handler.getField("mPipScheduler") }.getOrNull()
                    val display = stateDisplay(state) ?: return@runCatching null
                    if (owner == null || !PipCoverBounds.isOversized(bounds, display)) {
                        return@runCatching null
                    }
                    val releaseBounds = Rect(bounds!!)
                    val maxSize = runCatching { handler.getField("mMaxSize") as? Point }.getOrNull()
                        ?: runCatching { state?.callMethod("getMaxSize") as? Point }.getOrNull()
                    PipCoverBounds.limitResizeBounds(display, releaseBounds, maxSize)
                    owner to releaseBounds
                }.onFailure { reportFailure("resize release", it) }.getOrNull()
                    ?: return@install chain.proceed()
                val previous = resizeRelease.get()
                resizeRelease.set(release)
                try {
                    chain.proceed()
                } finally {
                    if (previous == null) resizeRelease.remove() else resizeRelease.set(previous)
                }
            }
        }
        // legacy 目标在 args[1]，pip2 的 2/3 参重载目标在 args[0]。
        animateMethods.forEach { animateMethod ->
            install("resize target", animateMethod) { chain ->
                val release = resizeRelease.get()
                if (release != null && release.first === chain.thisObject) {
                    val target = if (chain.args.getOrNull(1) is Rect) {
                        chain.args[1] as Rect
                    } else {
                        chain.args.getOrNull(0) as? Rect
                    }
                    target?.set(release.second)
                    logInfo("[pip] resize release kept at ${release.second}")
                }
                chain.proceed()
            }
        }
        // 只有超过 100%（任一边超出外屏）时保留松手位置；未超屏保持原生贴边回弹。
        fun shouldKeepResizeRelease(rect: Rect?): Boolean = runCatching {
            val display = coverDisplay(pipDisplayLayoutStateRef?.get()) ?: return@runCatching false
            PipCoverBounds.isOversized(rect, display)
        }.onFailure { reportFailure("resize release gate", it) }.getOrDefault(false)

        snapMethods.forEach { snapMethod ->
            install("resize snap", snapMethod) { chain ->
                if (shouldKeepResizeRelease(chain.args.firstOrNull { it is Rect } as? Rect)) {
                    null
                } else {
                    chain.proceed()
                }
            }
        }
        conflictMethods.forEach { conflictMethod ->
            install("floating conflict", conflictMethod) { chain ->
                val keepPosition = runCatching {
                    val state = chain.thisObject?.getField("mPipBoundsState")
                    PipCoverBounds.isOversized(motionBounds(state), stateDisplay(state))
                }.onFailure { reportFailure("floating conflict", it) }.getOrDefault(false)
                if (keepPosition) null else chain.proceed()
            }
        }
        // movePip(bounds, true) 是拖动跟手，不能短路；只替换普通松手归位。
        // pip2 的动画收尾由原生 transition 提交，复用 legacy 手工收尾会破坏状态机，故仅 legacy 启用。
        moveTargetMethods.filter { !it.declaringClass.name.contains("pip2") }.forEach { moveTargetMethod ->
            install("drag release", moveTargetMethod) { chain ->
                val motion = chain.thisObject ?: return@install chain.proceed()
                if (chain.args.getOrNull(3) == true) return@install chain.proceed()
                val release = runCatching {
                    val state = motion.getField("mPipBoundsState") ?: return@runCatching null
                    val owner = motion.getField("mPipTaskOrganizer") ?: return@runCatching null
                    val motionState = runCatching { state.getField("mMotionBoundsState") }.getOrNull()
                        ?: runCatching { state.callMethod("getMotionBoundsState") }.getOrNull()
                        ?: return@runCatching null
                    val inMotion = runCatching { motionState.getField("mBoundsInMotion") as? Rect }.getOrNull()
                        ?: return@runCatching null
                    val animating = runCatching { motionState.getField("mAnimatingToBounds") as? Rect }.getOrNull()
                        ?: return@runCatching null
                    val transition = runCatching { owner.getField("mPipTransitionState") }.getOrNull()
                    val magnetic = motion.getField("mMagnetizedPip") ?: return@runCatching null
                    val coordinator = motion.getField("mFloatingContentCoordinator")
                        ?: return@runCatching null
                    val display = stateDisplay(state) ?: return@runCatching null
                    val finish = finishMethods.firstOrNull { it.declaringClass.isInstance(owner) }
                        ?: return@runCatching null
                    if (!PipCoverBounds.isOversized(inMotion, display) ||
                        motion.getField("mDismissalPending") == true ||
                        magnetic.callMethod("getObjectStuckToTarget") == true ||
                        state.callMethod("isStashed") == true ||
                        owner.callMethod("isInPip") != true ||
                        transition?.callMethod("shouldBlockResizeRequest") == true ||
                        (inMotion.bottom <= display.top && (chain.args.getOrNull(1) as? Float ?: 0f) < 0f)
                    ) return@runCatching null
                    DragRelease(state, owner, finish, Rect(inMotion), inMotion, animating, coordinator)
                }.onFailure { reportFailure("drag release", it) }.getOrNull()
                    ?: return@install chain.proceed()
                val cancel = cancelMethods.firstOrNull { it.declaringClass.isInstance(motion) }
                var requested = false
                try {
                    runCatching { cancel?.invoke(motion) }
                        .onFailure { reportFailure("cancel release animation", it) }
                    release.inMotion.set(release.bounds)
                    runCatching { release.state.callMethod("setBounds", Rect(release.bounds)) }
                        .onFailure { reportFailure("release state", it) }
                    runCatching { release.coordinator.callMethod("onContentMoved", motion) }
                        .onFailure { reportFailure("release coordinator", it) }
                    release.inMotion.setEmpty()
                    requested = runCatching {
                        if (motion.getField("mDismissalPending") == true) return@runCatching false
                        release.finish.invoke(release.owner, Rect(release.bounds))
                        true
                    }.onFailure { reportFailure("finish release request", it) }.getOrDefault(false)
                } finally {
                    release.inMotion.setEmpty()
                    release.animating.setEmpty()
                    runCatching {
                        motion.setField("mSpringingToTouch", false)
                        motion.setField("mDismissalPending", false)
                    }.onFailure { reportFailure("release flags", it) }
                    try {
                        runCatching { motion.getField("mPipHighPerfSession")?.callMethod("close") }
                            .onFailure { reportFailure("release session", it) }
                    } finally {
                        runCatching { motion.setField("mPipHighPerfSession", null) }
                            .onFailure { reportFailure("release session cleanup", it) }
                    }
                }
                runCatching { (chain.args.getOrNull(2) as? Runnable)?.run() }
                    .onFailure { reportFailure("release callback", it) }
                if (requested) logInfo("[pip] drag release requested at ${release.bounds}")
                null
            }
        }
        // pip2：超屏时 movetoTarget 必定 fling 到 movement 边界（z2 恒为 true）。
        // 不复刻手工收尾，而是直接走原生「物理动画结束」路径在松手位置提交状态，
        // 未超屏时保持原生贴边回弹；收纳与磁吸流程交还原生。
        moveTargetMethods.filter { it.declaringClass.name.contains("pip2") }.forEach { moveTargetMethod ->
            install("pip2 drag release", moveTargetMethod) { chain ->
                val motion = chain.thisObject ?: return@install chain.proceed()
                if (chain.args.getOrNull(3) == true) return@install chain.proceed()
                val release = runCatching {
                    val state = motion.getField("mPipBoundsState") ?: return@runCatching null
                    val motionState = runCatching { state.getField("mMotionBoundsState") }.getOrNull()
                        ?: runCatching { state.callMethod("getMotionBoundsState") }.getOrNull()
                        ?: return@runCatching null
                    val inMotion = runCatching { motionState.getField("mBoundsInMotion") as? Rect }.getOrNull()
                        ?: return@runCatching null
                    val display = stateDisplay(state) ?: return@runCatching null
                    val magnetic = runCatching { motion.getField("mMagnetizedPip") }.getOrNull()
                    val dismissalPending = runCatching { motion.getField("mDismissalPending") == true }.getOrDefault(false)
                    val stuck = runCatching { magnetic?.callMethod("getObjectStuckToTarget") == true }
                        .getOrDefault(false)
                    val stashed = runCatching { state.callMethod("isStashed") == true }.getOrDefault(false)
                    if (!PipCoverBounds.isOversized(inMotion, display) || dismissalPending || stuck || stashed) {
                        return@runCatching null
                    }
                    Rect(inMotion)
                }.onFailure { reportFailure("pip2 drag release", it) }.getOrNull()
                    ?: return@install chain.proceed()
                val finished = runCatching {
                    motion.callMethod("onBoundsPhysicsAnimationEnd")
                    true
                }.onFailure { reportFailure("pip2 release end", it) }.getOrDefault(false)
                runCatching { (chain.args.getOrNull(2) as? Runnable)?.run() }
                    .onFailure { reportFailure("release callback", it) }
                if (finished) logInfo("[pip] drag release kept at $release (pip2)")
                null
            }
        }
        // MIUI 分支的拖动松手不走 movetoTarget，而是 Pip2ShellImpl.getFinalBounds：
        // 其中 moveBounds.right > displayWidth 对超屏窗口恒成立，必然把窗口贴回 inset 左边界。
        // 超屏且非收纳时改为返回松手位置，未超屏保持原生吸附；上滑移除仍交还原生。
        val finalBoundsMethod = optionalClass("com.android.wm.shell.pip.Pip2ShellImpl")?.optional(
            "getFinalBounds", intType, PointF::class.java, PointF::class.java,
            PointF::class.java, boolType,
        )
        install("miui final bounds", finalBoundsMethod) { chain ->
            if (chain.args.getOrNull(4) == true) return@install chain.proceed()
            val kept = runCatching {
                val shell = chain.thisObject ?: return@runCatching null
                val state = runCatching { shell.getField("mPipBoundsState") }.getOrNull()
                    ?: return@runCatching null
                val display = stateDisplay(state) ?: return@runCatching null
                val current = runCatching { shell.callMethod("getPossiblyMotionBounds") as? Rect }
                    .getOrNull()?.takeUnless { it.isEmpty } ?: return@runCatching null
                val velocityY = (chain.args.getOrNull(2) as? PointF)?.y ?: 0f
                if (!PipCoverBounds.isOversized(current, display)) return@runCatching null
                if (current.bottom <= display.top && velocityY < 0f) return@runCatching null
                Rect(current)
            }.onFailure { reportFailure("miui final bounds", it) }.getOrNull()
                ?: return@install chain.proceed()
            logInfo("[pip] drag release kept at $kept")
            kept
        }
        logInfo(
            "[sysui] pip cover hooks installed: " +
                "legacy=${motionClasses.any { !it.name.contains("pip2") }} " +
                "pip2=${motionClasses.any { it.name.contains("pip2") }} " +
                "movement=${movementMethods.size} resize=${resizeMethods.size} " +
                "animate=${animateMethods.size} stash=${stashMethods.size} " +
                "moveTarget=${moveTargetMethods.size} finish=${finishMethods.size} " +
                "snap=${snapMethods.size} " +
                "setStashed=${if (setStashedMethod != null) 1 else 0}"
        )
    }

    // 相机圆底 92.95dp / 图标 67.07dp 一起缩到 69dp / 34dp，和新增按钮统一
    private fun hookCameraSize(cameraViewClass: Class<*>) {
        hook(cameraViewClass.method("createCameraIconBgLayoutParams"), after { chain, result ->
            val density = (chain.thisObject as? View)?.resources?.displayMetrics?.density ?: 1f
            (result as? FrameLayout.LayoutParams)?.let { params ->
                val sizePx = (BUTTON_SIZE_DP * density).toInt()
                params.width = sizePx
                params.height = sizePx
            }
            result
        })
        hook(cameraViewClass.method("createCameraIconLayoutParams"), after { chain, result ->
            val density = (chain.thisObject as? View)?.resources?.displayMetrics?.density ?: 1f
            (result as? FrameLayout.LayoutParams)?.let { params ->
                val sizePx = (ICON_SIZE_DP * density).toInt()
                params.width = sizePx
                params.height = sizePx
            }
            result
        })
    }

    private fun inject(container: ViewGroup?) {
        val camera = container ?: return
        if (camera.findViewWithTag<View>(TAG_SHORTCUT_ROW) != null) return
        val context = camera.context ?: return
        val density = context.resources.displayMetrics.density

        val row = LinearLayout(context).apply {
            tag = TAG_SHORTCUT_ROW
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        shortcuts = buildShortcuts()
        shortcuts.forEach { addShortcut(row) }

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            leftMargin = (ROW_LEFT_DP * density).toInt()
            bottomMargin = (ROW_BOTTOM_DP * density).toInt()
        }
        camera.addView(row, params)
        rowRef = WeakReference(row)
        cameraIconRef = WeakReference(
            runCatching { camera.callMethod("getCameraIconView") as? View }.getOrNull()
        )
        if (nativeCameraBgWidthId == 0) {
            nativeCameraBgWidthId = context.resources.getIdentifier(
                "tiny_keyguard_camera_bg_width",
                "dimen",
                "com.android.systemui",
            )
            nativeCameraBgSizePx = (BUTTON_SIZE_DP * density).toInt()
        }
        refreshButtonStates()
        registerTorchStateObserver(context)
        logInfo("[sysui] tiny lock shortcuts injected: ${row.childCount} buttons")
    }

    private fun addShortcut(row: LinearLayout) {
        val context = row.context
        val density = context.resources.displayMetrics.density
        val size = (BUTTON_SIZE_DP * density).toInt()
        val gap = (BUTTON_GAP_DP * density).toInt()
        val iconSize = (ICON_SIZE_DP * density).toInt()

        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                if (row.childCount > 0) marginStart = gap
            }
        }
        val icon = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER
            }
        }
        button.addView(icon)
        row.addView(button)
    }

    // 图标、触发逻辑、状态都与控制中心磁贴一致：
    // 手电筒 = MiuiFlashlightControllerImpl（setFlashlight / isEnabled），
    // 静音 = AudioManagerHelper.toggleSilent(ctx, 4)，激活态 = 铃声模式 静音/振动
    private fun refreshButtonStates() {
        val row = rowRef?.get() ?: return
        val context = row.context
        shortcuts.forEachIndexed { index, spec ->
            applyButtonState(row.getChildAt(index), spec.isActive(context), spec.iconOn, spec.iconOff)
        }
    }

    private fun applyButtonState(button: View?, active: Boolean, onName: String, offName: String) {
        val container = button as? FrameLayout ?: return
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            // 开启 = 不透明白；关闭 = 半透白
            setColor(if (active) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
        }
        val icon = container.getChildAt(0) as? ImageView ?: return
        val drawable = sysuiDrawable(container.context, if (active) onName else offName) ?: return
        icon.setImageDrawable(drawable)
        icon.setColorFilter(0xFF000000.toInt())
    }

    private fun sysuiDrawable(context: Context, resName: String): Drawable? = runCatching {
        val id = context.resources.getIdentifier(resName, "drawable", "com.android.systemui")
        if (id == 0) null else context.getDrawable(id)
    }.getOrNull()

    // 控制中心手电筒磁贴使用的同一个控制器实例，动作/状态全走它
    private fun hookFlashlightController(param: PackageReadyParam) {
        runCatching {
            val controllerClass = param.classLoader
                .findClass("com.android.systemui.controlcenter.policy.MiuiFlashlightControllerImpl")
            controllerClass.declaredConstructors.firstOrNull()?.let { ctor ->
                ctor.isAccessible = true
                hook(ctor) { chain ->
                    val result = chain.proceed()
                    flashlightController = chain.thisObject
                    refreshButtonStates()
                    result
                }
            }
            controllerClass.method("setFlashlight", Boolean::class.javaPrimitiveType!!).let { method ->
                hook(method, after { _, _ ->
                    Handler(Looper.getMainLooper()).post { refreshButtonStates() }
                })
            }
        }.onFailure { log("hook flashlight controller failed", it) }
    }

    // 静音状态变化（无论从哪改）都刷新按钮外观
    private fun hookRingerMode(param: PackageReadyParam) {
        runCatching {
            val audioManagerClass = param.classLoader.findClass("android.media.AudioManager")
            listOf("setRingerMode", "setRingerModeInternal").forEach { name ->
                runCatching {
                    val method = audioManagerClass.method(name, Int::class.javaPrimitiveType!!)
                    hook(method, after { _, _ ->
                        Handler(Looper.getMainLooper()).post { refreshButtonStates() }
                    })
                }
            }
        }.onFailure { log("hook ringer mode failed", it) }
    }

    // 原生相机拖动动画也按我们的尺寸取图标，避免按下瞬间从 92.95dp 跳到 69dp；
    // 同时把原生覆盖窗口里的相机 glyph（mIconView，64dp 矢量 + scaleType=CENTER）
    // 缩到 34dp 并按 mIconCenterX/Y 对中（原生按 69dp 摆位，会产生偏差）
    private fun hookNativeCameraOverlaySize(param: PackageReadyParam) {
        runCatching {
            val resourcesClass = param.classLoader.findClass("android.content.res.Resources")
            val method = resourcesClass.method("getDimensionPixelOffset", Int::class.javaPrimitiveType!!)
            hook(method) { chain ->
                val id = chain.args.getOrNull(0) as? Int ?: return@hook chain.proceed()
                if (id != 0 && id == nativeCameraBgWidthId) nativeCameraBgSizePx else chain.proceed()
            }
            val internalClass = param.classLoader.loadClass(
                "com.android.keyguard.MiuiTinyKeyguardCameraView\$MiuiKeyguardCameraViewInternal"
            )
            hook(internalClass.method("updateSizeForScreenSizeChange"), after { chain, _ ->
                shrinkCameraGlyph(chain.thisObject as? View)
            })
            hook(internalClass.method("updateViews"), after { chain, _ ->
                shrinkCameraGlyph(chain.thisObject as? View)
            })
        }.onFailure { log("hook camera overlay size failed", it) }
    }

    private fun shrinkCameraGlyph(internal: View?) {
        runCatching {
            val iconView = internal?.getField("mIconView") as? ImageView ?: return@runCatching
            val density = internal.resources.displayMetrics.density
            val size = (ICON_SIZE_DP * density).toInt()
            iconView.scaleType = ImageView.ScaleType.FIT_CENTER
            iconView.layoutParams = FrameLayout.LayoutParams(size, size)
            val centerX = (internal.getField("mIconCenterX") as? Float)
                ?: (internal.getField("mIconInitCenterX") as? Float)
                ?: return@runCatching
            val centerY = (internal.getField("mIconCenterY") as? Float)
                ?: (internal.getField("mIconInitCenterY") as? Float)
                ?: return@runCatching
            iconView.translationX = centerX - size / 2f
            iconView.translationY = centerY - size / 2f
        }
    }

    // 复用 SystemUI 现有的 BlurUtils（相机那套 window blur 就是它）
    private fun hookBlurUtils(param: PackageReadyParam) {
        runCatching {
            val delegateClass = param.classLoader.findClass("com.miui.systemui.statusbar.BlurUtilsDelegate")
            val ctor = delegateClass.declaredConstructors.firstOrNull() ?: return@runCatching
            ctor.isAccessible = true
            hook(ctor) { chain ->
                val result = chain.proceed()
                chain.args.firstOrNull {
                    it != null && it.javaClass.simpleName.startsWith("BlurUtils")
                }?.let { blurUtils = it }
                result
            }
        }.onFailure { log("hook blur utils failed", it) }
    }

    private fun applyWindowBlur(view: View, ratio: Float) {
        val utils = blurUtils ?: return
        runCatching {
            val clamped = ratio.coerceIn(0f, 1f)
            val radius = utils.javaClass
                .getMethod("blurRadiusOfRatio", Float::class.javaPrimitiveType!!)
                .invoke(utils, clamped) as Float
            val rootImpl = View::class.java
                .getDeclaredMethod("getViewRootImpl")
                .apply { isAccessible = true }
                .invoke(view) ?: return@runCatching
            utils.javaClass.getMethod(
                "applyBlur",
                Class.forName("android.view.ViewRootImpl", false, view.context.classLoader),
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            ).invoke(utils, rootImpl, radius.toInt(), false)
        }.onFailure { log("apply window blur failed", it) }
    }

    // 面板：按下落在按钮行内就拦截，后续事件交给我们（与相机同一套管道）
    private fun hookPanelTouch(param: PackageReadyParam) {
        val panelClass = param.classLoader
            .findClass("com.android.keyguard.tinyPanel.TinyKeyguardPanelViewControllerImpl")
        val innerNames = listOf("TouchHandler") + (1..12).map { it.toString() }
        val candidates = panelClass.declaredClasses.toList() + innerNames.mapNotNull { name ->
            runCatching { param.classLoader.loadClass("${panelClass.name}\$$name") }.getOrNull()
        }
        val owner = candidates.firstOrNull { clazz ->
            clazz.declaredMethods.any { it.name == "onInterceptTouchEvent" }
        } ?: return

        hook(owner.method("onInterceptTouchEvent", MotionEvent::class.java)) { chain ->
            val event = chain.args[0] as? MotionEvent ?: return@hook chain.proceed()
            if (event.actionMasked != MotionEvent.ACTION_DOWN) return@hook chain.proceed()
            val button = findShortcutAt(event)
            if (button != null) {
                startDrag(button, event)
                return@hook true
            }
            // 未命中我们的按钮：若命中相机圆，给我们的按钮一个淡出动画
            if (isOnCameraCircle(event)) {
                cameraDragActive = true
                fadeRowOnly(false)
            }
            chain.proceed()
        }

        hook(owner.method("onTouchEvent", MotionEvent::class.java)) { chain ->
            val event = chain.args[0] as? MotionEvent ?: return@hook chain.proceed()
            val button = activeButton
            if (button == null) {
                // 相机手势结束：淡入恢复我们的按钮
                if (cameraDragActive &&
                    (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL)
                ) {
                    cameraDragActive = false
                    fadeRowOnly(true)
                }
                return@hook chain.proceed()
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> moveDrag(button, event)
                MotionEvent.ACTION_UP -> endDrag(button, event)
                MotionEvent.ACTION_CANCEL -> cancelDrag(button)
                else -> true
            }
        }
    }

    // ---------- 拖动流程 ----------

    private fun startDrag(button: View, event: MotionEvent) {
        removeOverlayNow()
        activeButton = button
        activeIcon = (button as? ViewGroup)?.getChildAt(0)
        armed = false
        downX = event.rawX
        downY = event.rawY
        maxPer = 0f
        setSiblingsVisible(button, false)
        button.animate().alpha(0f).setDuration(120L).start()
        showDragOverlay(button)
        logInfo("[sysui] shortcut touch down")
    }

    private fun moveDrag(button: View, event: MotionEvent): Boolean {
        val root = button.rootView
        val screenWidth = root.width.toFloat().coerceAtLeast(1f)
        val dx = event.rawX - downX
        val up = (downY - event.rawY).coerceAtLeast(0f)
        val moveDistance = maxOf(abs(dx), up)
        val per = moveDistance / (screenWidth / 3f)
        maxPer = maxOf(maxPer, per)

        val container = overlayContainer ?: return true
        // 过半时叠加弹簧激活动画（相机 startActiveAnim 同款，权重 0.4）
        val scale = 1f + 0.5f * ((per + activeAnimPer * 0.4f) / 0.6f)
        container.scaleX = scale
        container.scaleY = scale
        container.alpha = (1f - 0.5f * per).coerceAtLeast(0.4f)
        val centerX = overlayStartCenterX + dx
        val centerY = overlayStartCenterY - up
        updateOverlayIconPosition(centerX, centerY)
        // 与相机一致：位移/270 施加窗口模糊
        lastBlurRatio = (moveDistance / 270f).coerceIn(0f, 1f)
        overlay?.let { applyWindowBlur(it, lastBlurRatio) }

        if (per >= 0.6f && !armed) {
            armed = true
            vibrateFeedback(button.context)
            // 过半弹簧动画（与相机 startActiveAnim 一致，450ms）
            activeAnimator?.cancel()
            activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 450L
                interpolator = OvershootInterpolator(0.9f)
                addUpdateListener { activeAnimPer = it.animatedValue as Float }
            }
            activeAnimator?.start()
        }
        return true
    }

    private fun endDrag(button: View, event: MotionEvent): Boolean {
        val target = button
        val screenWidth = button.rootView.width.toFloat().coerceAtLeast(1f)
        val finalDx = event.rawX - downX
        val finalUp = (downY - event.rawY).coerceAtLeast(0f)
        val finalPer = maxOf(abs(finalDx), finalUp) / (screenWidth / 3f)
        val reached = finalPer >= 0.6f
        activeButton = null
        activeIcon = null
        activeAnimator?.cancel()
        activeAnimator = null
        activeAnimPer = 0f
        setSiblingsVisible(target, true)
        if (glassAnimation == null) target.animate().alpha(1f).setDuration(120L).start()
        if (reached) {
            fireWithOverlay(target)
        } else {
            springBackOverlay(target)
        }
        return true
    }

    private fun cancelDrag(button: View): Boolean {
        activeButton = null
        activeIcon = null
        activeAnimator?.cancel()
        activeAnimator = null
        activeAnimPer = 0f
        setSiblingsVisible(button, true)
        if (glassAnimation == null) button.animate().alpha(1f).setDuration(120L).start()
        springBackOverlay(button)
        return true
    }

    // 触发：覆盖窗口内的幽灵按钮从当前位置放大到覆盖全屏并渐隐，随后执行动作
    private fun fireWithOverlay(button: View) {
        val overlay = overlay
        val container = overlayContainer
        val maxDim = glassAnimation?.screenSpan ?: overlay?.let { maxOf(it.width, it.height) }
        if (maxDim == null || container == null) {
            dismissDragOverlay()
            performAction(button)
            return
        }
        val density = container.resources.displayMetrics.density
        val baseSize = (BUTTON_SIZE_DP * density).coerceAtLeast(1f)
        val fullScale = (maxDim * 1.5f / baseSize).coerceAtLeast(4f)
        container.animate()
            .scaleX(fullScale)
            .scaleY(fullScale)
            .alpha(0f)
            .setDuration(350L)
            .withEndAction {
                dismissDragOverlay()
                performAction(button)
            }
            .start()
    }

    // 未过半松手：图标沿原路慢慢回弹（250ms 过冲曲线），与相机 startActiveAnim(→0) 一致
    private fun springBackOverlay(button: View) {
        glassAnimation?.let { animation ->
            animation.springBack(overlayStartCenterX, overlayStartCenterY, ::dismissDragOverlay)
            return
        }
        val container = overlayContainer
        if (container == null) {
            dismissDragOverlay()
            return
        }
        val dx = container.x - overlayStartCenterX + container.width / 2f
        val dy = container.y - overlayStartCenterY + container.height / 2f
        updateOverlayIconPosition(overlayStartCenterX, overlayStartCenterY)
        container.translationX = dx
        container.translationY = dy
        container.animate()
            .translationX(0f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(250L)
            .setInterpolator(OvershootInterpolator(0.9f))
            .withEndAction { dismissDragOverlay() }
            .start()
    }

    // ---------- 覆盖窗口 ----------

    private fun showDragOverlay(button: View) {
        val context = button.context ?: return
        val density = context.resources.displayMetrics.density
        val iconSize = (ICON_SIZE_DP * density).toInt()

        val location = IntArray(2)
        button.getLocationOnScreen(location)
        val centerX = location[0] + button.width / 2f
        val centerY = location[1] + button.height / 2f
        overlayStartCenterX = centerX
        overlayStartCenterY = centerY

        val sourceIcon = activeIcon as? ImageView
        if (sourceIcon != null) TinyKeyguardGlassHook.animateShortcut(button, sourceIcon)?.let { animation ->
            glassAnimation = animation
            overlayContainer = animation.container
            animation.position(centerX, centerY)
            return
        }
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        val container = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                // 开启 = 不透明白；关闭 = 半透白
                setColor(if (isButtonActive(button)) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
            }
        }
        val icon = ImageView(context).apply {
            setImageDrawable(sourceIcon?.drawable)
            setColorFilter(sourceIcon?.colorFilter)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER
            }
        }
        container.addView(icon)

        val containerParams = FrameLayout.LayoutParams(
            (BUTTON_SIZE_DP * density).toInt(),
            (BUTTON_SIZE_DP * density).toInt(),
        ).apply {
            leftMargin = (centerX - BUTTON_SIZE_DP * density / 2f).toInt()
            topMargin = (centerY - BUTTON_SIZE_DP * density / 2f).toInt()
        }

        val overlay = FrameLayout(context).apply {
            setBackgroundColor(0x00000000)
        }
        overlay.addView(container, containerParams)

        val lp = WindowManager.LayoutParams().apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.MATCH_PARENT
            type = OVERLAY_WINDOW_TYPE
            flags = OVERLAY_WINDOW_FLAGS
            format = android.graphics.PixelFormat.TRANSLUCENT
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            gravity = Gravity.TOP or Gravity.START
            title = "mixflipmod_lock_shortcut"
        }
        runCatching {
            val privateFlagsField = WindowManager.LayoutParams::class.java
                .getDeclaredField("privateFlags")
                .apply { isAccessible = true }
            privateFlagsField.setInt(lp, privateFlagsField.getInt(lp) or 0x20000000)
        }

        runCatching {
            wm.addView(overlay, lp)
            this.overlay = overlay
            this.overlayContainer = container
            this.overlayWm = wm
        }.onFailure { log("add shortcut overlay window failed", it) }
    }

    private fun updateOverlayIconPosition(centerX: Float, centerY: Float) {
        glassAnimation?.let { animation ->
            animation.position(centerX, centerY)
            return
        }
        val container = overlayContainer ?: return
        val half = (BUTTON_SIZE_DP * container.resources.displayMetrics.density) / 2f
        container.layoutParams = (container.layoutParams as FrameLayout.LayoutParams).apply {
            leftMargin = (centerX - half).toInt()
            topMargin = (centerY - half).toInt()
        }
    }

    private fun dismissDragOverlay() {
        blurAnimator?.cancel()
        val overlay = overlay
        val wm = overlayWm
        if (overlay != null && wm != null) {
            // 模糊渐进回 0（与出现时对称），动画结束后再摘窗口
            val animator = ValueAnimator.ofFloat(lastBlurRatio.coerceIn(0f, 1f), 0f).apply {
                duration = 200L
                addUpdateListener { applyWindowBlur(overlay, it.animatedValue as Float) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        runCatching { wm.removeView(overlay) }
                        clearOverlayRefs()
                    }
                })
            }
            blurAnimator = animator
            animator.start()
        } else {
            clearOverlayRefs()
        }
    }

    private fun removeOverlayNow() {
        overlayContainer?.animate()?.cancel()
        blurAnimator?.cancel()
        blurAnimator = null
        val overlay = overlay
        val wm = overlayWm
        clearOverlayRefs()
        if (overlay != null && wm != null) {
            runCatching { wm.removeView(overlay) }
        }
    }

    private fun clearOverlayRefs() {
        glassAnimation?.close()
        glassAnimation = null
        blurAnimator = null
        overlay = null
        overlayContainer = null
        overlayWm = null
        overlayStartCenterX = 0f
        overlayStartCenterY = 0f
        lastBlurRatio = 0f
    }

    // ---------- 其他 ----------

    private fun findShortcutAt(event: MotionEvent): View? {
        val row = rowRef?.get() ?: return null
        if (row.width == 0 || row.height == 0) return null
        val location = IntArray(2)
        row.getLocationOnScreen(location)
        val rect = Rect(location[0], location[1], location[0] + row.width, location[1] + row.height)
        if (!rect.contains(event.rawX.toInt(), event.rawY.toInt())) return null
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) ?: continue
            val childLocation = IntArray(2)
            child.getLocationOnScreen(childLocation)
            val childRect = Rect(
                childLocation[0],
                childLocation[1],
                childLocation[0] + child.width,
                childLocation[1] + child.height,
            )
            if (childRect.contains(event.rawX.toInt(), event.rawY.toInt())) return child
        }
        return null
    }

    private fun isOnCameraCircle(event: MotionEvent): Boolean {
        val cameraIcon = cameraIconRef?.get() ?: return false
        if (cameraIcon.width == 0 || cameraIcon.height == 0) return false
        val location = IntArray(2)
        cameraIcon.getLocationOnScreen(location)
        val rect = Rect(
            location[0],
            location[1],
            location[0] + cameraIcon.width,
            location[1] + cameraIcon.height,
        )
        return rect.contains(event.rawX.toInt(), event.rawY.toInt())
    }

    // 只淡出/淡入我们自己的按钮（不动相机图标）
    private fun fadeRowOnly(visible: Boolean) {
        val row = rowRef?.get() ?: return
        val alpha = if (visible) 1f else 0f
        for (i in 0 until row.childCount) {
            row.getChildAt(i)?.animate()?.alpha(alpha)?.setDuration(120L)?.start()
        }
    }

    private fun setSiblingsVisible(active: View?, visible: Boolean) {
        val row = rowRef?.get() ?: return
        val alpha = if (visible) 1f else 0f
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) ?: continue
            if (child === active) continue
            child.animate().alpha(alpha).setDuration(120L).start()
        }
        cameraIconRef?.get()?.animate()?.alpha(alpha)?.setDuration(120L)?.start()
    }

    private fun isButtonActive(button: View): Boolean {
        val row = rowRef?.get() ?: return false
        val index = row.indexOfChild(button)
        if (index < 0 || index >= shortcuts.size) return false
        return shortcuts[index].isActive(button.context)
    }

    private fun performAction(button: View) {
        val index = rowRef?.get()?.indexOfChild(button) ?: -1
        if (index in shortcuts.indices) {
            shortcuts[index].action(button.context)
        }
        Handler(Looper.getMainLooper()).post { refreshButtonStates() }
    }

    // 手电筒权威状态：Settings.Global torch_state（MiuiFlashlightControllerImpl.dispatchModeChanged 写入）
    private fun isTorchOn(): Boolean {
        val context = rowRef?.get()?.context ?: return torchOn
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "torch_state", 0) == 1
        }.getOrDefault(torchOn)
    }

    private fun isMuted(context: Context): Boolean {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
        val mode = audioManager.ringerMode
        // 与控制中心静音磁贴一致：铃声模式为静音或振动都算"已静音"
        return mode == AudioManager.RINGER_MODE_SILENT || mode == AudioManager.RINGER_MODE_VIBRATE
    }

    // 与控制中心磁贴逐行一致（MiuiFlashlightTile.handleClick）：
    // 已开启 → 直接 setFlashlight(false)；未开启（小屏）→ 显示翻转手机引导弹窗 + setFlipListening(true)
    private fun toggleTorch(context: Context) {
        val controller = flashlightController
        if (controller != null) {
            val on = runCatching { controller.callMethod("isEnabled") as? Boolean }
                .getOrNull() ?: isTorchOn()
            if (on) {
                runCatching {
                    controller.callMethod("setFlashlight", false)
                }.onFailure { log("set flashlight failed", it) }
            } else {
                showFlipGuide(controller)
            }
            return
        }
        // 控制器不可用时的兜底：直接走 CameraManager（后置带闪光相机）
        runCatching {
            val manager = context.getSystemService(CameraManager::class.java) ?: return@runCatching
            val cameraId = torchCameraId ?: manager.cameraIdList.firstOrNull { id ->
                val characteristics = manager.getCameraCharacteristics(id)
                characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }?.also { torchCameraId = it } ?: return@runCatching
            val target = !isTorchOn()
            manager.setTorchMode(cameraId, target)
            torchOn = target
            Settings.Global.putInt(context.contentResolver, "torch_state", if (target) 1 else 0)
        }.onFailure { log("toggle torch failed", it) }
    }

    // 与控制中心一致的翻转向导：post Lambda0(controller, 2)（显示 mFlipDialog）+ setFlipListening(true)
    private fun showFlipGuide(controller: Any) {
        runCatching {
            val classLoader = controller.javaClass.classLoader
            val lambdaClass = Class.forName(
                "com.android.systemui.controlcenter.policy.MiuiFlashlightControllerImpl" +
                    "\$\$ExternalSyntheticLambda0",
                false,
                classLoader,
            )
            val lambda = lambdaClass
                .getConstructor(controller.javaClass, Int::class.javaPrimitiveType!!)
                .newInstance(controller, 2)
            val handler = runCatching { controller.getField("mHandler") as? Handler }.getOrNull()
            handler?.post(lambda as Runnable)
            controller.callMethod("setFlipListening", true)
        }.onFailure { log("show flip guide failed", it) }
    }

    // 与控制中心静音磁贴完全一致：miui.util.AudioManagerHelper.toggleSilent(ctx, 4)
    private fun toggleMute(context: Context) {
        val ok = runCatching {
            val helperClass = Class.forName("miui.util.AudioManagerHelper", false, context.classLoader)
            helperClass.getMethod(
                "toggleSilent",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            ).invoke(null, context, 4)
            true
        }.getOrDefault(false)
        if (ok) return
        // 兜底：直接切铃声模式
        runCatching {
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return@runCatching
            audioManager.ringerMode =
                if (isMuted(context)) AudioManager.RINGER_MODE_NORMAL
                else AudioManager.RINGER_MODE_SILENT
        }.onFailure { log("toggle mute failed", it) }
    }

    // 与相机一致的触感：MIUI IHapticFeedBack mesh_heavy（过半同款），失败回落系统震动
    private fun vibrateFeedback(context: Context) {
        val miuiOk = runCatching {
            val classLoader = context.classLoader
            val iface = classLoader.loadClass("com.miui.interfaces.IHapticFeedBack")
            val manager = classLoader.loadClass("miui.interfaces.InterfacesImplManager")
            val impl = manager.getMethod("getImpl", Class::class.java).invoke(null, iface)
                ?: return@runCatching false
            impl.javaClass.getMethod(
                "extExtHapticFeedback",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                String::class.java,
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ).invoke(impl, 0, -1, "mesh_heavy", 0, null)
            true
        }.getOrDefault(false)
        if (miuiOk) return
        runCatching {
            val vibrator = context.getSystemService(Vibrator::class.java) ?: return@runCatching
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 25, 50, 30), -1))
        }.onFailure { log("shortcut vibrate failed", it) }
    }

    private fun registerTorchStateObserver(context: Context) {
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor("torch_state"),
                false,
                object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        refreshButtonStates()
                    }
                },
            )
        }.onFailure { log("register torch state observer failed", it) }
    }
}
