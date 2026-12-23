package com.sufisoullabs.halcyonarch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.media.AudioManager
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Shared Museum Arch + Halcyon AGSL RuntimeShader renderer used by HalcyonWallpaperService,
 * ArchPlayActivity (Tap-to-Play floating arch), and MainActivity's live setup preview.
 *
 * Battery discipline:
 *  - Only 1 decoded Halcyon sky Bitmap (~4 MB) is kept in RAM at any time.
 *  - The atmospheric blurred wallpaper surrounding the arch is pre-rendered ONCE per world/size
 *    into a tiny cached bitmap (zero per-frame blur cost).
 *  - The AGSL shader only shades pixels inside the clipped Museum Arch (~20% of screen area).
 */
class HalcyonArchRenderer(private val context: Context) {

    private data class Lantern(var x: Float, var y: Float, var vy: Float, var sway: Float, var scale: Float)
    private data class Mote(var x: Float, var y: Float, val r: Float, val rot: Float)
    private data class GlassDrop(var x: Float, var y: Float, var r: Float, var speed: Float, var phase: Float)

    private val shaderSrc: String = context.assets.open("halcyon.agsl").bufferedReader().use { it.readText() }
    private var runtimeShader: RuntimeShader? = runCatching { RuntimeShader(shaderSrc) }.getOrNull()
    private val audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var activeWorldId = -1
    private var activeBitmap: Bitmap? = null
    private var cachedWall: Bitmap? = null
    private var cachedWallWorld = -1
    private var cachedWallW = 0
    private var cachedWallH = 0
    private var cachedCustomBgVersion = -1L

    // Interactive state
    private var timeSec = 0f
    private var camZ = 0f
    private var weatherMix = 0f
    private var musicPhase = 0f
    private var beatPulse = 0f
    private var musicActive = false
    private var lastMusicCheckMs = 0L
    private var lastDragRippleMs = 0L
    private var tiltX = 0f
    private var tiltY = 0f
    private var targetTiltX = 0f
    private var targetTiltY = 0f
    private var worldFadeAlpha = 0f

    // 4 world-space water ripples [wx, wz, spawnTime, strength] + 1 user-summoned meteor
    private val ripples = Array(4) { floatArrayOf(0f, -10f, -20f, 0f) }
    private var rippleIdx = 0
    private val userMeteor = floatArrayOf(0f, 0.30f, -20f, 1f)

    private val lanterns = mutableListOf(
        Lantern(0.28f, 0.44f, 0.020f, 0.3f, 0.90f),
        Lantern(0.72f, 0.36f, 0.017f, 2.1f, 0.72f),
        Lantern(0.52f, 0.24f, 0.014f, 4.0f, 0.58f),
    )

    private val motes = Array(20) { i ->
        Mote(((i * 37 + 13) % 100) / 100f, ((i * 53 + 19) % 100) / 100f, 1.4f + (i % 3) * 0.85f, i * 1.1f)
    }

    // 8 calm, translucent raindrops beading gently on the curved glass pane when Rain is active
    private val glassDrops = Array(8) { i ->
        GlassDrop(
            x = 0.14f + ((i * 29 + 7) % 72) / 100f,
            y = ((i * 41 + 11) % 90) / 100f,
            r = 3.2f + (i % 3) * 1.35f,
            speed = 0.022f + (i % 4) * 0.008f,
            phase = i * 1.7f,
        )
    }

    // Reusable Paints, Paths & Rim Shader Cache (zero per-frame allocations!)
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wallPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val archOuterPath = Path()
    private val archInnerPath = Path()
    private val archOuterRect = RectF()
    private val archInnerRect = RectF()
    private val srcRect = Rect()
    private val dstRectF = RectF()
    private val rimMatrix = Matrix()
    private var rimSweep: SweepGradient? = null
    private var rimCenterX = -1f
    private var rimCenterY = -1f

    var lastArchRect: RectF = RectF()
        private set

    fun setTiltTarget(tx: Float, ty: Float) {
        targetTiltX = tx.coerceIn(-1f, 1f)
        targetTiltY = ty.coerceIn(-1f, 1f)
    }

