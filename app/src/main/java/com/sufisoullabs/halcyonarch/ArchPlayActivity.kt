package com.sufisoullabs.halcyonarch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Tap-to-Play floating 60fps Museum Arch popup launched directly from the home-screen widget.
 *
 * Floats cleanly over your dimmed home screen with live gravity-tilt 3D parallax, instant
 * exact-fingertip water ripples & wish lanterns, shooting stars, and zero-permission music glow.
 * Tap anywhere outside the arch to tuck it right back onto your home screen.
 */
class ArchPlayActivity : Activity(), SensorEventListener {

    private lateinit var archView: FloatingArchView
    private lateinit var hintText: TextView
    private lateinit var worldPill: Button
    private lateinit var weatherPill: Button
    private lateinit var finishPill: Button

    private var sensorManager: SensorManager? = null
    private var gravitySensor: Sensor? = null
    private var configDirty = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
            onTapOutside = {
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            },
        ).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        root.addView(archView)

        // Quiet bottom tray right beneath the floating arch
        val bottomCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(16.dp(), 0, 16.dp(), 36.dp())
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
        }

        hintText = TextView(this).apply {
            text = "Tap sky for shooting star · Touch lake for ripples · Tilt phone"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.argb(215, 240, 236, 228))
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
                val next = when (cfg.worldMode) {
                    -1 -> HalcyonLogic.WORLD_MOMIJI
                    HalcyonLogic.WORLD_MOMIJI -> HalcyonLogic.WORLD_EMBER
                    HalcyonLogic.WORLD_EMBER -> HalcyonLogic.WORLD_FUJI
                    else -> -1
                }
                cfg.copy(worldMode = next)
            }
            refreshPills()
        }
        weatherPill = glassPill("Rain") {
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
        triggerInitialWelcome(intent?.getStringExtra(EXTRA_START_ZONE))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        triggerInitialWelcome(intent.getStringExtra(EXTRA_START_ZONE))
    }

    private fun triggerInitialWelcome(zone: String?) {
        archView.post {
            if (zone == ZONE_SKY) archView.renderer.summonMeteor(0.62f, 0.24f)
            else archView.renderer.releaseLantern(0.50f, 0.64f)
        }
    }

    override fun onResume() {
        super.onResume()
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
        val tx = (-event.values[0] / 6.0f).coerceIn(-1f, 1f)
        val ty = ((event.values[1] - 5.5f) / 6.0f).coerceIn(-1f, 1f)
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
            setOnClickListener { onClick() }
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
        private val onTapOutside: () -> Unit,
    ) : View(ctx), Choreographer.FrameCallback {
        val renderer = HalcyonArchRenderer(ctx)
        private val choreographer = Choreographer.getInstance()
        private var active = false
        private var lastNanos = 0L
        private var playedOnce = false
        private var downX = 0f
        private var downY = 0f
        private var downInside = false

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
                    if (downInside) {
                        if (!playedOnce) {
                            playedOnce = true
                            onFirstPlay()
                        }
                        renderer.handleScreenTap(event.x, event.y)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (downInside) renderer.handleScreenDrag(event.x, event.y)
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
