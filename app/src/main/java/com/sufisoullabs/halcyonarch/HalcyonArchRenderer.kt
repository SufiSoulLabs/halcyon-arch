package com.sufisoullabs.halcyonarch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.media.AudioManager
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Shared Museum Arch + Halcyon AGSL RuntimeShader renderer used by both HalcyonWallpaperService
 * and MainActivity's live setup preview.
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

    // 4 world-space water ripples [wx, wz, spawnTime, strength] + 1 user-summoned meteor
    private val ripples = Array(4) { floatArrayOf(0f, -10f, -20f, 0f) }
    private var rippleIdx = 0
    private val userMeteor = floatArrayOf(0f, 0.30f, -20f, 1f)

    private val lanterns = mutableListOf(
        Lantern(0.28f, 0.44f, 0.020f, 0.3f, 0.90f),
        Lantern(0.72f, 0.36f, 0.017f, 2.1f, 0.72f),
        Lantern(0.52f, 0.24f, 0.014f, 4.0f, 0.58f),
    )

    private val motes = Array(24) { i ->
        Mote(((i * 37 + 13) % 100) / 100f, ((i * 53 + 19) % 100) / 100f, 1.4f + (i % 3) * 0.85f, i * 1.1f)
    }

    // Reusable Paints & Paths (zero per-frame allocations!)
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

    fun handleScreenTap(screenX: Float, screenY: Float): Boolean {
        val r = lastArchRect
        if (r.width() <= 1f || r.height() <= 1f) return false
        if (!r.contains(screenX, screenY)) return false
        val nx = ((screenX - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((screenY - r.top) / r.height()).coerceIn(0f, 1f)
        if (ny < 0.52f) summonMeteor(nx, ny) else releaseLantern(nx, ny, r.width(), r.height())
        return true
    }

    /** Gently ripples the lake under a moving finger while playing in the floating arch. */
    fun handleScreenDrag(screenX: Float, screenY: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - lastDragRippleMs < 135L) return
        val r = lastArchRect
        if (r.width() <= 1f || r.height() <= 1f || !r.contains(screenX, screenY)) return
        val nx = ((screenX - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((screenY - r.top) / r.height()).coerceIn(0f, 1f)
        if (ny >= 0.52f) {
            lastDragRippleMs = now
            spawnLakeRipple(nx, ny, r.width(), r.height())
        }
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
        camZ -= dt * (1.2f + beatPulse * 1.4f)
        tiltX += (targetTiltX - tiltX) * min(1f, dt * 7f)
        tiltY += (targetTiltY - tiltY) * min(1f, dt * 7f)

        val weatherActive = config.forceWeatherPreview || config.weatherKind != WeatherKind.CLEAR
        weatherMix += ((if (weatherActive) 1f else 0f) - weatherMix) * min(1f, dt * 3f)

        if (musicActive) {
            musicPhase += dt * 1.45f * (PI.toFloat() * 2f)
            beatPulse = (0.5f + 0.5f * sin(musicPhase)).pow(4)
            if (beatPulse > 0.96f && dt > 0f && lastArchRect.width() > 1f) {
                spawnLakeRipple(0.5f, 0.72f, lastArchRect.width(), lastArchRect.height())
            }
        } else {
            beatPulse *= max(0f, 1f - dt * 5f)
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

        // 2. Compute Museum Arch geometry (proportional ~1:1.27 cathedral gallery arch)
        val archW = width * config.archWidthFrac
        val archH = min(archW * 1.27f, height * (if (drawBackground) 0.56f else 0.72f))
        val cx = width * 0.5f + xPageOffsetPx
        val cy = height * config.archCenterY
        archOuterRect.set(cx - archW * 0.5f, cy - archH * 0.5f, cx + archW * 0.5f, cy + archH * 0.5f)
        val bezel = max(14f, archW * 0.034f)
        archInnerRect.set(
            archOuterRect.left + bezel,
            archOuterRect.top + bezel,
            archOuterRect.right - bezel,
            archOuterRect.bottom - bezel,
        )
        lastArchRect.set(archInnerRect)

        buildArchPath(archOuterPath, archOuterRect, bottomRadius = archW * 0.10f)
        buildArchPath(archInnerPath, archInnerRect, bottomRadius = archW * 0.068f)

        // 3. Sculpted Museum Arch Outer Shadow & Bezel
        drawArchBezel(canvas, config.finish)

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
        canvas.restore()

        // Crisp inner optical Fresnel rim line (LiquidDock-inspired)
        strokePaint.shader = null
        strokePaint.strokeWidth = max(2f, archW * 0.004f)
        strokePaint.color = Color.argb(88, 255, 250, 242)
        canvas.drawPath(archInnerPath, strokePaint)
    }

    private fun buildArchPath(out: Path, r: RectF, bottomRadius: Float) {
        out.reset()
        val topR = r.width() * 0.5f
        val radii = floatArrayOf(topR, topR, topR, topR, bottomRadius, bottomRadius, bottomRadius, bottomRadius)
        out.addRoundRect(r, radii, Path.Direction.CW)
    }

    private fun drawArchBezel(canvas: Canvas, finish: ArchFinish) {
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
                intArrayOf(Color.argb(165, 86, 92, 114), Color.argb(215, 24, 27, 40), Color.argb(238, 10, 12, 20)),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(archOuterPath, bezelPaint)

        // Outer hairline highlight
        strokePaint.shader = null
        strokePaint.strokeWidth = 2.2f
        strokePaint.color = if (finish == ArchFinish.TRAVERTINE) Color.argb(190, 255, 255, 255) else Color.argb(96, 255, 255, 255)
        canvas.drawPath(archOuterPath, strokePaint)
    }

    private fun drawForegroundLife(canvas: Canvas, w: Float, h: Float, dt: Float, worldId: Int, weatherKind: WeatherKind) {
        val px = tiltX * 18f

        // 1. Rising Wish Lanterns + soft mirror reflections on the lake
        val it = lanterns.listIterator()
        while (it.hasNext()) {
            val l = it.next()
            l.y -= l.vy * (1f + beatPulse * 0.55f) * dt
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

            val rad = (w * 0.052f + beatPulse * w * 0.018f) * l.scale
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

        // 2. World Motes & Real Weather Particles (Rain / Twilight Snow / Sakura Petals / Bioluminescent Sparks)
        fgPaint.shader = null
        val rainMode = (weatherKind == WeatherKind.RAIN || (worldId == HalcyonLogic.WORLD_MOMIJI && weatherMix > 0.1f)) && weatherMix > 0.05f
        val snowMode = (weatherKind == WeatherKind.SNOW || (worldId == HalcyonLogic.WORLD_FUJI && weatherMix > 0.1f)) && weatherMix > 0.05f

        for (m in motes) {
            if (rainMode) {
                m.y += (0.58f + m.r * 0.07f) * dt
                m.x -= 0.08f * dt
                if (m.y > 1.05f) { m.y = -0.05f; m.x = Random.nextFloat() * 1.15f }
                fgPaint.color = Color.argb((74 * weatherMix).toInt(), 240, 238, 248)
                fgPaint.strokeWidth = max(1.6f, w * 0.0032f)
                val mx = m.x * w; val my = m.y * h
                canvas.drawLine(mx, my, mx - w * 0.01f, my + h * 0.042f, fgPaint)
            } else if (worldId == HalcyonLogic.WORLD_FUJI || snowMode) {
                m.y += (if (snowMode) 0.078f else 0.042f) * (1f + beatPulse * 0.35f) * dt
                m.x += (sin(timeSec * 1.1f + m.rot) * 0.045f + 0.016f) * dt
                if (m.y > 1.04f) { m.y = -0.04f; m.x = Random.nextFloat() }
                if (m.x > 1.04f) m.x = -0.04f
                val mx = m.x * w + px * 0.5f; val my = m.y * h
                val pr = m.r * (w * 0.0042f)
                if (snowMode && m.r > 2.0f) {
                    fgPaint.color = Color.argb((195 * weatherMix).toInt(), 244, 250, 255)
                    canvas.drawCircle(mx, my, pr * 0.85f, fgPaint)
                } else {
                    fgPaint.color = Color.argb(198, 255, 214, 226)
                    canvas.save()
                    canvas.translate(mx, my)
                    canvas.rotate(((m.rot + timeSec * 0.8f) * 57.3f))
                    dstRectF.set(-pr * 1.3f, -pr * 0.62f, pr * 1.3f, pr * 0.62f)
                    canvas.drawOval(dstRectF, fgPaint)
                    canvas.restore()
                }
            } else {
                m.y -= (0.025f + m.r * 0.008f) * (1f + beatPulse * 0.45f) * dt
                m.x += sin(timeSec * 0.9f + m.rot) * 0.03f * dt
                if (m.y < -0.04f) { m.y = 1.04f; m.x = Random.nextFloat() }
                val alpha = ((0.30f + 0.42f * (0.5f + 0.5f * sin(timeSec * 2.1f + m.rot))) * (0.7f + beatPulse * 0.3f)).coerceIn(0f, 0.92f)
                fgPaint.color = if (worldId == HalcyonLogic.WORLD_EMBER) {
                    Color.argb((alpha * 255).toInt(), 148, 246, 250)
                } else {
                    Color.argb((alpha * 255).toInt(), 255, 198, 134)
                }
                canvas.drawCircle(m.x * w + px * 0.5f, m.y * h, m.r * (w * 0.0036f), fgPaint)
            }
        }
    }

    private fun drawGlassSheenAndNiche(canvas: Canvas, w: Float, h: Float) {
        // Subtle tilted specular glass sheen across upper-left curve
        val ox = tiltX * w * 0.18f
        fgPaint.shader = LinearGradient(
            ox, 0f, w * 0.72f + ox, h * 0.58f,
            intArrayOf(Color.argb(58, 255, 252, 244), Color.argb(10, 255, 252, 244), Color.TRANSPARENT),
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