    fun isInsideArch(screenX: Float, screenY: Float): Boolean =
        archOuterRect.width() > 1f && archOuterRect.contains(screenX, screenY)

    fun summonMeteor(normX: Float = 0.5f, normY: Float = 0.26f) {
        userMeteor[0] = (normX - 0.5f) * 0.58f
        userMeteor[1] = (0.14f + (0.5f - normY) * 0.45f).coerceIn(0.12f, 0.42f)
        userMeteor[2] = timeSec
        userMeteor[3] = if (normX < 0.5f) 1f else -1f
    }

    fun releaseLantern(normX: Float = 0.5f, normY: Float = 0.62f, archW: Float = 600f, archH: Float = 760f) {
        lanterns.add(
            Lantern(
                x = normX.coerceIn(0.14f, 0.86f),
                y = normY.coerceIn(0.44f, 0.62f),
                vy = 0.024f + Random.nextFloat() * 0.014f,
                sway = Random.nextFloat() * 6.28f,
                scale = 0.82f + Random.nextFloat() * 0.22f,
            )
        )
        if (lanterns.size > 9) lanterns.removeAt(0)
        spawnLakeRipple(normX, max(0.58f, normY), archW, archH)
    }

    /** Returns 1 for sky tap (meteor), 2 for lake tap (lantern+ripple), 0 if outside arch. */
    fun handleScreenTap(screenX: Float, screenY: Float): Int {
        val r = lastArchRect
        if (r.width() <= 1f || r.height() <= 1f) return 0
        if (!r.contains(screenX, screenY)) return 0
        val nx = ((screenX - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((screenY - r.top) / r.height()).coerceIn(0f, 1f)
        return if (ny < 0.52f) {
            summonMeteor(nx, ny)
            1
        } else {
            releaseLantern(nx, ny, r.width(), r.height())
            2
        }
    }

    /** Gently ripples the lake under a moving finger while playing in the floating arch. Returns true when a new ripple spawns. */
    fun handleScreenDrag(screenX: Float, screenY: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastDragRippleMs < 135L) return false
        val r = lastArchRect
        if (r.width() <= 1f || r.height() <= 1f || !r.contains(screenX, screenY)) return false
        val nx = ((screenX - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((screenY - r.top) / r.height()).coerceIn(0f, 1f)
        if (ny >= 0.52f) {
            lastDragRippleMs = now
            spawnLakeRipple(nx, ny, r.width(), r.height())
            return true
        }
        return false
    }

    private fun spawnLakeRipple(normX: Float, normY: Float, archW: Float, archH: Float) {
        val aspect = archW / max(archH, 1f)
        val fovTan = 0.52f
        val (fwd, right, up) = computeCameraBasis()
        val sx = (normX * 2f - 1f) * aspect * fovTan
        val sy = ((1f - normY) * 2f - 1f) * fovTan
        var dx = fwd[0] + sx * right[0] + sy * up[0]
        var dy = fwd[1] + sx * right[1] + sy * up[1]
        var dz = fwd[2] + sx * right[2] + sy * up[2]
        val len = hypot(hypot(dx.toDouble(), dy.toDouble()), dz.toDouble()).toFloat().coerceAtLeast(1e-4f)
        dx /= len; dy /= len; dz /= len
        if (dy < -0.02f) {
            val dist = min(-3.3f / dy, 40f)
            ripples[rippleIdx] = floatArrayOf(dx * dist, camZ + dz * dist, timeSec, 1.0f)
            rippleIdx = (rippleIdx + 1) % ripples.size
        }
    }

    private fun ensureWorldLoaded(worldId: Int) {
        if (activeWorldId == worldId && activeBitmap != null) return
        val switching = activeWorldId != -1 && activeWorldId != worldId
        val resId = when (worldId) {
            HalcyonLogic.WORLD_MOMIJI -> R.drawable.sky_momiji
            HalcyonLogic.WORLD_EMBER -> R.drawable.sky_ember
            else -> R.drawable.sky_fuji
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeResource(context.resources, resId, opts) ?: return
        activeBitmap?.recycle()
        activeBitmap = bmp
        activeWorldId = worldId
        if (switching) worldFadeAlpha = 0.85f
        runtimeShader?.let { sh ->
            sh.setInputShader("uSkyTex", BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
            sh.setFloatUniform("uTexSize", bmp.width.toFloat(), bmp.height.toFloat())
        }
    }

    private fun ensureCachedWallpaper(worldId: Int, w: Int, h: Int, config: HalcyonConfig) {
        val bgKey = if (config.hasCustomBg) config.customBgVersion else -1L
        if (cachedWall != null && cachedWallWorld == worldId && cachedWallW == w &&
            cachedWallH == h && cachedCustomBgVersion == bgKey
        ) return
        cachedWall?.recycle()
        cachedWall = null

        // Option A: crisp center-cropped custom wallpaper photo chosen by the user from Gallery!
        val customFile = HalcyonStore.customBgFile(context)
        if (config.hasCustomBg && customFile.isFile) {
            val raw = BitmapFactory.decodeFile(customFile.absolutePath)
            if (raw != null) {
                val outW = min(w, 1080).coerceAtLeast(120)
                val outH = min(h, 2400).coerceAtLeast(120)
                val off = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val c = Canvas(off)
                val srcAspect = raw.width.toFloat() / raw.height.toFloat().coerceAtLeast(1f)
                val dstAspect = outW.toFloat() / outH.toFloat().coerceAtLeast(1f)
                if (srcAspect > dstAspect) {
                    val cropW = (raw.height * dstAspect).toInt().coerceIn(1, raw.width)
                    val x0 = (raw.width - cropW) / 2
                    srcRect.set(x0, 0, x0 + cropW, raw.height)
                } else {
                    val cropH = (raw.width / dstAspect).toInt().coerceIn(1, raw.height)
                    val y0 = (raw.height - cropH) / 2
                    srcRect.set(0, y0, raw.width, y0 + cropH)
                }
                dstRectF.set(0f, 0f, outW.toFloat(), outH.toFloat())
                c.drawBitmap(raw, srcRect, dstRectF, wallPaint)
                raw.recycle()
                cachedWall = off
                cachedWallWorld = worldId
                cachedWallW = w
                cachedWallH = h
                cachedCustomBgVersion = bgKey
                return
            }
        }

        // Default: tiny 1/6 scale pre-blurred editorial wash (~0.2 MB RAM & 0% per-frame blur CPU)
        val sw = max(72, w / 6)
        val sh = max(144, h / 6)
        val off = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val c = Canvas(off)
        val cols = HalcyonStore.worldBgColors(worldId)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, sh.toFloat(), cols, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), bgPaint)

        activeBitmap?.let { bmp ->
            val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 112 }
            srcRect.set((bmp.width * 0.22f).toInt(), 0, (bmp.width * 0.78f).toInt(), bmp.height)
            dstRectF.set(-10f, -10f, sw + 10f, sh + 10f)
            c.drawBitmap(bmp, srcRect, dstRectF, p)
        }

        val veilPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, sh.toFloat(),
                intArrayOf(Color.argb(92, 8, 10, 20), Color.argb(56, 8, 10, 20), Color.argb(148, 6, 8, 16)),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), veilPaint)

        cachedWall = off
        cachedWallWorld = worldId
        cachedWallW = w
        cachedWallH = h
        cachedCustomBgVersion = bgKey
    }

