package com.sufisoullabs.halcyonarch

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.view.Choreographer
import android.view.MotionEvent
import android.view.SurfaceHolder
import kotlin.math.abs

/**
 * Hardware-accelerated AGSL live wallpaper engine for OxygenOS / Android 13-16.
 *
 * Guarantees 0.0% CPU & GPU when hidden (app open or screen off), auto-freezes on Battery Saver,
 * adapts 3D tilt naturally to any holding posture, breathes subtly with OxygenOS unlock/shade zoom
 * (`onZoomChanged`), and reports active world or custom-photo Material You colors (`onComputeColors`).
 */
class HalcyonWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = HalcyonEngine()

    inner class HalcyonEngine : Engine(), Choreographer.FrameCallback, SensorEventListener {
        private val choreographer = Choreographer.getInstance()
        private lateinit var renderer: HalcyonArchRenderer
        private var sensorManager: SensorManager? = null
        private var gravitySensor: Sensor? = null
        private var powerManager: PowerManager? = null
        private val autoTilt = AutoCenterTilt(sensitivity = 4.0f, recenterRatePerSec = 0.32f)

        private var config: HalcyonConfig = HalcyonConfig()
        private var lastColorWorld = -1
        private var visible = false
        private var running = false
        private var surfaceW = 0
        private var surfaceH = 0
        private var lastFrameNanos = 0L
        private var lastDrawnNanos = 0L
        private var pageOffsetPx = 0f
        private var zoomAmount = 0f
        private var targetZoomAmount = 0f

        private var downX = 0f
        private var downY = 0f
        private var lastTapMs = 0L

        private val onConfigChanged: () -> Unit = {
            config = HalcyonStore.load(applicationContext)
            runCatching { notifyColorsChanged() }
            if (visible && !running) drawOnce()
        }

        private val onWidgetTap: (Boolean, Float, Float) -> Unit = { isSky, nx, ny ->
            if (isSky) renderer.summonMeteor(nx, ny)
            else renderer.releaseLantern(nx, ny, renderer.lastArchRect.width(), renderer.lastArchRect.height())
            if (visible && !running) drawOnce()
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            renderer = HalcyonArchRenderer(applicationContext)
            config = HalcyonStore.load(applicationContext)
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            HalcyonStore.addConfigListener(onConfigChanged)
            HalcyonStore.addTapListener(onWidgetTap)
            WeatherJobService.schedule(applicationContext)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceW = width
            surfaceH = height
            if (visible) drawOnce()
        }

        override fun onOffsetsChanged(
            xOffset: Float,
            yOffset: Float,
            xOffsetStep: Float,
            yOffsetStep: Float,
            xPixelOffset: Int,
            yPixelOffset: Int,
        ) {
            super.onOffsetsChanged(xOffset, yOffset, xOffsetStep, yOffsetStep, xPixelOffset, yPixelOffset)
            // Subtle horizontal parallax when launcher scrolls pages (centered cleanly when static)
            pageOffsetPx = if (xOffsetStep in 0.01f..0.99f) (0.5f - xOffset) * surfaceW * 0.14f else 0f
        }

        override fun onZoomChanged(zoom: Float) {
            super.onZoomChanged(zoom)
            targetZoomAmount = zoom.coerceIn(0f, 1f)
            if (visible && !running) {
                zoomAmount = targetZoomAmount
                drawOnce()
            }
        }

        override fun onComputeColors(): WallpaperColors {
            val cfg = HalcyonStore.load(applicationContext)
            // If user picked their own Gallery photo, extract Material You colors from it!
            if (cfg.hasCustomBg) {
                val file = HalcyonStore.customBgFile(applicationContext)
                if (file.isFile) {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                    val thumb = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
                    if (thumb != null) {
                        return try {
                            WallpaperColors.fromBitmap(thumb)
                        } finally {
                            thumb.recycle()
                        }
                    }
                }
            }
            val worldId = HalcyonLogic.resolveWorld(cfg.worldMode, HalcyonLogic.currentHourOfDay())
            lastColorWorld = worldId
            val accent = HalcyonStore.worldAccentColors(worldId)
            return WallpaperColors(
                Color.valueOf(accent[0]),
                Color.valueOf(accent[1]),
                Color.valueOf(accent[2]),
                WallpaperColors.HINT_SUPPORTS_DARK_THEME,
            )
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            this.visible = visible
            if (visible) {
                config = HalcyonStore.load(applicationContext)
                val activeWorld = HalcyonLogic.resolveWorld(config.worldMode, HalcyonLogic.currentHourOfDay())
                if (lastColorWorld != -1 && lastColorWorld != activeWorld) {
                    lastColorWorld = activeWorld
                    runCatching { notifyColorsChanged() }
                }
                startLoop()
            } else {
                stopLoop()
            }
        }

        private fun startLoop() {
            // Battery Saver: render 1 crisp static frame and stay at 0% GPU!
            if (powerManager?.isPowerSaveMode == true) {
                stopLoop()
                drawOnce()
                return
            }
            if (running) return
            running = true
            autoTilt.reset()
            lastFrameNanos = 0L
            lastDrawnNanos = 0L
            gravitySensor?.let { s ->
                sensorManager?.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
            }
            choreographer.postFrameCallback(this)
        }

        private fun stopLoop() {
            running = false
            choreographer.removeFrameCallback(this)
            sensorManager?.unregisterListener(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!running || !visible) return
            // Re-check Battery Saver cleanly
            if (powerManager?.isPowerSaveMode == true) {
                stopLoop()
                return
            }

            // Respect user FPS cap (30fps or 60fps) to keep GPU cool on 120Hz OnePlus displays
            val minIntervalNanos = 1_000_000_000L / config.fpsCap.coerceIn(30, 60)
            if (lastDrawnNanos == 0L || frameTimeNanos - lastDrawnNanos >= minIntervalNanos - 1_500_000L) {
                val dtSec = if (lastFrameNanos == 0L) 0f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                lastFrameNanos = frameTimeNanos
                lastDrawnNanos = frameTimeNanos
                zoomAmount += (targetZoomAmount - zoomAmount) * (dtSec * 10f).coerceIn(0f, 1f)
                drawFrame(dtSec)
            }
            choreographer.postFrameCallback(this)
        }

        private fun drawOnce() {
            drawFrame(0f)
        }

        private fun drawFrame(dtSec: Float) {
            if (surfaceW <= 0 || surfaceH <= 0) return
            val holder = surfaceHolder ?: return
            val canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                ?: runCatching { holder.lockCanvas() }.getOrNull()
                ?: return
            try {
                val zoomScale = 1f - zoomAmount * 0.055f
                renderer.render(canvas, surfaceW, surfaceH, dtSec, config, pageOffsetPx, drawBackground = true, zoomScale = zoomScale)
            } finally {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.x - downX) < 32f && abs(event.y - downY) < 32f) {
                        handleDedupTap(event.x, event.y)
                    }
                }
            }
            super.onTouchEvent(event)
        }

        override fun onCommand(
            action: String?,
            x: Int,
            y: Int,
            z: Int,
            extras: Bundle?,
            resultRequested: Boolean,
        ): Bundle? {
            if (action == WallpaperManager.COMMAND_TAP) {
                handleDedupTap(x.toFloat(), y.toFloat())
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        private fun handleDedupTap(x: Float, y: Float) {
            val now = System.currentTimeMillis()
            if (now - lastTapMs < 180L) return
            lastTapMs = now
            renderer.handleScreenTap(x, y)
            if (visible && !running) drawOnce()
        }

        override fun onSensorChanged(event: SensorEvent) {
            val (tx, ty) = autoTilt.update(event.values[0], event.values[1], event.timestamp)
            renderer.setTiltTarget(tx, ty)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        override fun onDestroy() {
            stopLoop()
            HalcyonStore.removeConfigListener(onConfigChanged)
            HalcyonStore.removeTapListener(onWidgetTap)
            renderer.release()
            super.onDestroy()
        }
    }
}
