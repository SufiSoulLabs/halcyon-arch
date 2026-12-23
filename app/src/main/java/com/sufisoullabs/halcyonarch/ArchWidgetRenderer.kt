package com.sufisoullabs.halcyonarch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class WidgetBurst { NONE, METEOR, RIPPLE }

data class BakedLoop(
    val version: Long,
    val signature: String,
    val frameCount: Int,
)

/**
 * Generates a calm, meditative 28-frame (3.64s) sculpted Museum Arch WebP loop on disk for
 * the standalone home-screen widget's ViewFlipper.
 *
 * Adapts to the exact width & height of the launcher widget slot so the arch fills the full
 * breadth edge-to-edge while keeping total launcher RAM bounded (~19 MB max).
 */
object ArchWidgetRenderer {
    const val FRAME_COUNT = 28
    const val FRAME_INTERVAL_MS = 130
    private const val MAX_FRAME_PIXELS = 178_000f

    private val renderLock = Any()

    @Volatile
    private var lastBaked: BakedLoop? = null

    /**
     * Computes a crisp pixel canvas matching the launcher slot aspect ratio, snapped to 16px
     * steps so ColorOS / OxygenOS 16 sub-dp size jitter never triggers redundant redraws.
     */
    fun computeCanvasSize(wDp: Int, hDp: Int): Pair<Int, Int> {
        val safeW = wDp.coerceAtLeast(120).toFloat()
        val safeH = hDp.coerceAtLeast(120).toFloat()
        val aspect = (safeW / safeH).coerceIn(0.68f, 1.65f)
        val rawH = sqrt(MAX_FRAME_PIXELS / aspect).roundToInt().coerceIn(288, 480)
        val rawW = (rawH * aspect).roundToInt().coerceIn(304, 528)
        val snappedW = ((rawW + 8) / 16) * 16
        val snappedH = ((rawH + 8) / 16) * 16
        return snappedW to snappedH
    }

    fun buildSignature(
        worldId: Int,
        finish: ArchFinish,
        weatherKind: WeatherKind,
        weatherPreview: Boolean,
        dayTint: Float,
        burst: WidgetBurst,
        w: Int = 464,
        h: Int = 384,
    ): String {
        val tintBucket = (dayTint * 4f).toInt()
        return "$worldId:${finish.name}:${weatherKind.name}:$weatherPreview:$tintBucket:${burst.name}:${w}x$h"
    }

    fun bakeIfNeeded(
        context: Context,
        config: HalcyonConfig,
        wDp: Int = 340,
        hDp: Int = 280,
        burst: WidgetBurst = WidgetBurst.NONE,
        force: Boolean = false,
    ): BakedLoop {
        val hour = HalcyonLogic.currentHourOfDay()
        val worldId = HalcyonLogic.resolveWorld(config.worldMode, hour)
        val dayTint = HalcyonLogic.computeDayTint(hour)
        val (cw, ch) = computeCanvasSize(wDp, hDp)
        val sig = buildSignature(worldId, config.finish, config.weatherKind, config.forceWeatherPreview, dayTint, burst, cw, ch)

        synchronized(renderLock) {
            val cached = lastBaked
            if (!force && cached != null && cached.signature == sig &&
                FrameProvider.frameFile(context, cached.version, FRAME_COUNT - 1).isFile
            ) {
                return cached
            }

            val version = System.currentTimeMillis()
            val dir = FrameProvider.versionDir(context, version)
            dir.mkdirs()

            renderLoopToDisk(context, dir, cw, ch, worldId, config.finish, config.weatherKind, config.forceWeatherPreview, dayTint, burst)
            pruneOldVersions(context, keepLatest = 2)

            val result = BakedLoop(version, sig, FRAME_COUNT)
            lastBaked = result
            return result
        }
    }