    private fun computeCameraBasis(): Triple<FloatArray, FloatArray, FloatArray> {
        val yaw = tiltX * 0.22f
        val pitch = 0.025f - tiltY * 0.11f
        val cy = cos(yaw); val sy = sin(yaw)
        val cp = cos(pitch); val sp = sin(pitch)
        val fwd = floatArrayOf(sy * cp, sp, -cy * cp)
        val rx = -fwd[2]; val rz = fwd[0]
        val rLen = hypot(rx.toDouble(), rz.toDouble()).toFloat().coerceAtLeast(1e-4f)
        val right = floatArrayOf(rx / rLen, 0f, rz / rLen)
        val up = floatArrayOf(
            right[1] * fwd[2] - right[2] * fwd[1],
            right[2] * fwd[0] - right[0] * fwd[2],
            right[0] * fwd[1] - right[1] * fwd[0],
        )
        return Triple(fwd, right, up)
    }

    fun render(
        canvas: Canvas,
        width: Int,
        height: Int,
        dtSec: Float,
        config: HalcyonConfig,
        xPageOffsetPx: Float = 0f,
        drawBackground: Boolean = true,
        zoomScale: Float = 1f,
        overrideArchRect: RectF? = null,
    ) {
        if (width <= 0 || height <= 0) return
        val dt = dtSec.coerceIn(0f, 0.05f)
        val hour = HalcyonLogic.currentHourOfDay()
        val worldId = HalcyonLogic.resolveWorld(config.worldMode, hour)
        val dayTint = HalcyonLogic.computeDayTint(hour)
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastMusicCheckMs >= 400L) {
            lastMusicCheckMs = nowMs
            musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        }
        val musicRgb = HalcyonLogic.musicGlowRgb(worldId)

