package com.parallelc.mixflipmod.hook

import android.content.Context
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.TextView
import android.view.animation.OvershootInterpolator
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.field
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method
import java.util.concurrent.atomic.AtomicReference

internal object TinyKeyguardGlassHook {
    private const val BACKGROUND_BLUR = "background_blur_enable"
    private const val HIGH_CONTRAST = "high_text_contrast_enabled"
    private const val GLASS_CLOCK_WEIGHT = 650
    private const val GLASS_CLOCK_SIZE_SCALE = 1.14f
    @Volatile private var activeController: Controller? = null

    fun animateShortcut(button: View, source: ImageView): ShortcutAnimation? =
        runCatching { activeController?.animateShortcut(button, source) }
            .onFailure { log("[sysui] cover glass shortcut animation unavailable", it) }
            .getOrNull()

    fun install(loader: ClassLoader) {
        val device = loader.findClass("com.miui.clock.utils.DeviceConfig")
        if (!device.field("GLASS_MATERIAL_SUPPORT").getBoolean(null)) return
        val glass = NativeGlass(loader)
        val clock = loader.findClass("com.miui.clock.tiny.classic.ClassicClockView")
        val clockTime = clock.field("mClockTime")
        val camera = CameraHooks(loader)
        val blurEnabled = device.method("isBackgroundBlurEnabled", Context::class.java)
        val highContrast = device.method("isHighTextContrastEnabled", Context::class.java)
        hook(clock.method("onFinishInflate"), after { chain, result ->
            val host = chain.thisObject as ViewGroup
            val digits = clockTime.get(host) as? TextView ?: return@after result
            host.addOnAttachStateChangeListener(Controller(host, digits, glass, camera) { context ->
                blurEnabled.invoke(null, context) == 1 && highContrast.invoke(null, context) == false
            })
            result
        })
        runCatching { hookCameraMotion(loader) }
            .onFailure { log("[sysui] cover glass camera animation unavailable", it) }
        logInfo("[sysui] cover lock glass hook installed")
    }

    private fun hookCameraMotion(loader: ClassLoader) {
        val camera = loader.findClass($$"com.android.keyguard.MiuiTinyKeyguardCameraView$MiuiKeyguardCameraViewInternal")
        val updates = camera.method("updateViews")
        val hide = camera.method("hideCameraAnimView", Boolean::class.javaPrimitiveType!!)
        val detach = camera.method("onDetachedFromWindow")
        val applyBlur = camera.method("applyBlurRatio", Float::class.javaPrimitiveType!!)
        val background = camera.field("mIconViewContainer")
        val scrim = camera.field("mCameraScrimView")
        val centerX = camera.field("mPreViewCenterX")
        val centerY = camera.field("mPreViewCenterY")
        val width = camera.field("mPreViewWidth")
        val height = camera.field("mPreViewHeight")
        val opacity = camera.field("mIconAlpha")
        val baseWidth = camera.field("mIconWidth")
        val showing = camera.field("mShowing")
        val mainHandler = Handler(Looper.getMainLooper())
        val nextFrame = AtomicReference<CameraFrame?>()
        val draw = Runnable { nextFrame.getAndSet(null)?.let { activeController?.drawCameraFrame(it) } }
        val origin = IntArray(2)

        // 原相机窗口的全屏模糊会盖住下层玻璃采样，所以只有玻璃动画接管时把该窗口的模糊置零。
        hook(applyBlur) { chain ->
            if (activeController != null && camera.isInstance(chain.thisObject)) chain.proceed(arrayOf(0f))
            else chain.proceed()
        }

        // 相机动画跑在独立窗口和线程中，原窗口继续显示预览和图标，圆底的位置同步给主线程。
        hook(updates, after { chain, result ->
            val animation = chain.thisObject as? View ?: return@after result
            if (activeController == null || !animation.isShown || !showing.getBoolean(animation)) return@after result
            val size = baseWidth.getInt(animation)
            if (size <= 0) return@after result
            animation.getLocationOnScreen(origin)
            nextFrame.set(CameraFrame(animation, centerX.getFloat(animation) + origin[0],
                centerY.getFloat(animation) + origin[1], width.getFloat(animation), height.getFloat(animation),
                opacity.getFloat(animation), size,
            ))
            (background.get(animation) as? View)?.alpha = 0f
            (scrim.get(animation) as? View)?.alpha = 0f
            if (!mainHandler.hasCallbacks(draw)) mainHandler.post(draw)
            result
        })
        listOf(hide, detach).forEach { method ->
            hook(method, after { chain, result ->
                val animation = chain.thisObject as? View ?: return@after result
                nextFrame.updateAndGet { it?.takeUnless { frame -> frame.owner === animation } }
                mainHandler.post { activeController?.closeCameraFrame(animation) }
                result
            })
        }
    }

