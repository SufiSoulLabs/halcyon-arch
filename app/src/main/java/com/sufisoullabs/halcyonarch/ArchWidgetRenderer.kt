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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class WidgetBurst { NONE, METEOR, RIPPLE }

data class BakedLoop(
    val version: Long,
    val signature: String,
    val frameCount: Int,
)

/**
 * Generates a seamless 24-frame (2.0s @ 12fps) sculpted Museum Arch WebP loop on disk for
 * the standalone home-screen widget's ViewFlipper.
 *
 * Every motion is strictly periodic over [0, 2*PI) so the loop repeats infinitely inside
 * OxygenOS Launcher with zero seam jump and 0.0% app CPU while playing.
 */
object ArchWidgetRenderer {
    const val FRAME_COUNT = 24
    const val FRAME_INTERVAL_MS = 83
    private const val W = 360
    private const val H = 456

    private val renderLock = Any()

    @Volatile
    private var lastBaked: BakedLoop? = null

    fun buildSignature(
        worldId: Int,
        finish: ArchFinish,
        weatherKind: WeatherKind,
        weatherPreview: Boolean,
        dayTint: Float,
        burst: WidgetBurst,
    ): String {
        val tintBucket = (dayTint * 4f).toInt()
        return "$worldId:${finish.name}:${weatherKind.name}:$weatherPreview:$tintBucket:${burst.name}"
    }