        ensureWorldLoaded(worldId)
        if (drawBackground) {
            ensureCachedWallpaper(worldId, width, height, config)
        }

        // Advance motion state
        timeSec += dt
        camZ -= dt * (1.2f + beatPulse * 0.9f)
        tiltX += (targetTiltX - tiltX) * min(1f, dt * 7f)
        tiltY += (targetTiltY - tiltY) * min(1f, dt * 7f)
        if (worldFadeAlpha > 0f) {
            worldFadeAlpha = max(0f, worldFadeAlpha - dt * 2.6f)
        }

        val weatherActive = config.forceWeatherPreview || config.weatherKind != WeatherKind.CLEAR
        weatherMix += ((if (weatherActive) 1f else 0f) - weatherMix) * min(1f, dt * 3f)

        // Calm, organic dual-harmonic music glow swell (no repetitive auto-ripple spam)
        if (musicActive) {
            musicPhase += dt * 0.78f * (PI.toFloat() * 2f)
            val swell = 0.52f + 0.30f * sin(musicPhase) + 0.18f * sin(musicPhase * 1.618f)
            beatPulse += (swell.coerceIn(0f, 1f) - beatPulse) * min(1f, dt * 4.5f)
        } else {
            beatPulse *= max(0f, 1f - dt * 4f)
        }

        // 1. Draw cached wallpaper (user's chosen photo or soft Halcyon wash) unless floating popup mode
        if (drawBackground) {
            cachedWall?.let { wall ->
                val pad = if (config.hasCustomBg) width * 0.015f else width * 0.04f
                val txShift = if (config.hasCustomBg) tiltX * 6f else tiltX * 14f
                val tyShift = if (config.hasCustomBg) tiltY * 5f else tiltY * 12f
                dstRectF.set(-pad - txShift, -pad - tyShift, width + pad - txShift, height + pad - tyShift)
                canvas.drawBitmap(wall, null, dstRectF, wallPaint)
            }
        }

        // 2. Compute Museum Arch geometry (pixel-exact widget rect when in-place, or proportional gallery arch)
        val archW: Float
        val cx: Float
        val cy: Float
        if (overrideArchRect != null && overrideArchRect.width() > 40f && overrideArchRect.height() > 40f) {
            archOuterRect.set(overrideArchRect)
            archW = archOuterRect.width()
            cx = archOuterRect.centerX()
            cy = archOuterRect.centerY()
        } else {
            val zScale = zoomScale.coerceIn(0.86f, 1.08f)
            archW = width * config.archWidthFrac * zScale
            val archH = min(archW * 1.27f, height * (if (drawBackground) 0.56f else 0.72f) * zScale)
            cx = width * 0.5f + xPageOffsetPx
            cy = height * config.archCenterY
            archOuterRect.set(cx - archW * 0.5f, cy - archH * 0.5f, cx + archW * 0.5f, cy + archH * 0.5f)
        }
        val bezel = max(12f, archW * 0.026f)
        archInnerRect.set(
            archOuterRect.left + bezel,
            archOuterRect.top + bezel,
            archOuterRect.right - bezel,
            archOuterRect.bottom - bezel,
        )
        lastArchRect.set(archInnerRect)