    private fun renderLoopToDisk(
        context: Context,
        dir: java.io.File,
        cw: Int,
        ch: Int,
        worldId: Int,
        finish: ArchFinish,
        weatherKind: WeatherKind,
        forceWeatherPreview: Boolean,
        dayTint: Float,
        burst: WidgetBurst,
    ) {
        val resId = when (worldId) {
            HalcyonLogic.WORLD_MOMIJI -> R.drawable.sky_momiji
            HalcyonLogic.WORLD_EMBER -> R.drawable.sky_ember
            else -> R.drawable.sky_fuji
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val rawPlate = BitmapFactory.decodeResource(context.resources, resId, opts) ?: return

        val pad = 6f
        val outerRect = RectF(pad, pad, cw - pad, ch - pad)
        val archW = outerRect.width()
        val archH = outerRect.height()
        val bezel = 10f
        val innerRect = RectF(outerRect.left + bezel, outerRect.top + bezel, outerRect.right - bezel, outerRect.bottom - bezel)
        val iw = innerRect.width().toInt()
        val ih = innerRect.height().toInt()
        val skyH = (ih * 0.53f).toInt()
        val lakeH = ih - skyH

        val outerPath = buildArchPath(outerRect, archW * 0.075f)
        val innerPath = buildArchPath(innerRect, archW * 0.056f)

        val skyBmp = Bitmap.createBitmap(iw, skyH, Bitmap.Config.ARGB_8888)
        run {
            val c = Canvas(skyBmp)
            val tintPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(solarColorMatrix(dayTint))
            }
            // Match crop aspect to the broad arch sky so the 1376x768 panorama never stretches
            val targetSkyAspect = iw.toFloat() / skyH.toFloat().coerceAtLeast(1f)
            val cropW = min(rawPlate.width, (rawPlate.height * targetSkyAspect).roundToInt()).coerceAtLeast(1)
            val xStart = (rawPlate.width - cropW) / 2
            val src = Rect(xStart, 0, xStart + cropW, rawPlate.height)
            c.drawBitmap(rawPlate, src, Rect(0, 0, iw, skyH), tintPaint)
        }
        rawPlate.recycle()

        val lakeFlipped = Bitmap.createBitmap(iw, lakeH, Bitmap.Config.ARGB_8888)
        run {
            val c = Canvas(lakeFlipped)
            val m = Matrix().apply {
                postScale(1f, -lakeH.toFloat() / skyH.toFloat())
                postTranslate(0f, lakeH.toFloat())
            }
            c.drawBitmap(skyBmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
        }

        val frameBase = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        run {
            val c = Canvas(frameBase)
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(128, 4, 6, 14)
                maskFilter = BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL)
            }
            c.save()
            c.translate(0f, 3f)
            c.drawPath(outerPath, shadowPaint)
            c.restore()

            val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = if (finish == ArchFinish.TRAVERTINE) {
                    LinearGradient(
                        outerRect.left, outerRect.top, outerRect.right, outerRect.bottom,
                        intArrayOf(Color.rgb(252, 248, 240), Color.rgb(235, 225, 210), Color.rgb(202, 188, 170)),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                } else {
                    LinearGradient(
                        outerRect.left, outerRect.top, outerRect.right, outerRect.bottom,
                        intArrayOf(Color.argb(185, 86, 92, 114), Color.argb(225, 24, 27, 40), Color.argb(242, 10, 12, 20)),
                        floatArrayOf(0f, 0.44f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
            }
            c.drawPath(outerPath, bezelPaint)

            val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.8f
                color = if (finish == ArchFinish.TRAVERTINE) Color.argb(200, 255, 255, 255) else Color.argb(105, 255, 255, 255)
            }
            c.drawPath(outerPath, edgePaint)
        }

        val frameBmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frameBmp)
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val stripSrc = Rect()
        val stripDst = Rect()
        val oval = RectF()

        val weatherActive = forceWeatherPreview || weatherKind != WeatherKind.CLEAR
        val rainMode = weatherActive && (weatherKind == WeatherKind.RAIN || (weatherKind == WeatherKind.CLEAR && worldId == HalcyonLogic.WORLD_MOMIJI))
        val snowMode = weatherActive && (weatherKind == WeatherKind.SNOW || (weatherKind == WeatherKind.CLEAR && worldId == HalcyonLogic.WORLD_FUJI))

        val stripCount = 48
        val twoPi = (PI * 2.0).toFloat()

        try {
            for (k in 0 until FRAME_COUNT) {
                val u = k.toFloat() / FRAME_COUNT.toFloat()
                val phase = u * twoPi
                val breath = 0.5f + 0.5f * sin(phase)

                frameBmp.eraseColor(Color.TRANSPARENT)
                canvas.drawBitmap(frameBase, 0f, 0f, null)

                canvas.save()
                canvas.clipPath(innerPath)
                canvas.translate(innerRect.left, innerRect.top)

                // 1. Crisp painted Halcyon sky + whisper-quiet breathing horizon warmth
                canvas.drawBitmap(skyBmp, 0f, 0f, bmpPaint)
                val horizonCol = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.argb((12 + breath * 14).toInt(), 255, 188, 118)
                    HalcyonLogic.WORLD_EMBER -> Color.argb((12 + breath * 14).toInt(), 76, 224, 232)
                    else -> Color.argb((10 + breath * 14).toInt(), 255, 214, 228)
                }
                fxPaint.shader = LinearGradient(
                    0f, skyH - 28f, 0f, skyH + 24f,
                    intArrayOf(Color.TRANSPARENT, horizonCol, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, skyH - 28f, iw.toFloat(), skyH + 24f, fxPaint)
                fxPaint.shader = null

                // 2. Calm, glassy mirror-lake reflection with ultra-gentle single-wave drift
                val lakeBgCol = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.rgb(22, 18, 36)
                    HalcyonLogic.WORLD_EMBER -> Color.rgb(6, 22, 34)
                    else -> Color.rgb(20, 28, 56)
                }
                fxPaint.color = lakeBgCol
                canvas.drawRect(0f, skyH.toFloat(), iw.toFloat(), ih.toFloat(), fxPaint)

                val waveMult = if (burst == WidgetBurst.RIPPLE) 1.6f else 1.0f
                for (s in 0 until stripCount) {
                    val y0 = (s * lakeH) / stripCount
                    val y1 = ((s + 1) * lakeH) / stripCount
                    val depth = s.toFloat() / stripCount.toFloat()
                    val dx = (sin(phase + depth * 11f) * (0.45f + depth * 1.45f) * waveMult).toInt()
                    stripSrc.set(0, y0, iw, y1)
                    stripDst.set(dx - 3, skyH + y0, iw + dx + 3, skyH + y1)
                    canvas.drawBitmap(lakeFlipped, stripSrc, stripDst, bmpPaint)
                }

                // Subtle Fresnel depth shading so widget water matches the 60fps AGSL lake closely
                val lakeDeep = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.argb(122, 16, 14, 30)
                    HalcyonLogic.WORLD_EMBER -> Color.argb(132, 4, 18, 30)
                    else -> Color.argb(112, 16, 24, 52)
                }
                val lakeMist = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.argb(56, 218, 128, 100)
                    HalcyonLogic.WORLD_EMBER -> Color.argb(46, 32, 92, 114)
                    else -> Color.argb(48, 86, 98, 140)
                }
                fxPaint.shader = LinearGradient(
                    0f, skyH.toFloat(), 0f, ih.toFloat(),
                    intArrayOf(lakeMist, Color.TRANSPARENT, lakeDeep),
                    floatArrayOf(0f, 0.24f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, skyH.toFloat(), iw.toFloat(), ih.toFloat(), fxPaint)
                fxPaint.shader = null

                // 3. Concentric water ripples ONLY on Rain or explicit Lake Tap (zero clutter at rest!)
                val glintRgb = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Triple(255, 220, 162)
                    HalcyonLogic.WORLD_EMBER -> Triple(148, 244, 250)
                    else -> Triple(244, 230, 242)
                }
                if (rainMode || burst == WidgetBurst.RIPPLE) {
                    val rippleCount = if (burst == WidgetBurst.RIPPLE) 2 else 2
                    strokePaint.strokeWidth = 1.25f
                    for (r in 0 until rippleCount) {
                        val rp = (u + r * 0.5f) % 1f
                        val rx = iw * (if (r == 0) 0.50f else 0.34f)
                        val ry = skyH + lakeH * (if (r == 0) 0.42f else 0.62f)
                        val radX = 6f + rp * (if (burst == WidgetBurst.RIPPLE) 56f else 36f)
                        val radY = radX * 0.26f
                        val alpha = ((1f - rp) * sin(rp * PI.toFloat()) * (if (burst == WidgetBurst.RIPPLE) 135f else 88f)).toInt()
                        strokePaint.color = Color.argb(alpha.coerceIn(0, 160), glintRgb.first, glintRgb.second, glintRgb.third)
                        oval.set(rx - radX, ry - radY, rx + radX, ry + radY)
                        canvas.drawOval(oval, strokePaint)
                    }
                }