    private data class CameraFrame(
        val owner: View, val x: Float, val y: Float, val width: Float, val height: Float, val alpha: Float, val size: Int,
    )

    private class NativeGlass(loader: ClassLoader) {
        private val timeView = loader.findClass("com.miui.clock.allInOne.TimeView").getConstructor(Context::class.java)
        private val blurUtils = loader.findClass("com.miui.clock.utils.MiuiBlurUtils")
        private val applyMaterial = blurUtils.method("setGlassEffectMethod", View::class.java, FloatArray::class.java)

        fun create(context: Context): View {
            val view = timeView.newInstance(context) as View
            view.callMethod("setMiGlassEffectEnable", true)
            view.callMethod("setTextColor", Color.WHITE)
            view.callMethod("setGlassColor", Color.WHITE, true)
            applyMaterial.invoke(null, view, view.callMethod("getGlassData") as FloatArray)
            return view
        }
    }

    private class CameraHooks(loader: ClassLoader) {
        private val cameraClass = loader.findClass("com.android.keyguard.widget.TinyCameraView")
        private val templateClass = loader.findClass("com.android.keyguard.tinyPanel.TemplateItemBean")
        private val update = cameraClass.method("updateCameraStatus", templateClass, Boolean::class.javaPrimitiveType!!)
        private val template = cameraClass.field("mTemplateItemBean")
        private val powerSave = cameraClass.field("mSuperPowerModeOn")
        private val cameraButton = cameraClass.field("mCameraIconBgView")
        private val cameraIcon = cameraClass.field("mCameraIconView")
        private val blur = loader.findClass("com.miui.clock.utils.MiuiBlurUtils")
        private val clearBlur = blur.method("clearContainerPassBlur", View::class.java)
        private val clearBlend = blur.method("clearMiBackgroundBlendColor", View::class.java)
        private val owners = mutableMapOf<View, Button>() // 仅在主线程、效果显示期间持有相机按钮。

        init {
            hook(update, after { chain, result ->
                if (chain.args[1] != true) owners[chain.thisObject]?.suppressBackground()
                result
            })
        }

        fun isPowerSaving(camera: View): Boolean = powerSave.getBoolean(camera)

        fun getSource(camera: View): Pair<ViewGroup, ImageView>? {
            val button = cameraButton.get(camera) as? ViewGroup ?: return null
            val icon = cameraIcon.get(camera) as? ImageView ?: return null
            return button to icon
        }

        fun bind(camera: View, appearance: Button) {
            owners[camera] = appearance
        }

        fun suppressBlur(button: View) {
            clearBlur.invoke(null, button)
            clearBlend.invoke(null, button)
        }

        fun unbind(camera: View) {
            owners.remove(camera)
        }

        fun refreshNativeAppearance(camera: View) {
            update.invoke(camera, template.get(camera), isPowerSaving(camera))
        }
    }