        buildArchPath(archOuterPath, archOuterRect, bottomRadius = archW * 0.075f)
        buildArchPath(archInnerPath, archInnerRect, bottomRadius = archW * 0.056f)

        // 3. Sculpted Museum Arch Outer Shadow & Liquid-Glass Tilt-Reactive Bezel
        drawArchBezel(canvas, config.finish, cx, cy)

        // 4. Clipped Living Halcyon AGSL Shader + Lanterns & Weather inside the Arch aperture
        canvas.save()
        canvas.clipPath(archInnerPath)
        canvas.translate(archInnerRect.left, archInnerRect.top)
        val iw = archInnerRect.width()
        val ih = archInnerRect.height()

        val sh = runtimeShader
        if (sh != null && activeBitmap != null) {
            val (fwd, right, up) = computeCameraBasis()
            sh.setFloatUniform("uResolution", iw, ih)
            sh.setFloatUniform("uTime", timeSec)
            sh.setFloatUniform("uCameraPos", 0f, 3.3f, camZ)
            sh.setFloatUniform("uCameraRight", right[0], right[1], right[2])
            sh.setFloatUniform("uCameraUp", up[0], up[1], up[2])
            sh.setFloatUniform("uCameraForward", fwd[0], fwd[1], fwd[2])
            sh.setFloatUniform("uFovTan", 0.52f)
            sh.setFloatUniform("uWorld", worldId.toFloat())
            sh.setFloatUniform("uWeather", weatherMix)
            sh.setFloatUniform("uPulse", beatPulse)
            sh.setFloatUniform("uSongTint", musicRgb[0], musicRgb[1], musicRgb[2])
            sh.setFloatUniform("uDayTint", dayTint)
            sh.setFloatUniform("uRipple0", ripples[0][0], ripples[0][1], ripples[0][2], ripples[0][3])
            sh.setFloatUniform("uRipple1", ripples[1][0], ripples[1][1], ripples[1][2], ripples[1][3])
            sh.setFloatUniform("uRipple2", ripples[2][0], ripples[2][1], ripples[2][2], ripples[2][3])
            sh.setFloatUniform("uRipple3", ripples[3][0], ripples[3][1], ripples[3][2], ripples[3][3])
            sh.setFloatUniform("uUserMeteor", userMeteor[0], userMeteor[1], userMeteor[2], userMeteor[3])
            shaderPaint.shader = sh
            canvas.drawRect(0f, 0f, iw, ih, shaderPaint)
        } else {
            activeBitmap?.let { bmp ->
                dstRectF.set(0f, 0f, iw, ih)
                canvas.drawBitmap(bmp, null, dstRectF, wallPaint)
            }
        }

        drawForegroundLife(canvas, iw, ih, dt, worldId, config.weatherKind)
        drawGlassSheenAndNiche(canvas, iw, ih)

        // Smooth silk dissolve veil on world switch
        if (worldFadeAlpha > 0.01f) {
            fgPaint.shader = null
            fgPaint.color = Color.argb((worldFadeAlpha * 165f).toInt().coerceIn(0, 180), 12, 14, 24)
            canvas.drawRect(0f, 0f, iw, ih, fgPaint)
        }
        canvas.restore()