                // 4. Two small, distant, softly drifting Wish Lanterns + faint mirror reflection
                val lanternRgb = if (worldId == HalcyonLogic.WORLD_EMBER) Triple(130, 242, 246) else Triple(255, 210, 136)
                val coreRgb = if (worldId == HalcyonLogic.WORLD_EMBER) Triple(224, 255, 255) else Triple(255, 248, 218)
                val lanternSpecs = arrayOf(
                    floatArrayOf(0.32f, 0.08f, 0.85f),
                    floatArrayOf(0.68f, 0.58f, 0.68f),
                )
                for ((idx, spec) in lanternSpecs.withIndex()) {
                    val progress = (u + spec[1]) % 1f
                    // Gentle vertical drift in lower/mid sky — never racing across the screen
                    val ly = skyH * (0.86f - progress * 0.46f)
                    val lx = iw * spec[0] + sin(phase + idx * 2.4f) * 4.5f
                    val fade = min(1f, progress * 3.8f) * min(1f, (1f - progress) * 3.8f)
                    if (fade <= 0.02f) continue

                    val rad = 10f * spec[2] * (0.94f + 0.10f * breath)
                    fxPaint.shader = RadialGradient(
                        lx, ly, rad,
                        Color.argb((138 * fade).toInt(), lanternRgb.first, lanternRgb.second, lanternRgb.third),
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawCircle(lx, ly, rad, fxPaint)
                    fxPaint.shader = null
                    fxPaint.color = Color.argb((210 * fade).toInt(), coreRgb.first, coreRgb.second, coreRgb.third)
                    oval.set(lx - 1.5f * spec[2], ly - 2.3f * spec[2], lx + 1.5f * spec[2], ly + 2.3f * spec[2])
                    canvas.drawRoundRect(oval, 1.1f, 1.1f, fxPaint)

                    val ry = skyH + (skyH - ly) * 0.72f
                    if (ry < ih - 8f) {
                        fxPaint.shader = RadialGradient(
                            lx, ry, rad * 0.85f,
                            Color.argb((54 * fade).toInt(), lanternRgb.first, lanternRgb.second, lanternRgb.third),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.save()
                        canvas.scale(1f, 0.30f, lx, ry)
                        canvas.drawCircle(lx, ry, rad * 0.85f, fxPaint)
                        canvas.restore()
                        fxPaint.shader = null
                    }
                }

                // 5. Shooting Star ONLY when user explicitly tapped the sky
                if (burst == WidgetBurst.METEOR) {
                    val mt = (u * 1.5f).coerceIn(0f, 1f)
                    val fade = sin(mt * PI.toFloat())
                    if (fade > 0.02f) {
                        val hx = iw * (0.76f - mt * 0.52f)
                        val hy = skyH * (0.20f + mt * 0.26f)
                        strokePaint.strokeWidth = 2.0f
                        strokePaint.shader = LinearGradient(
                            hx, hy, hx + 38f, hy - 11f,
                            Color.argb((215 * fade).toInt(), 255, 250, 236),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawLine(hx, hy, hx + 38f, hy - 11f, strokePaint)
                        strokePaint.shader = null
                        fxPaint.color = Color.argb((235 * fade).toInt(), 255, 255, 250)
                        canvas.drawCircle(hx, hy, 2.0f, fxPaint)
                    }
                }

                // 6. Subtle Weather (only when active) or sparse drifting sakura petals in Fuji
                if (rainMode) {
                    strokePaint.strokeWidth = 0.95f
                    strokePaint.color = Color.argb(56, 238, 240, 250)
                    for (i in 0 until 10) {
                        val progress = (u + (i * 0.173f)) % 1f
                        val rx = ((i * 59 + 21) % (iw + 20)) - progress * 16f
                        val ry = progress * (ih + 20f) - 10f
                        canvas.drawLine(rx, ry, rx - 2.3f, ry + 11f, strokePaint)
                    }
                    // 4 calm translucent water beads on the inner glass pane
                    for (d in 0 until 4) {
                        val dp = (u + d * 0.27f) % 1f
                        val dx = iw * (0.20f + d * 0.20f)
                        val dy = ih * (0.14f + dp * 0.72f)
                        val dfade = min(1f, dp * 5f) * min(1f, (1f - dp) * 5f)
                        val dr = 2.2f + (d % 2) * 0.8f
                        fxPaint.shader = null
                        fxPaint.color = Color.argb((42 * dfade).toInt(), 225, 238, 255)
                        oval.set(dx - dr, dy - dr * 1.3f, dx + dr, dy + dr * 1.3f)
                        canvas.drawOval(oval, fxPaint)
                        fxPaint.color = Color.argb((105 * dfade).toInt(), 255, 252, 248)
                        canvas.drawCircle(dx - dr * 0.25f, dy - dr * 0.38f, 0.85f, fxPaint)
                    }
                } else if (snowMode) {
                    fxPaint.color = Color.argb(150, 244, 250, 255)
                    for (i in 0 until 10) {
                        val progress = (u + (i * 0.193f)) % 1f
                        val px = ((i * 53 + 23) % iw) + sin(phase + i * 1.5f) * 6f
                        val py = progress * (ih + 14f) - 7f
                        canvas.drawCircle(px, py, 1.7f, fxPaint)
                    }
                } else if (worldId == HalcyonLogic.WORLD_FUJI) {
                    fxPaint.color = Color.argb(138, 255, 214, 226)
                    for (i in 0 until 6) {
                        val progress = (u + (i * 0.21f)) % 1f
                        val px = ((i * 67 + 29) % iw) + sin(phase + i * 1.4f) * 7f
                        val py = progress * (ih + 14f) - 7f
                        canvas.save()
                        canvas.translate(px, py)
                        canvas.rotate(u * 180f + i * 42f)
                        oval.set(-2.4f, -1.1f, 2.4f, 1.1f)
                        canvas.drawOval(oval, fxPaint)
                        canvas.restore()
                    }
                }

                // 7. Soft curved glass sheen inside arch
                fxPaint.shader = LinearGradient(
                    0f, 0f, iw * 0.72f, ih * 0.56f,
                    intArrayOf(Color.argb(46, 255, 252, 244), Color.argb(9, 255, 252, 244), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.34f, 0.68f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, iw.toFloat(), ih.toFloat(), fxPaint)
                fxPaint.shader = null
                canvas.restore()

                // 8. Curved Liquid-Glass inner optical Fresnel rim matching the 60fps Arch
                strokePaint.strokeWidth = 1.6f
                strokePaint.shader = LinearGradient(
                    innerRect.left, innerRect.top, innerRect.right, innerRect.bottom,
                    intArrayOf(
                        Color.argb(170, 255, 252, 244),
                        Color.argb(56, 255, 250, 242),
                        Color.argb(110, 255, 248, 236),
                    ),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawPath(innerPath, strokePaint)
                strokePaint.shader = null

                val outFile = java.io.File(dir, "f_$k.webp")
                FileOutputStream(outFile).use { fos ->
                    frameBmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 84, fos)
                }
            }
        } finally {
            skyBmp.recycle()
            lakeFlipped.recycle()
            frameBase.recycle()
            frameBmp.recycle()
        }
    }

    private fun solarColorMatrix(dayTint: Float): ColorMatrix {
        val nightAmt = (-dayTint).coerceIn(0f, 1f) * 0.42f
        val warmAmt = dayTint.coerceIn(0f, 1f) * 0.32f
        val rScale = 1f - nightAmt * 0.24f + warmAmt * 0.05f
        val gScale = 1f - nightAmt * 0.16f + warmAmt * 0.01f
        val bScale = 1f + nightAmt * 0.02f - warmAmt * 0.04f
        return ColorMatrix(
            floatArrayOf(
                rScale, 0f, 0f, 0f, 0f,
                0f, gScale, 0f, 0f, 0f,
                0f, 0f, bScale, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            )
        )
    }

    private fun buildArchPath(r: RectF, bottomRadius: Float): Path = Path().apply {
        val topRx = min(r.width() * 0.50f, r.height() * 0.58f)
        val topRy = min(r.height() * 0.52f, topRx * 0.96f)
        val radii = floatArrayOf(topRx, topRy, topRx, topRy, bottomRadius, bottomRadius, bottomRadius, bottomRadius)
        addRoundRect(r, radii, Path.Direction.CW)
    }

    private fun pruneOldVersions(context: Context, keepLatest: Int) {
        val dirs = FrameProvider.rootDir(context).listFiles()?.filter { it.isDirectory }
            ?.sortedByDescending { it.name.toLongOrNull() ?: 0L } ?: return
        for (old in dirs.drop(keepLatest)) {
            old.deleteRecursively()
        }
    }
}
