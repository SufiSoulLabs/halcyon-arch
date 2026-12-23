package com.sufisoullabs.halcyonarch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Pure In-Place Living 60fps Overlay directly over the home-screen widget.
 *
 * Runs in an isolated, zero-dim, zero-chrome, see-through `singleInstance` task (`taskAffinity=""`)
 * so it NEVER pulls MainActivity forward, NEVER darkens your home screen, and shows ZERO app
 * buttons or text. Renders the live 60fps AGSL Arch pixel-for-pixel right on top of the exact
 * widget rectangle (`intent.sourceBounds`), letting you poke water ripples, summon shooting stars,
 * swipe the sky to change worlds, and tilt in 3D — then vanishes silently the instant you tap
 * anywhere outside the widget.
 */
class ArchPlayActivity : Activity(), SensorEventListener {

    private lateinit var archView: InPlaceArchView
    private var sensorManager: SensorManager? = null
    private var gravitySensor: Sensor? = null
    private val autoTilt = AutoCenterTilt(sensitivity = 3.4f, recenterRatePerSec = 0.36f)
    private var configDirty = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        suppressSystemTransition(open = true)
        window.setDecorFitsSystemWindows(false)

        archView = InPlaceArchView(
            ctx = this,
            onSwipeWorld = { delta ->
                configDirty = true
                HalcyonStore.update(this) { cfg ->
                    cfg.copy(worldMode = HalcyonLogic.cycleWorld(cfg.worldMode, delta))
                }
            },
            onTapOutside = { dismissSilently() },
        ).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(archView)
        }
        setContentView(root)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        alignToWidgetBounds(intent?.sourceBounds, intent?.getStringExtra(EXTRA_START_ZONE))
        triggerInitialWelcome(intent?.getStringExtra(EXTRA_START_ZONE))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        alignToWidgetBounds(intent.sourceBounds, intent.getStringExtra(EXTRA_START_ZONE))
        triggerInitialWelcome(intent.getStringExtra(EXTRA_START_ZONE))
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        dismissSilently()
    }

    @Deprecated("Instant silent dismiss back to home screen")
    override fun onBackPressed() {
        dismissSilently()
    }

    private fun alignToWidgetBounds(rawBounds: Rect?, zone: String?) {
        archView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                archView.viewTreeObserver.removeOnPreDrawListener(this)
                if (rawBounds != null && rawBounds.width() > 32 && rawBounds.height() > 24) {
                    val dm = resources.displayMetrics
                    val full = HalcyonLogic.reconstructWidgetRect(
                        rawBounds.left,
                        rawBounds.top,
                        rawBounds.right,
                        rawBounds.bottom,
                        isSkyZone = zone == ZONE_SKY,
                        screenW = dm.widthPixels,
                        screenH = dm.heightPixels,
                    )
                    val loc = IntArray(2)
                    archView.getLocationOnScreen(loc)
                    val inset = 2.5f * dm.density
                    archView.widgetRect = RectF(
                        full[0] - loc[0] + inset,
                        full[1] - loc[1] + inset,
                        full[2] - loc[0] - inset,
                        full[3] - loc[1] - inset,
                    )
                } else {
                    archView.widgetRect = null
                }
                return true
            }
        })
    }

    private fun triggerInitialWelcome(zone: String?) {
        archView.post {
            if (zone == ZONE_SKY) {
                archView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                archView.renderer.summonMeteor(0.62f, 0.24f)
            } else {
                archView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                archView.renderer.releaseLantern(0.50f, 0.64f)
            }
        }
    }

    private fun dismissSilently() {
        finish()
        suppressSystemTransition(open = false)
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

    override fun onResume() {
        super.onResume()
        autoTilt.reset()
        archView.setActive(true)
        gravitySensor?.let { s ->
            sensorManager?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        }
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

    private class InPlaceArchView(
        ctx: Context,
        private val onSwipeWorld: (delta: Int) -> Unit,
        private val onTapOutside: () -> Unit,
    ) : View(ctx), Choreographer.FrameCallback {
        val renderer = HalcyonArchRenderer(ctx)
        var widgetRect: RectF? = null
        private val choreographer = Choreographer.getInstance()
        private val swipeThresholdPx = 82f * ctx.resources.displayMetrics.density
        private var active = false
        private var lastNanos = 0L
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
            val cfg = HalcyonStore.load(context).copy(archCenterY = 0.42f, archWidthFrac = 0.84f)
            renderer.render(
                canvas = canvas,
                width = width,
                height = height,
                dtSec = dt,
                config = cfg,
                drawBackground = false,
                overrideArchRect = widgetRect,
            )
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downInside = renderer.isInsideArch(event.x, event.y)
                    swipedThisGesture = false
                    if (!downInside) {
                        onTapOutside()
                        return true
                    }
                    when (renderer.handleScreenTap(event.x, event.y)) {
                        1 -> performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        2 -> performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
