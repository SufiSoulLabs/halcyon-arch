package com.sufisoullabs.halcyonarch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min

/**
 * Tap-to-Play floating 60fps Museum Arch launched directly from the home-screen widget.
 *
 * Springs seamlessly out of the exact home-screen widget rectangle (`intent.sourceBounds`) while
 * blurring the real home screen into frosted glass behind it (`FLAG_BLUR_BEHIND`). Supports
 * posture-adaptive 3D tilt, crisp O-Haptics water/sky touches, horizontal swipe to switch worlds,
 * and shrinks right back into the widget when tapping outside.
 */
class ArchPlayActivity : Activity(), SensorEventListener {

    private lateinit var archView: FloatingArchView
    private lateinit var bottomCol: LinearLayout
    private lateinit var hintText: TextView
    private lateinit var worldPill: Button
    private lateinit var weatherPill: Button
    private lateinit var finishPill: Button

    private var sensorManager: SensorManager? = null
    private var gravitySensor: Sensor? = null
    private val autoTilt = AutoCenterTilt(sensitivity = 3.5f, recenterRatePerSec = 0.36f)
    private var configDirty = false
    private var closing = false

    // Morph origin relative to target floating Arch center
    private var morphScale = 0.72f
    private var morphTx = 0f
    private var morphTy = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        suppressSystemTransition(open = true)