    // 壁纸采样由经典时钟容器提供。把数字和圆底绘制在同一个 overlay，原快捷键仍负责接收手势。
    private class Controller(
        private val host: ViewGroup,
        digits: TextView,
        private val glass: NativeGlass,
        private val cameraHooks: CameraHooks,
        private val canUseMaterial: (Context) -> Boolean,
    ) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private val clock = Clock(host, digits, glass)
        private val buttons = mutableListOf<Button>()
        private val resolver = host.context.contentResolver
        private val cameraId = host.resources.getIdentifier("miui_tiny_keyguard_camera_view", "id", host.context.packageName)
        private val notificationListId = host.resources.getIdentifier("tiny_notif_list", "id", host.context.packageName)
        private var camera: ViewGroup? = null
        private var notificationList: ViewGroup? = null
        private var shortcutRow: ViewGroup? = null
        private var boundCamera = false
        private var materialAvailable = false
        private var failed = false
        private var shortcutAnimation: ShortcutAnimation? = null
        private var cameraFrameOwner: View? = null
        private var cameraRound: View? = null
        private val hostOrigin = IntArray(2)
        private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = updateEligibility()
        }

        override fun onViewAttachedToWindow(view: View) {
            resolver.registerContentObserver(Settings.Secure.getUriFor(BACKGROUND_BLUR), false, observer)
            resolver.registerContentObserver(Settings.Secure.getUriFor(HIGH_CONTRAST), false, observer)
            updateEligibility()
            host.viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onViewDetachedFromWindow(view: View) {
            host.viewTreeObserver.removeOnPreDrawListener(this)
            resolver.unregisterContentObserver(observer)
            restore()
        }

        private fun updateEligibility() {
            materialAvailable = runCatching { canUseMaterial(host.context) }.getOrDefault(false)
            host.invalidate()
        }

        override fun onPreDraw(): Boolean {
            if (!failed) runCatching { refresh() }.onFailure {
                failed = true
                restore()
                log("[sysui] cover lock glass rendering failed", it)
            }
            return true
        }

        private fun refresh() {
            if (!materialAvailable || !host.isShown || host.display?.state != Display.STATE_ON) {
                if (clock.active || buttons.isNotEmpty()) restore()
                return
            }
            if (camera?.isAttachedToWindow != true && cameraId != 0) {
                if (camera != null) restoreButtons()
                camera = host.rootView.findViewById<ViewGroup>(cameraId)
            }
            if (notificationList?.isAttachedToWindow != true && notificationListId != 0) {
                notificationList = host.rootView.findViewById<ViewGroup>(notificationListId)
            }
            val cameraView = camera
            if (cameraView != null && cameraHooks.isPowerSaving(cameraView)) {
                restore()
                return
            }
            clock.refresh()
            if (clock.active) activeController = this
            else if (activeController === this) activeController = null
            if (cameraView == null) return
            if (!boundCamera) {
                cameraHooks.getSource(cameraView)?.let { (button, icon) ->
                    val appearance = Button(host, button, icon, glass,
                        clearNativeBlur = { cameraHooks.suppressBlur(button) },
                        restoreNativeAppearance = { cameraHooks.refreshNativeAppearance(cameraView) },
                    )
                    buttons += appearance
                    cameraHooks.bind(cameraView, appearance)
                    boundCamera = true
                }
            }
            if (shortcutRow == null) {
                val row = cameraView.findViewWithTag<ViewGroup>(TinyKeyguardShortcutHook.TAG_SHORTCUT_ROW)
                shortcutRow = row
                if (row != null) {
                    for (index in 0 until row.childCount) {
                        val button = row.getChildAt(index) as? ViewGroup ?: continue
                        val icon = button.getChildAt(0) as? ImageView ?: continue
                        buttons += Button(host, button, icon, glass)
                    }
                }
            }
            buttons.forEach { it.refresh(notificationList) }
        }

        private fun restore() {
            if (activeController === this) activeController = null
            shortcutAnimation?.close()
            shortcutAnimation = null
            closeCameraFrame(cameraFrameOwner)
            clock.restore()
            restoreButtons()
            notificationList = null
        }

        private fun restoreButtons() {
            if (boundCamera) {
                camera?.let(cameraHooks::unbind)
            }
            buttons.forEach { it.restore() }
            buttons.clear()
            boundCamera = false
            camera = null
            shortcutRow = null
        }

        fun animateShortcut(button: View, source: ImageView): ShortcutAnimation? {
            if (!materialAvailable || !clock.active || !host.isShown || host.display?.state != Display.STATE_ON ||
                button.rootView !== host.rootView || button.width <= 0 || source.width <= 0
            ) return null
            val drawable = source.drawable?.constantState?.newDrawable(host.resources)?.mutate() ?: return null
            val container = FrameLayout(host.context).apply {
                clipChildren = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val size = button.width
            val inset = padding(host)
            val round = glass.create(host.context)
            container.addView(round, FrameLayout.LayoutParams(size + 2 * inset, size + 2 * inset).apply {
                leftMargin = -inset
                topMargin = -inset
            })
            CircleGlyph().set(round, size + 2 * inset, size + 2 * inset, (size * 0.96f).toInt())
            val glyph = ImageView(host.context).apply {
                scaleType = source.scaleType
                setImageDrawable(drawable)
                setColorFilter(Color.BLACK)
            }
            container.addView(glyph, FrameLayout.LayoutParams(source.width, source.height, Gravity.CENTER))
            place(container, 0, 0, size, size)
            host.overlay.add(container)
            return ShortcutAnimation(host, button, container).also { shortcutAnimation = it }
        }

        fun drawCameraFrame(frame: CameraFrame) {
            if (!host.isShown || host.display?.state != Display.STATE_ON ||
                frame.owner.display?.displayId != host.display?.displayId
            ) return
            if (cameraFrameOwner !== frame.owner) closeCameraFrame(cameraFrameOwner)
            val round = cameraRound ?: runCatching {
                val inset = padding(host)
                val width = frame.size + 2 * inset
                glass.create(host.context).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    place(this, 0, 0, width, width)
                    CircleGlyph().set(this, width, width, (frame.size * 0.96f).toInt())
                    host.overlay.add(this)
                    cameraFrameOwner = frame.owner
                    cameraRound = this
                    logInfo("[sysui] drawing cover glass camera animation")
                }
            }.onFailure { log("[sysui] drawing cover glass camera animation failed", it) }
                .getOrNull() ?: return
            host.getLocationOnScreen(hostOrigin)
            round.translationX = frame.x - hostOrigin[0] - round.width / 2f
            round.translationY = frame.y - hostOrigin[1] - round.height / 2f
            round.scaleX = frame.width / frame.size
            round.scaleY = frame.height / frame.size
            round.alpha = frame.alpha.coerceIn(0f, 1f)
        }

        fun closeCameraFrame(owner: View?) {
            if (cameraFrameOwner !== owner) return
            cameraRound?.let(host.overlay::remove)
            cameraFrameOwner = null
            cameraRound = null
        }
    }

    internal class ShortcutAnimation(
        private val host: ViewGroup,
        private val button: View,
        val container: FrameLayout,
    ) {
        private val hostPos = IntArray(2)
        private var closed = false
        val screenSpan: Int get() = maxOf(host.width, host.height)

        fun position(centerX: Float, centerY: Float) {
            if (closed) return
            updateTransform(centerX, centerY) { x, y ->
                container.translationX = x
                container.translationY = y
            }
        }

        fun springBack(centerX: Float, centerY: Float, onEnd: () -> Unit) {
            if (closed) {
                onEnd()
                return
            }
            updateTransform(centerX, centerY) { x, y ->
                container.animate().translationX(x).translationY(y)
                    .scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(250L).setInterpolator(OvershootInterpolator(0.9f))
                    .withEndAction(onEnd).start()
            }
        }

        private inline fun updateTransform(centerX: Float, centerY: Float, update: (Float, Float) -> Unit) {
            host.getLocationOnScreen(hostPos)
            update(centerX - hostPos[0] - container.width / 2f, centerY - hostPos[1] - container.height / 2f)
        }

        fun close() {
            if (closed) return
            closed = true
            container.animate().cancel()
            host.overlay.remove(container)
            button.animate().cancel()
            button.alpha = 1f
        }
    }

    private class Clock(private val host: ViewGroup, private val source: TextView, private val glass: NativeGlass) {
        private var renderer: View? = null
        private var frame: Digits? = null
        private val measurePaint = Paint()
        private val normalBounds = Rect()
        private val glassBounds = Rect()
        val active: Boolean get() = renderer != null

        fun refresh() {
            if (source.width <= 0 || source.height <= 0 || source.text.isNullOrEmpty() || source.visibility == View.GONE) {
                restore()
                return
            }
            val render = renderer ?: run {
                if (source.visibility != View.VISIBLE) return
                glass.create(source.context).also {
                    it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    host.overlay.add(it)
                    renderer = it
                }
            }

            val digits = Digits(
                source.text.toString(), source.left, source.top,
                source.baseline, (source.layout?.getLineLeft(0) ?: 0f) + source.compoundPaddingLeft,
                source.textSize, source.typeface, source.left > host.width - source.right,
            )
            if (digits != frame) {
                drawDigits(render, digits)
                frame = digits
            }
            render.alpha = source.alpha
            if (source.visibility == View.VISIBLE) source.visibility = View.INVISIBLE
        }

        private fun drawDigits(render: View, digits: Digits) {
            val font = Typeface.create(digits.font ?: Typeface.DEFAULT, GLASS_CLOCK_WEIGHT, false)
            val size = digits.size * GLASS_CLOCK_SIZE_SCALE
            source.paint.getTextBounds(digits.text, 0, digits.text.length, normalBounds)
            measurePaint.set(source.paint)
            measurePaint.typeface = font
            measurePaint.textSize = size
            measurePaint.getTextBounds(digits.text, 0, digits.text.length, glassBounds)

            // 按原数字靠近屏幕的一边对齐，放大时保持字形的垂直中心，给日期和电量留出原有空间。
            val edgeOffset = if (digits.alignRight) normalBounds.right - glassBounds.right
            else normalBounds.left - glassBounds.left
            val drawX = digits.left + digits.start + edgeOffset
            val drawY = digits.top + digits.baseline + normalBounds.exactCenterY() - glassBounds.exactCenterY()
            val inset = padding(host)
            val left = (drawX + glassBounds.left).toInt() - inset
            val top = (drawY + glassBounds.top).toInt() - inset
            place(render, left, top, glassBounds.width() + inset * 2, glassBounds.height() + inset * 2)
            render.callMethod("setClockParams", GLASS_CLOCK_WEIGHT.toFloat(), 100f, 28f)
            render.callMethod("setTypeface", font)
            render.callMethod("setSizeInternal", size)
            render.callMethod("setDrawTextX", drawX - left)
            render.callMethod("setDrawTextY", drawY - top)
            render.callMethod("setText", digits.text)
            render.contentDescription = digits.text
            render.invalidate()
        }

        fun restore() {
            renderer?.let(host.overlay::remove) ?: return
            renderer = null
            frame = null
            if (source.visibility == View.INVISIBLE) source.visibility = View.VISIBLE
        }
    }

    private data class Digits(
        val text: String, val left: Int, val top: Int, val baseline: Int,
        val start: Float, val size: Float, val font: Typeface?, val alignRight: Boolean,
    )

    private class Button(
        private val host: ViewGroup, private val button: ViewGroup, private val source: ImageView,
        private val glass: NativeGlass, private val clearNativeBlur: (() -> Unit)? = null,
        private val restoreNativeAppearance: (() -> Unit)? = null,
    ) {
        private val hostPos = IntArray(2)
        private val buttonPos = IntArray(2)
        private val circleGlyph = CircleGlyph()
        private val buttonBounds = Rect()
        private val notificationBounds = Rect()
        private var circle: View? = null
        private var icon: ImageView? = null
        private var lastDrawable: Drawable? = null
        private var background: Drawable? = null
        private var backgroundAlpha = 255
        private var originalAlpha = 1f
        private var diameter = 0

        fun refresh(notificationList: ViewGroup?) {
            if (!button.isShown || !source.isShown || button.width == 0 || source.width == 0 || source.drawable == null) {
                circle?.visibility = View.INVISIBLE
                icon?.visibility = View.INVISIBLE
                return
            }
            // 通知位于时钟采样层上方。重叠时保留原按钮的图层，以免通知盖住玻璃按钮。
            if (overlapsNotification(notificationList)) {
                restore()
                return
            }
            val round = circle ?: createViews()
            val glyph = icon ?: return
            round.visibility = View.VISIBLE
            glyph.visibility = View.VISIBLE
            if (source.alpha != 0f) source.alpha = 0f
            hideDrawableBackground()

            host.getLocationOnScreen(hostPos)
            button.getLocationOnScreen(buttonPos)
            val left = buttonPos[0] - hostPos[0]
            val top = buttonPos[1] - hostPos[1]
            val inset = padding(host)
            val width = button.width + 2 * inset
            val height = button.height + 2 * inset
            place(round, left - inset, top - inset, width, height)
            place(glyph, left + source.left, top + source.top, source.width, source.height)
            val nextDiameter = (minOf(button.width, button.height) * 0.96f).toInt()
            if (diameter != nextDiameter) {
                circleGlyph.set(round, width, height, nextDiameter)
                diameter = nextDiameter
            }
            round.alpha = button.alpha
            glyph.alpha = button.alpha
            if (lastDrawable !== source.drawable) {
                lastDrawable = source.drawable
                glyph.setImageDrawable(source.drawable?.constantState?.newDrawable(button.resources)?.mutate())
            }
        }

        private fun overlapsNotification(list: ViewGroup?): Boolean {
            if (list == null || !list.isShown || list.alpha == 0f || !button.getGlobalVisibleRect(buttonBounds)) {
                return false
            }
            for (index in 0 until list.childCount) {
                val row = list.getChildAt(index)
                if (row.isShown && row.alpha > 0f && row.getGlobalVisibleRect(notificationBounds) &&
                    Rect.intersects(buttonBounds, notificationBounds)
                ) return true
            }
            return false
        }

        fun suppressBackground() {
            if (circle == null) return
            clearNativeBlur?.invoke()
            hideDrawableBackground()
        }

        private fun hideDrawableBackground() {
            if (button.background !== background) {
                background?.alpha = backgroundAlpha
                background = button.background
                backgroundAlpha = background?.alpha ?: 255
            }
            background?.let { if (it.alpha != 0) it.alpha = 0 }
        }

        private fun createViews(): View {
            originalAlpha = source.alpha
            val round = glass.create(host.context)
            round.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            host.overlay.add(round)
            circle = round
            icon = ImageView(source.context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = source.scaleType
                setColorFilter(Color.BLACK)
                host.overlay.add(this)
            }
            suppressBackground()
            return round
        }

        fun restore() {
            val round = circle ?: return
            host.overlay.remove(round)
            icon?.let(host.overlay::remove)
            circle = null
            icon = null
            diameter = 0
            lastDrawable = null
            source.alpha = originalAlpha
            background?.alpha = backgroundAlpha
            background = null
            runCatching { restoreNativeAppearance?.invoke() }
                .onFailure { log("[sysui] restoring cover camera background failed", it) }
        }
    }

    private class CircleGlyph {
        private val font = Typeface.create("sans-serif", Typeface.NORMAL)
        private val paint = Paint().apply { typeface = font }
        private val bounds = Rect()

        fun set(view: View, width: Int, height: Int, size: Int) {
            val symbol = "●"
            paint.textSize = size.toFloat()
            paint.getTextBounds(symbol, 0, symbol.length, bounds)
            val measured = maxOf(bounds.width(), bounds.height()).coerceAtLeast(1)
            paint.textSize = paint.textSize * size / measured
            paint.getTextBounds(symbol, 0, symbol.length, bounds)
            view.callMethod("setTypeface", font)
            view.callMethod("setSizeInternal", paint.textSize)
            view.callMethod("setDrawTextX", width / 2f - bounds.exactCenterX())
            view.callMethod("setDrawTextY", height / 2f - bounds.exactCenterY())
            view.callMethod("setText", symbol)
            view.invalidate()
        }
    }

    private fun padding(host: View): Int = (17 * host.resources.displayMetrics.density).toInt()

    private fun place(view: View, x: Int, y: Int, width: Int, height: Int) {
        if (view.left == x && view.top == y && view.width == width && view.height == height) return
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(x, y, x + width, y + height)
    }
}