        // Tilt-driven inner optical Fresnel rim (Liquid-Glass specular curve)
        ensureRimShader(cx, cy)
        rimMatrix.setRotate(-52f + tiltX * 54f - tiltY * 26f, cx, cy)
        rimSweep?.setLocalMatrix(rimMatrix)
        strokePaint.shader = rimSweep
        strokePaint.strokeWidth = max(2.2f, archW * 0.0044f)
        strokePaint.color = Color.WHITE
        canvas.drawPath(archInnerPath, strokePaint)
        strokePaint.shader = null
    }

    private fun ensureRimShader(cx: Float, cy: Float) {
        if (rimSweep != null && kotlin.math.abs(cx - rimCenterX) < 1f && kotlin.math.abs(cy - rimCenterY) < 1f) return
        rimCenterX = cx
        rimCenterY = cy
        rimSweep = SweepGradient(
            cx,
            cy,
            intArrayOf(
                Color.argb(195, 255, 252, 245),
                Color.argb(65, 255, 250, 242),
                Color.argb(22, 220, 230, 255),
                Color.argb(115, 255, 248, 236),
                Color.argb(30, 220, 230, 255),
                Color.argb(195, 255, 252, 245),
            ),
            floatArrayOf(0f, 0.16f, 0.38f, 0.56f, 0.78f, 1f),
        )
    }

    private fun buildArchPath(out: Path, r: RectF, bottomRadius: Float) {
        out.reset()
        val topRx = min(r.width() * 0.50f, r.height() * 0.58f)
        val topRy = min(r.height() * 0.52f, topRx * 0.96f)
        val radii = floatArrayOf(topRx, topRy, topRx, topRy, bottomRadius, bottomRadius, bottomRadius, bottomRadius)
        out.addRoundRect(r, radii, Path.Direction.CW)
    }

    private fun drawArchBezel(canvas: Canvas, finish: ArchFinish, cx: Float, cy: Float) {
        // Soft outer drop shadow
        bezelPaint.shader = null
        bezelPaint.color = Color.argb(128, 4, 6, 14)
        bezelPaint.maskFilter = BlurMaskFilter(28f, BlurMaskFilter.Blur.NORMAL)
        canvas.save()
        canvas.translate(-tiltX * 8f, 16f - tiltY * 6f)
        canvas.drawPath(archOuterPath, bezelPaint)
        canvas.restore()
        bezelPaint.maskFilter = null

        // Sculpted bezel material
        bezelPaint.shader = if (finish == ArchFinish.TRAVERTINE) {
            LinearGradient(
                archOuterRect.left, archOuterRect.top, archOuterRect.right, archOuterRect.bottom,
                intArrayOf(Color.rgb(252, 248, 240), Color.rgb(235, 225, 210), Color.rgb(202, 188, 170)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            LinearGradient(
                archOuterRect.left, archOuterRect.top, archOuterRect.right, archOuterRect.bottom,
                intArrayOf(Color.argb(175, 92, 98, 122), Color.argb(218, 24, 27, 40), Color.argb(240, 10, 12, 20)),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(archOuterPath, bezelPaint)

        // Tilt-driven Liquid Glass outer rim specular shimmer
        ensureRimShader(cx, cy)
        rimMatrix.setRotate(-38f + tiltX * 48f - tiltY * 22f, cx, cy)
        rimSweep?.setLocalMatrix(rimMatrix)
        strokePaint.shader = rimSweep
        strokePaint.strokeWidth = if (finish == ArchFinish.TRAVERTINE) 2.6f else 2.4f
        strokePaint.color = Color.WHITE
        canvas.drawPath(archOuterPath, strokePaint)
        strokePaint.shader = null
    }

    private fun drawForegroundLife(canvas: Canvas, w: Float, h: Float, dt: Float, worldId: Int, weatherKind: WeatherKind) {
        val px = tiltX * 18f

        // 1. Rising Wish Lanterns + soft mirror reflections on the lake
        val it = lanterns.listIterator()
        while (it.hasNext()) {
            val l = it.next()
            l.y -= l.vy * (1f + beatPulse * 0.42f) * dt
            if (l.y < -0.06f) {
                if (lanterns.size <= 3) {
                    l.y = 0.54f
                    l.x = 0.2f + Random.nextFloat() * 0.6f
                } else {
                    it.remove()
                    continue
                }
            }
            val lx = l.x * w + sin(timeSec * 0.9f + l.sway) * (w * 0.028f) + px * 0.5f
            val ly = l.y * h
            val fade = min(1f, l.y * 5f) * min(1f, (0.62f - l.y) * 8f)
            if (fade <= 0.02f) continue

            val rad = (w * 0.052f + beatPulse * w * 0.016f) * l.scale
            val glowColor = if (worldId == HalcyonLogic.WORLD_EMBER) {
                Color.argb((210 * fade).toInt(), 130, 242, 245)
            } else {
                Color.argb((215 * fade).toInt(), 255, 208, 130)
            }
            fgPaint.shader = RadialGradient(lx, ly, rad, glowColor, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawCircle(lx, ly, rad, fgPaint)

            fgPaint.shader = null
            fgPaint.color = if (worldId == HalcyonLogic.WORLD_EMBER) Color.argb((230 * fade).toInt(), 220, 255, 255)
            else Color.argb((235 * fade).toInt(), 255, 244, 202)
            val cw = w * 0.008f * l.scale
            val ch = w * 0.012f * l.scale
            dstRectF.set(lx - cw, ly - ch, lx + cw, ly + ch)
            canvas.drawRoundRect(dstRectF, cw * 0.6f, cw * 0.6f, fgPaint)

            // Lake mirror reflection below horizon
            val horizonY = h * (0.525f - tiltY * 0.10f)
            if (ly < horizonY) {
                val ry = horizonY + (horizonY - ly) * 0.78f
                if (ry < h) {
                    val reflColor = if (worldId == HalcyonLogic.WORLD_EMBER) {
                        Color.argb((84 * fade).toInt(), 130, 242, 245)
                    } else {
                        Color.argb((88 * fade).toInt(), 255, 208, 130)
                    }
                    val rx = lx + sin(timeSec * 3f + l.sway) * 3f
                    fgPaint.shader = RadialGradient(rx, ry, rad * 0.9f, reflColor, Color.TRANSPARENT, Shader.TileMode.CLAMP)
                    canvas.save()
                    canvas.scale(1f, 0.36f, rx, ry)
                    canvas.drawCircle(rx, ry, rad * 0.9f, fgPaint)
                    canvas.restore()
                }
            }
        }

        // 2. World Motes & Real Weather Particles (Rain + Glass Beads / Snow / Sakura / Fireflies)
        fgPaint.shader = null
        val rainMode = (weatherKind == WeatherKind.RAIN || (worldId == HalcyonLogic.WORLD_MOMIJI && weatherMix > 0.1f)) && weatherMix > 0.05f
        val snowMode = (weatherKind == WeatherKind.SNOW || (worldId == HalcyonLogic.WORLD_FUJI && weatherMix > 0.1f)) && weatherMix > 0.05f

        for (m in motes) {
            if (rainMode) {
                m.y += (0.52f + m.r * 0.06f) * dt
                m.x -= 0.07f * dt
                if (m.y > 1.05f) { m.y = -0.05f; m.x = Random.nextFloat() * 1.15f }
                fgPaint.color = Color.argb((54 * weatherMix).toInt(), 238, 240, 250)
                fgPaint.strokeWidth = max(1.3f, w * 0.0026f)
                val mx = m.x * w; val my = m.y * h
                canvas.drawLine(mx, my, mx - w * 0.009f, my + h * 0.036f, fgPaint)
            } else if (worldId == HalcyonLogic.WORLD_FUJI || snowMode) {
                m.y += (if (snowMode) 0.074f else 0.040f) * (1f + beatPulse * 0.28f) * dt
                m.x += (sin(timeSec * 1.1f + m.rot) * 0.042f + 0.015f) * dt
                if (m.y > 1.04f) { m.y = -0.04f; m.x = Random.nextFloat() }
                if (m.x > 1.04f) m.x = -0.04f
                val mx = m.x * w + px * 0.5f; val my = m.y * h
                val pr = m.r * (w * 0.0040f)
                if (snowMode && m.r > 2.0f) {
                    fgPaint.color = Color.argb((190 * weatherMix).toInt(), 244, 250, 255)
                    canvas.drawCircle(mx, my, pr * 0.85f, fgPaint)
                } else {
                    fgPaint.color = Color.argb(192, 255, 214, 226)
                    canvas.save()
                    canvas.translate(mx, my)
                    canvas.rotate(((m.rot + timeSec * 0.8f) * 57.3f))
                    dstRectF.set(-pr * 1.3f, -pr * 0.62f, pr * 1.3f, pr * 0.62f)
                    canvas.drawOval(dstRectF, fgPaint)
                    canvas.restore()
                }
            } else {
                m.y -= (0.024f + m.r * 0.007f) * (1f + beatPulse * 0.35f) * dt
                m.x += sin(timeSec * 0.9f + m.rot) * 0.028f * dt
                if (m.y < -0.04f) { m.y = 1.04f; m.x = Random.nextFloat() }
                val alpha = ((0.28f + 0.40f * (0.5f + 0.5f * sin(timeSec * 2.0f + m.rot))) * (0.74f + beatPulse * 0.26f)).coerceIn(0f, 0.88f)
                fgPaint.color = if (worldId == HalcyonLogic.WORLD_EMBER) {
                    Color.argb((alpha * 255).toInt(), 148, 246, 250)
                } else {
                    Color.argb((alpha * 255).toInt(), 255, 198, 134)
                }
                canvas.drawCircle(m.x * w + px * 0.5f, m.y * h, m.r * (w * 0.0034f), fgPaint)
            }
        }

        // 3. Calm translucent raindrops beading gently on the glass pane during Rain
        if (rainMode && weatherMix > 0.12f) {
            drawGlassDroplets(canvas, w, h, dt)
        }
    }

    private fun drawGlassDroplets(canvas: Canvas, w: Float, h: Float, dt: Float) {
        val scale = (w / 620f).coerceIn(0.6f, 1.5f)
        for (d in glassDrops) {
            // Subtle slip-stick surface-tension glide down the glass
            val slip = 0.35f + 0.65f * max(0f, sin(timeSec * 0.85f + d.phase))
            d.y += d.speed * slip * dt
            if (d.y > 0.94f) {
                d.y = 0.08f + Random.nextFloat() * 0.14f
                d.x = 0.14f + Random.nextFloat() * 0.72f
            }
            val fade = min(1f, (d.y - 0.06f) * 8f).coerceAtLeast(0f) * min(1f, (0.96f - d.y) * 8f).coerceAtLeast(0f) * weatherMix
            if (fade <= 0.03f) continue
            val dx = d.x * w + tiltX * 4f
            val dy = d.y * h
            val rx = d.r * scale
            val ry = rx * 1.32f

            // Soft dark meniscus shadow underneath droplet
            fgPaint.shader = null
            fgPaint.color = Color.argb((46 * fade).toInt(), 6, 10, 22)
            dstRectF.set(dx - rx, dy - ry + rx * 0.32f, dx + rx, dy + ry + rx * 0.32f)
            canvas.drawOval(dstRectF, fgPaint)

            // Translucent glass-lens body
            fgPaint.color = Color.argb((44 * fade).toInt(), 225, 236, 255)
            dstRectF.set(dx - rx, dy - ry, dx + rx, dy + ry)
            canvas.drawOval(dstRectF, fgPaint)

            // Lower refracted caustic crescent + upper pinpoint specular highlight
            fgPaint.color = Color.argb((112 * fade).toInt(), 255, 252, 248)
            canvas.drawCircle(dx - rx * 0.28f, dy - ry * 0.34f, max(1.1f, rx * 0.28f), fgPaint)
            fgPaint.color = Color.argb((74 * fade).toInt(), 215, 240, 255)
            dstRectF.set(dx - rx * 0.55f, dy + ry * 0.25f, dx + rx * 0.55f, dy + ry * 0.75f)
            canvas.drawOval(dstRectF, fgPaint)
        }
    }

    private fun drawGlassSheenAndNiche(canvas: Canvas, w: Float, h: Float) {
        // Subtle tilted specular glass sheen across upper-left curve
        val ox = tiltX * w * 0.20f
        val oy = tiltY * h * 0.08f
        fgPaint.shader = LinearGradient(
            ox, oy, w * 0.72f + ox, h * 0.58f + oy,
            intArrayOf(Color.argb(62, 255, 252, 244), Color.argb(12, 255, 252, 244), Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 0.70f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, fgPaint)
        fgPaint.shader = null
    }

    fun release() {
        activeBitmap?.recycle()
        activeBitmap = null
        cachedWall?.recycle()
        cachedWall = null
    }
}