    fun bakeIfNeeded(context: Context, config: HalcyonConfig, burst: WidgetBurst = WidgetBurst.NONE, force: Boolean = false): BakedLoop {
        val hour = HalcyonLogic.currentHourOfDay()
        val worldId = HalcyonLogic.resolveWorld(config.worldMode, hour)
        val dayTint = HalcyonLogic.computeDayTint(hour)
        val sig = buildSignature(worldId, config.finish, config.weatherKind, config.forceWeatherPreview, dayTint, burst)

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

            renderLoopToDisk(context, dir, worldId, config.finish, config.weatherKind, config.forceWeatherPreview, dayTint, burst)
            pruneOldVersions(context, keepLatest = 2)

            val result = BakedLoop(version, sig, FRAME_COUNT)
            lastBaked = result
            return result
        }
    }

    private fun renderLoopToDisk(
        context: Context,
        dir: java.io.File,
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

        val pad = 14f
        val outerRect = RectF(pad, pad, W - pad, H - pad)
        val archW = outerRect.width()
        val bezel = 12f
        val innerRect = RectF(outerRect.left + bezel, outerRect.top + bezel, outerRect.right - bezel, outerRect.bottom - bezel)
        val iw = innerRect.width().toInt()
        val ih = innerRect.height().toInt()
        val skyH = (ih * 0.53f).toInt()
        val lakeH = ih - skyH

        val outerPath = buildArchPath(outerRect, archW * 0.10f)
        val innerPath = buildArchPath(innerRect, archW * 0.068f)

        // Pre-crop & tint sky + flipped lake base bitmaps ONCE across all 24 frames (huge speedup!)
        val skyBmp = Bitmap.createBitmap(iw, skyH, Bitmap.Config.ARGB_8888)
        run {
            val c = Canvas(skyBmp)
            val tintPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(solarColorMatrix(dayTint))
            }
            val src = Rect((rawPlate.width * 0.16f).toInt(), 0, (rawPlate.width * 0.84f).toInt(), rawPlate.height)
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

        // Pre-render static Museum Arch frame base (shadow + sculpted bezel) ONCE
        val frameBase = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        run {
            val c = Canvas(frameBase)
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(138, 4, 6, 14)
                maskFilter = BlurMaskFilter(11f, BlurMaskFilter.Blur.NORMAL)
            }
            c.save()
            c.translate(0f, 5f)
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

        val frameBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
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

        val stripCount = 44
        val twoPi = (PI * 2.0).toFloat()

        try {
            for (k in 0 until FRAME_COUNT) {
                val u = k.toFloat() / FRAME_COUNT.toFloat()
                val phase = u * twoPi

                frameBmp.eraseColor(Color.TRANSPARENT)
                canvas.drawBitmap(frameBase, 0f, 0f, null)

                canvas.save()
                canvas.clipPath(innerPath)
                canvas.translate(innerRect.left, innerRect.top)

                // 1. Sky plate + subtle breathing horizon glow
                canvas.drawBitmap(skyBmp, 0f, 0f, bmpPaint)
                val breath = 0.5f + 0.5f * sin(phase)
                val horizonCol = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.argb((26 + breath * 22).toInt(), 255, 188, 118)
                    HalcyonLogic.WORLD_EMBER -> Color.argb((24 + breath * 24).toInt(), 76, 224, 232)
                    else -> Color.argb((22 + breath * 20).toInt(), 255, 214, 228)
                }
                fxPaint.shader = LinearGradient(
                    0f, skyH - 36f, 0f, skyH + 30f,
                    intArrayOf(Color.TRANSPARENT, horizonCol, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, skyH - 36f, iw.toFloat(), skyH + 30f, fxPaint)
                fxPaint.shader = null

                // 2. Seamless animated mirror-lake reflection strips
                val lakeBgCol = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Color.rgb(22, 18, 36)
                    HalcyonLogic.WORLD_EMBER -> Color.rgb(6, 22, 34)
                    else -> Color.rgb(20, 28, 56)
                }
                fxPaint.color = lakeBgCol
                canvas.drawRect(0f, skyH.toFloat(), iw.toFloat(), ih.toFloat(), fxPaint)

                for (s in 0 until stripCount) {
                    val y0 = (s * lakeH) / stripCount
                    val y1 = ((s + 1) * lakeH) / stripCount
                    val depth = s.toFloat() / stripCount.toFloat()
                    val waveAmp = if (burst == WidgetBurst.RIPPLE) 1.55f else 1.0f
                    val dx = ((sin(phase + depth * 18f) * (1.2f + depth * 3.0f) +
                        cos(phase * 2f - depth * 28f) * (0.6f + depth * 1.3f)) * waveAmp).toInt()
                    stripSrc.set(0, y0, iw, y1)
                    stripDst.set(dx - 4, skyH + y0, iw + dx + 4, skyH + y1)
                    canvas.drawBitmap(lakeFlipped, stripSrc, stripDst, bmpPaint)
                }

                // 3. Shimmering sunlight / moonlight water glints down lake center
                val glintRgb = when (worldId) {
                    HalcyonLogic.WORLD_MOMIJI -> Triple(255, 226, 168)
                    HalcyonLogic.WORLD_EMBER -> Triple(156, 248, 252)
                    else -> Triple(246, 232, 244)
                }
                for (g in 0 until 14) {
                    val gy = skyH + 10f + (g / 14f) * (lakeH - 20f)
                    val gx = iw * (0.34f + ((g * 37) % 32) / 100f) + sin(phase + g * 1.1f) * 6f
                    val tw = max(0f, sin(phase * 2f + g * 1.7f))
                    val gw = (8f + (g % 4) * 5f) * (0.6f + 0.5f * tw)
                    fxPaint.color = Color.argb((tw * 155).toInt(), glintRgb.first, glintRgb.second, glintRgb.third)
                    oval.set(gx - gw, gy - 1.3f, gx + gw, gy + 1.3f)
                    canvas.drawOval(oval, fxPaint)
                }

                // 4. Periodic concentric water ripple rings (stronger on rain or lake tap!)
                val rippleCount = if (rainMode || burst == WidgetBurst.RIPPLE) 3 else 1
                strokePaint.strokeWidth = 1.6f
                for (r in 0 until rippleCount) {
                    val rp = (u + r / rippleCount.toFloat()) % 1f
                    val rx = iw * (0.28f + ((r * 29 + 22) % 44) / 100f)
                    val ry = skyH + lakeH * (0.28f + r * 0.22f)
                    val radX = 6f + rp * (if (burst == WidgetBurst.RIPPLE) 64f else 42f)
                    val radY = radX * 0.28f
                    val alpha = ((1f - rp) * sin(rp * PI.toFloat()) * (if (burst == WidgetBurst.RIPPLE) 190f else 125f)).toInt()
                    strokePaint.color = Color.argb(alpha.coerceIn(0, 220), glintRgb.first, glintRgb.second, glintRgb.third)
                    oval.set(rx - radX, ry - radY, rx + radX, ry + radY)
                    canvas.drawOval(oval, strokePaint)
                }

                // 5. Seamless rising Wish Lanterns + mirrored reflections
                val lanternRgb = if (worldId == HalcyonLogic.WORLD_EMBER) Triple(130, 242, 246) else Triple(255, 208, 128)
                val coreRgb = if (worldId == HalcyonLogic.WORLD_EMBER) Triple(224, 255, 255) else Triple(255, 248, 214)
                val lanternSpecs = arrayOf(
                    floatArrayOf(0.28f, 0.00f, 1.00f),
                    floatArrayOf(0.71f, 0.34f, 0.84f),
                    floatArrayOf(0.50f, 0.67f, 0.72f),
                )
                for ((idx, spec) in lanternSpecs.withIndex()) {
                    val progress = (u + spec[1]) % 1f
                    val ly = skyH - 6f - progress * (skyH * 0.78f)
                    val lx = iw * spec[0] + sin(phase + idx * 2.1f) * 8f
                    val fade = min(1f, progress * 5f) * min(1f, (1f - progress) * 4.5f)
                    if (fade <= 0.02f) continue

                    val rad = 14f * spec[2] * (0.92f + 0.14f * breath)
                    fxPaint.shader = RadialGradient(
                        lx, ly, rad,
                        Color.argb((195 * fade).toInt(), lanternRgb.first, lanternRgb.second, lanternRgb.third),
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawCircle(lx, ly, rad, fxPaint)
                    fxPaint.shader = null
                    fxPaint.color = Color.argb((235 * fade).toInt(), coreRgb.first, coreRgb.second, coreRgb.third)
                    oval.set(lx - 2.1f * spec[2], ly - 3.1f * spec[2], lx + 2.1f * spec[2], ly + 3.1f * spec[2])
                    canvas.drawRoundRect(oval, 1.4f, 1.4f, fxPaint)

                    // Mirror reflection on the lake
                    val ry = skyH + (skyH - ly) * 0.76f
                    if (ry < ih - 6f) {
                        val rx = lx + sin(phase * 2f + idx) * 2.5f
                        fxPaint.shader = RadialGradient(
                            rx, ry, rad * 0.95f,
                            Color.argb((84 * fade).toInt(), lanternRgb.first, lanternRgb.second, lanternRgb.third),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.save()
                        canvas.scale(1f, 0.34f, rx, ry)
                        canvas.drawCircle(rx, ry, rad * 0.95f, fxPaint)
                        canvas.restore()
                        fxPaint.shader = null
                    }
                }

                // 6. Periodic twinkling stars + optional Sky-Tap Meteor Burst
                for (st in 0 until 12) {
                    val sx = iw * (0.14f + ((st * 43 + 11) % 72) / 100f)
                    val sy = skyH * (0.10f + ((st * 29 + 7) % 58) / 100f)
                    val tw = 0.25f + 0.75f * (0.5f + 0.5f * sin(phase + st * 1.6f))
                    fxPaint.color = Color.argb((tw * 180).toInt(), 255, 248, 232)
                    canvas.drawCircle(sx, sy, 1.2f + (st % 2) * 0.5f, fxPaint)
                }

                if (burst == WidgetBurst.METEOR) {
                    val mt = (u * 1.45f).coerceIn(0f, 1f)
                    val fade = sin(mt * PI.toFloat())
                    if (fade > 0.02f) {
                        val hx = iw * (0.78f - mt * 0.56f)
                        val hy = skyH * (0.18f + mt * 0.32f)
                        val tx = hx + 46f
                        val ty = hy - 14f
                        strokePaint.strokeWidth = 2.6f
                        strokePaint.shader = LinearGradient(
                            hx, hy, tx, ty,
                            Color.argb((240 * fade).toInt(), 255, 250, 235),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawLine(hx, hy, tx, ty, strokePaint)
                        strokePaint.shader = null
                        fxPaint.color = Color.argb((255 * fade).toInt(), 255, 255, 250)
                        canvas.drawCircle(hx, hy, 2.8f, fxPaint)
                    }
                }

                // 7. Weather / Sakura / Bioluminescent Motes (strictly periodic!)
                if (rainMode) {
                    strokePaint.strokeWidth = 1.2f
                    strokePaint.color = Color.argb(92, 238, 236, 248)
                    for (i in 0 until 22) {
                        val progress = (u * 2f + (i * 0.137f)) % 1f
                        val rx = ((i * 53 + 17) % (iw + 30)) - progress * 24f
                        val ry = progress * (ih + 24f) - 12f
                        canvas.drawLine(rx, ry, rx - 3.5f, ry + 16f, strokePaint)
                    }
                } else if (snowMode || worldId == HalcyonLogic.WORLD_FUJI) {
                    for (i in 0 until 18) {
                        val progress = (u + (i * 0.173f)) % 1f
                        val px = ((i * 47 + 19) % iw) + sin(phase + i * 1.4f) * 9f
                        val py = progress * (ih + 16f) - 8f
                        if (snowMode && i % 2 == 0) {
                            fxPaint.color = Color.argb(196, 244, 250, 255)
                            canvas.drawCircle(px, py, 2.1f, fxPaint)
                        } else {
                            fxPaint.color = Color.argb(192, 255, 214, 226)
                            canvas.save()
                            canvas.translate(px, py)
                            canvas.rotate(u * 360f + i * 35f)
                            oval.set(-3.0f, -1.4f, 3.0f, 1.4f)
                            canvas.drawOval(oval, fxPaint)
                            canvas.restore()
                        }
                    }
                } else if (worldId == HalcyonLogic.WORLD_EMBER) {
                    for (i in 0 until 14) {
                        val progress = (u + (i * 0.19f)) % 1f
                        val px = ((i * 61 + 23) % iw) + sin(phase + i) * 7f
                        val py = (1f - progress) * ih
                        val a = (80 + 135 * (0.5f + 0.5f * sin(phase + i * 1.9f))).toInt()
                        fxPaint.color = Color.argb(a, 148, 246, 252)
                        canvas.drawCircle(px, py, 1.7f, fxPaint)
                    }
                }

                // 8. Curved Glass Specular Sheen inside arch
                fxPaint.shader = LinearGradient(
                    0f, 0f, iw * 0.72f, ih * 0.56f,
                    intArrayOf(Color.argb(52, 255, 252, 244), Color.argb(10, 255, 252, 244), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.34f, 0.68f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, iw.toFloat(), ih.toFloat(), fxPaint)
                fxPaint.shader = null
                canvas.restore()

                // 9. Inner optical Fresnel highlight line
                strokePaint.shader = null
                strokePaint.strokeWidth = 1.6f
                strokePaint.color = Color.argb(92, 255, 250, 242)
                canvas.drawPath(innerPath, strokePaint)

                val outFile = java.io.File(dir, "f_$k.webp")
                FileOutputStream(outFile).use { fos ->
                    frameBmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, fos)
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
        val topR = r.width() * 0.5f
        val radii = floatArrayOf(topR, topR, topR, topR, bottomRadius, bottomRadius, bottomRadius, bottomRadius)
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