        // Hardware frosted-glass blur of the real home screen behind the floating Arch (API 31+)
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply {
                blurBehindRadius = 52
            }
        }

        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        archView = FloatingArchView(
            ctx = this,
            onFirstPlay = {
                hintText.animate().alpha(0f).setDuration(350L).start()
            },
            onSwipeWorld = { delta ->
                configDirty = true
                HalcyonStore.update(this) { cfg ->
                    cfg.copy(worldMode = HalcyonLogic.cycleWorld(cfg.worldMode, delta))
                }
                refreshPills()
            },
            onTapOutside = { dismissBackToWidget() },
        ).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        root.addView(archView)

        // Quiet bottom tray right beneath the floating arch
        bottomCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(16.dp(), 0, 16.dp(), 36.dp())
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
            alpha = 0f
            translationY = 18f * dp
        }

        hintText = TextView(this).apply {
            text = "Tap sky · Drag water · Swipe arch to switch world · Tilt phone"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(Color.argb(220, 240, 236, 228))
            setPadding(0, 0, 0, 10.dp())
        }
        bottomCol.addView(hintText)

        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        worldPill = glassPill("World") {
            configDirty = true
            HalcyonStore.update(this) { cfg ->
                cfg.copy(worldMode = HalcyonLogic.cycleWorld(cfg.worldMode, +1))
            }
            refreshPills()
        }
        weatherPill = glassPill("Weather") {
            configDirty = true
            HalcyonStore.update(this) { it.copy(forceWeatherPreview = !it.forceWeatherPreview) }
            refreshPills()
        }
        finishPill = glassPill("Glass") {
            configDirty = true
            HalcyonStore.update(this) {
                it.copy(finish = if (it.finish == ArchFinish.OBSIDIAN) ArchFinish.TRAVERTINE else ArchFinish.OBSIDIAN)
            }
            refreshPills()
        }
        val settingsPill = glassPill("Settings") {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }

        pillRow.addView(worldPill)
        pillRow.addView(weatherPill)
        pillRow.addView(finishPill)
        pillRow.addView(settingsPill)
        bottomCol.addView(pillRow)
        root.addView(bottomCol)

        setContentView(root)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        refreshPills()
        setupWidgetSpringMorph(intent?.sourceBounds, intent?.getStringExtra(EXTRA_START_ZONE))
        triggerInitialWelcome(intent?.getStringExtra(EXTRA_START_ZONE))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        triggerInitialWelcome(intent.getStringExtra(EXTRA_START_ZONE))
    }

    @Deprecated("Back press uses smooth shrink-to-widget exit")
    override fun onBackPressed() {
        dismissBackToWidget()
    }

    private fun setupWidgetSpringMorph(rawBounds: Rect?, zone: String?) {
        archView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                archView.viewTreeObserver.removeOnPreDrawListener(this)
                val w = archView.width.coerceAtLeast(1)
                val h = archView.height.coerceAtLeast(1)
                val targetW = w * 0.84f
                val targetH = min(targetW * 1.27f, h * 0.72f)
                val targetCx = w * 0.5f
                val targetCy = h * 0.45f

                if (rawBounds != null && rawBounds.width() > 32 && rawBounds.height() > 24) {
                    val full = HalcyonLogic.reconstructWidgetRect(
                        rawBounds.left,
                        rawBounds.top,
                        rawBounds.right,
                        rawBounds.bottom,
                        isSkyZone = zone == ZONE_SKY,
                        screenW = w,
                        screenH = h,
                    )
                    val srcW = (full[2] - full[0]).coerceAtLeast(48).toFloat()
                    val srcH = (full[3] - full[1]).coerceAtLeast(48).toFloat()
                    val srcCx = (full[0] + full[2]) * 0.5f
                    val srcCy = (full[1] + full[3]) * 0.5f
                    val scaleX = srcW / targetW
                    val scaleY = srcH / targetH
                    morphScale = min(scaleX, scaleY).coerceIn(0.45f, 1.05f)
                    morphTx = srcCx - targetCx
                    morphTy = srcCy - targetCy
                } else {
                    morphScale = 0.80f
                    morphTx = 0f
                    morphTy = 0f
                }

                archView.pivotX = targetCx
                archView.pivotY = targetCy
                archView.scaleX = morphScale
                archView.scaleY = morphScale
                archView.translationX = morphTx
                archView.translationY = morphTy
                archView.alpha = 0.78f

                archView.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationX(0f)
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(290L)
                    .setInterpolator(OvershootInterpolator(0.75f))
                    .start()

                bottomCol.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(55L)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                return true
            }
        })
    }

    private fun dismissBackToWidget() {
        if (closing) return
        closing = true
        bottomCol.animate().alpha(0f).setDuration(140L).start()
        archView.animate()
            .scaleX(morphScale)
            .scaleY(morphScale)
            .translationX(morphTx)
            .translationY(morphTy)
            .alpha(0f)
            .setDuration(195L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                finish()
                suppressSystemTransition(open = false)
            }
            .start()
    }

    private fun suppressSystemTransition(open: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                if (open) OVERRIDE_TRANSITION_OPEN else OVERRIDE_TRANSITION_CLOSE,
                0,
                0,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun triggerInitialWelcome(zone: String?) {
        archView.post {
            if (zone == ZONE_SKY) archView.renderer.summonMeteor(0.62f, 0.24f)
            else archView.renderer.releaseLantern(0.50f, 0.64f)
        }
    }

    override fun onResume() {
        super.onResume()
        autoTilt.reset()
        archView.setActive(true)
        gravitySensor?.let { s ->
            sensorManager?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        }
        refreshPills()
    }

    override fun onPause() {
        archView.setActive(false)
        sensorManager?.unregisterListener(this)
        if (configDirty) {
            configDirty = false
            ArchPortalWidgetProvider.requestRefresh(this)
        }
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val (tx, ty) = autoTilt.update(event.values[0], event.values[1], event.timestamp)
        archView.renderer.setTiltTarget(tx, ty)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun refreshPills() {
        val cfg = HalcyonStore.load(this)
        val activeWorld = HalcyonLogic.resolveWorld(cfg.worldMode, HalcyonLogic.currentHourOfDay())
        worldPill.text = when (cfg.worldMode) {
            -1 -> "Auto · ${HalcyonStore.worldName(activeWorld).substringBefore(' ')}"
            else -> HalcyonStore.worldName(activeWorld).substringBefore(' ')
        }
        weatherPill.text = if (cfg.forceWeatherPreview) "Weather: On" else "Weather"
        styleGlassPill(weatherPill, cfg.forceWeatherPreview)
        finishPill.text = if (cfg.finish == ArchFinish.TRAVERTINE) "Stone" else "Glass"
    }

    private fun glassPill(label: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12.5f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding((13 * dp).toInt(), (9 * dp).toInt(), (13 * dp).toInt(), (9 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = (4 * dp).toInt()
                marginEnd = (4 * dp).toInt()
            }
            styleGlassPill(this, false)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun styleGlassPill(btn: Button, active: Boolean) {
        val dp = resources.displayMetrics.density
        btn.setTextColor(if (active) Color.parseColor("#0F111A") else Color.parseColor("#F5F2EC"))
        btn.background = GradientDrawable().apply {
            setColor(if (active) Color.parseColor("#F4D4A8") else Color.argb(185, 22, 26, 40))
            cornerRadius = 18 * dp
            setStroke(2, if (active) Color.parseColor("#F4D4A8") else Color.argb(95, 255, 250, 240))
        }
    }

    private class FloatingArchView(
        ctx: Context,
        private val onFirstPlay: () -> Unit,
        private val onSwipeWorld: (delta: Int) -> Unit,
        private val onTapOutside: () -> Unit,
    ) : View(ctx), Choreographer.FrameCallback {
        val renderer = HalcyonArchRenderer(ctx)
        private val choreographer = Choreographer.getInstance()
        private val swipeThresholdPx = 88f * ctx.resources.displayMetrics.density
        private var active = false
        private var lastNanos = 0L
        private var playedOnce = false
        private var downX = 0f
        private var downY = 0f
        private var downInside = false
        private var swipedThisGesture = false

        fun setActive(on: Boolean) {
            active = on
            choreographer.removeFrameCallback(this)
            if (on) {
                lastNanos = 0L
                choreographer.postFrameCallback(this)
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            invalidate()
            choreographer.postFrameCallback(this)
        }

        override fun onDraw(canvas: Canvas) {
            val now = System.nanoTime()
            val dt = if (lastNanos == 0L) 0f else (now - lastNanos) / 1_000_000_000f
            lastNanos = now
            val cfg = HalcyonStore.load(context).copy(archCenterY = 0.45f, archWidthFrac = 0.84f)
            renderer.render(canvas, width, height, dt, cfg, drawBackground = false)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downInside = renderer.isInsideArch(event.x, event.y)
                    swipedThisGesture = false
                    if (downInside) {
                        if (!playedOnce) {
                            playedOnce = true
                            onFirstPlay()
                        }
                        when (renderer.handleScreenTap(event.x, event.y)) {
                            1 -> performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            2 -> performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (downInside && !swipedThisGesture) {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        val startedInSky = downY < renderer.lastArchRect.centerY()
                        if (startedInSky && abs(dx) > swipeThresholdPx && abs(dx) > abs(dy) * 1.6f) {
                            swipedThisGesture = true
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onSwipeWorld(if (dx < 0f) +1 else -1)
                        } else if (renderer.handleScreenDrag(event.x, event.y)) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!downInside && abs(event.x - downX) < 36f && abs(event.y - downY) < 36f) {
                        onTapOutside()
                    }
                    performClick()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()

        override fun onDetachedFromWindow() {
            setActive(false)
            renderer.release()
            super.onDetachedFromWindow()
        }
    }

    companion object {
        const val EXTRA_START_ZONE = "start_zone"
        const val ZONE_SKY = "sky"
        const val ZONE_LAKE = "lake"
    }
}
