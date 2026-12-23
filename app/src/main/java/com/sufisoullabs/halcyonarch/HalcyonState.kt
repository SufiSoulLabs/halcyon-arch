package com.sufisoullabs.halcyonarch

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

enum class WeatherKind { CLEAR, RAIN, SNOW }

enum class ArchFinish { OBSIDIAN, TRAVERTINE }

data class HalcyonConfig(
    /** -1 = Auto Day/Night cycle; 0 = Momiji Mist; 1 = Ember Lagoon; 2 = Fuji Sakura */
    val worldMode: Int = -1,
    val finish: ArchFinish = ArchFinish.OBSIDIAN,
    val fpsCap: Int = 60,
    /** Vertical center of the Museum Arch as a fraction of screen height (0.30..0.60) */
    val archCenterY: Float = 0.41f,
    /** Width of the Museum Arch as a fraction of screen width (0.62..0.88) */
    val archWidthFrac: Float = 0.78f,
    val city: String = "Bengaluru",
    val lat: Double = 12.9716,
    val lon: Double = 77.5946,
    val weatherKind: WeatherKind = WeatherKind.CLEAR,
    val weatherLabel: String = "Clear",
    val forceWeatherPreview: Boolean = false,
    val hasCustomBg: Boolean = false,
    val customBgVersion: Long = 0L,
)

/**
 * Pure deterministic domain logic (day/night world selection, solar curve, WMO weather codes,
 * and harmonic music glow tint) separated from Android services for fast unit testing.
 */
object HalcyonLogic {
    const val WORLD_MOMIJI = 0
    const val WORLD_EMBER = 1
    const val WORLD_FUJI = 2

    /** Resolves active world (0 Momiji, 1 Ember, 2 Fuji) for auto-cycle or pinned mode. */
    fun resolveWorld(worldMode: Int, hourOfDay: Float): Int {
        if (worldMode in 0..2) return worldMode
        val h = ((hourOfDay % 24f) + 24f) % 24f
        return when {
            h >= 5.5f && h < 11.5f -> WORLD_FUJI    // Dawn & Morning -> Beni-Fuji Sakura
            h >= 11.5f && h < 20.0f -> WORLD_MOMIJI // Afternoon & Sunset -> Momiji Mist
            else -> WORLD_EMBER                     // Night -> Milky Way Ember Lagoon
        }
    }

    /**
     * Gentle solar tint in [-1..+1]: -1 near midnight, +1 near midday.
     * Kept subtle so each hand-painted Halcyon plate always preserves its brushwork.
     */
    fun computeDayTint(hourOfDay: Float): Float {
        val h = ((hourOfDay % 24f) + 24f) % 24f
        val rad = ((h - 13.0) / 24.0) * Math.PI * 2.0
        return cos(rad).toFloat().coerceIn(-1f, 1f)
    }

    /** Open-Meteo WMO weather interpretation codes (https://open-meteo.com/en/docs). */
    fun classifyWmoCode(code: Int): Pair<WeatherKind, String> = when (code) {
        0 -> WeatherKind.CLEAR to "Clear"
        1, 2, 3 -> WeatherKind.CLEAR to "Partly Cloudy"
        45, 48 -> WeatherKind.CLEAR to "Misty"
        51, 53, 55, 56, 57 -> WeatherKind.RAIN to "Drizzle"
        61, 63, 65, 66, 67, 80, 81, 82 -> WeatherKind.RAIN to "Rain"
        95, 96, 99 -> WeatherKind.RAIN to "Storm"
        71, 73, 75, 77, 85, 86 -> WeatherKind.SNOW to "Snow"
        else -> WeatherKind.CLEAR to "Clear"
    }

    /** Harmonic accent RGB used when Android AudioManager reports active music playback. */
    fun musicGlowRgb(worldId: Int): FloatArray = when (worldId) {
        WORLD_MOMIJI -> floatArrayOf(1.00f, 0.80f, 0.45f) // Warm Gold
        WORLD_EMBER -> floatArrayOf(0.28f, 0.90f, 0.96f)  // Luminous Cyan
        else -> floatArrayOf(1.00f, 0.62f, 0.78f)         // Soft Sakura Rose
    }

    /** Cycles between Auto (-1), Momiji (0), Ember (1), and Fuji (2) by +1 or -1. */
    fun cycleWorld(currentMode: Int, delta: Int = 1): Int {
        val order = intArrayOf(-1, WORLD_MOMIJI, WORLD_EMBER, WORLD_FUJI)
        val idx = order.indexOf(currentMode).let { if (it < 0) 0 else it }
        val next = ((idx + delta) % order.size + order.size) % order.size
        return order[next]
    }

    /**
     * Reconstructs the full widget bounds on screen from a 2-zone widget PendingIntent's
     * sourceBounds (some launchers report the tapped half-zone, others report the whole widget).
     */
    fun reconstructWidgetRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        isSkyZone: Boolean,
        screenW: Int,
        screenH: Int,
    ): IntArray {
        val w = (right - left).coerceAtLeast(1)
        val h = (bottom - top).coerceAtLeast(1)
        val isHalfZone = h < w * 0.65f
        val fullTop = if (isHalfZone && !isSkyZone) bottom - h * 2 else top
        val fullBottom = if (isHalfZone && isSkyZone) top + h * 2 else bottom
        return intArrayOf(
            left.coerceIn(0, screenW),
            fullTop.coerceIn(0, screenH),
            right.coerceIn(0, screenW),
            fullBottom.coerceIn(0, screenH),
        )
    }

    fun currentHourOfDay(): Float {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f
    }
}

/**
 * Posture-adaptive auto-centering tilt filter (inspired by Doodle & WeatherWall).
 * Works whether upright, flat on a desk, or lying in bed: initializes to the user's current
 * holding angle on wake, outputs responsive wrist-tilt deltas in [-1..+1], and gently
 * re-centers over ~2.5s if the user changes posture.
 */
class AutoCenterTilt(
    private val sensitivity: Float = 3.6f,
    private val recenterRatePerSec: Float = 0.36f,
) {
    private var initialized = false
    private var baseX = 0f
    private var baseY = 5.5f
    private var lastNs = 0L

    fun reset() {
        initialized = false
        lastNs = 0L
    }

    fun update(gx: Float, gy: Float, timestampNs: Long): Pair<Float, Float> {
        if (!initialized) {
            initialized = true
            baseX = gx
            baseY = gy
            lastNs = timestampNs
            return 0f to 0f
        }
        val dt = if (lastNs == 0L) 0.016f else ((timestampNs - lastNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastNs = timestampNs
        val alpha = (dt * recenterRatePerSec).coerceIn(0f, 0.25f)
        baseX += (gx - baseX) * alpha
        baseY += (gy - baseY) * alpha
        val tx = (-(gx - baseX) / sensitivity).coerceIn(-1f, 1f)
        val ty = ((gy - baseY) / sensitivity).coerceIn(-1f, 1f)
        return tx to ty
    }
}

object HalcyonStore {
    private const val PREFS = "halcyon_arch_prefs"
    const val ACTION_SKY_TAP = "com.sufisoullabs.halcyonarch.ACTION_SKY_TAP"
    const val ACTION_LAKE_TAP = "com.sufisoullabs.halcyonarch.ACTION_LAKE_TAP"

    private val configListeners = CopyOnWriteArrayList<() -> Unit>()
    private val tapListeners = CopyOnWriteArrayList<(isSky: Boolean, normX: Float, normY: Float) -> Unit>()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun customBgFile(ctx: Context): File = File(ctx.applicationContext.filesDir, "custom_bg.webp")

    fun load(ctx: Context): HalcyonConfig {
        val p = prefs(ctx)
        return HalcyonConfig(
            worldMode = p.getInt("world_mode", -1),
            finish = if (p.getString("finish", "obsidian") == "travertine") ArchFinish.TRAVERTINE else ArchFinish.OBSIDIAN,
            fpsCap = p.getInt("fps_cap", 60).coerceIn(30, 60),
            archCenterY = p.getFloat("arch_y", 0.41f).coerceIn(0.28f, 0.62f),
            archWidthFrac = p.getFloat("arch_w", 0.78f).coerceIn(0.58f, 0.90f),
            city = p.getString("city", "Bengaluru") ?: "Bengaluru",
            lat = java.lang.Double.longBitsToDouble(p.getLong("lat", java.lang.Double.doubleToRawLongBits(12.9716))),
            lon = java.lang.Double.longBitsToDouble(p.getLong("lon", java.lang.Double.doubleToRawLongBits(77.5946))),
            weatherKind = runCatching { WeatherKind.valueOf(p.getString("weather_kind", "CLEAR") ?: "CLEAR") }.getOrDefault(WeatherKind.CLEAR),
            weatherLabel = p.getString("weather_label", "Clear") ?: "Clear",
            forceWeatherPreview = p.getBoolean("force_weather", false),
            hasCustomBg = p.getBoolean("has_custom_bg", false) && customBgFile(ctx).isFile,
            customBgVersion = p.getLong("custom_bg_ver", 0L),
        )
    }

    fun update(ctx: Context, transform: (HalcyonConfig) -> HalcyonConfig): HalcyonConfig {
        val next = transform(load(ctx))
        prefs(ctx).edit()
            .putInt("world_mode", next.worldMode)
            .putString("finish", if (next.finish == ArchFinish.TRAVERTINE) "travertine" else "obsidian")
            .putInt("fps_cap", next.fpsCap)
            .putFloat("arch_y", next.archCenterY)
            .putFloat("arch_w", next.archWidthFrac)
            .putString("city", next.city)
            .putLong("lat", java.lang.Double.doubleToRawLongBits(next.lat))
            .putLong("lon", java.lang.Double.doubleToRawLongBits(next.lon))
            .putString("weather_kind", next.weatherKind.name)
            .putString("weather_label", next.weatherLabel)
            .putBoolean("force_weather", next.forceWeatherPreview)
            .putBoolean("has_custom_bg", next.hasCustomBg)
            .putLong("custom_bg_ver", next.customBgVersion)
            .apply()
        notifyConfigChanged()
        return next
    }

    /** Copies the user's chosen Gallery photo into private storage (handles EXIF rotation via ImageDecoder). */
    fun saveCustomBackground(ctx: Context, uri: Uri): Boolean = runCatching {
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val maxSide = max(info.size.width, info.size.height)
            if (maxSide > 1440) {
                val scale = 1440f / maxSide.toFloat()
                decoder.setTargetSize(
                    (info.size.width * scale).roundToInt().coerceAtLeast(1),
                    (info.size.height * scale).roundToInt().coerceAtLeast(1),
                )
            }
        }
        try {
            FileOutputStream(customBgFile(ctx)).use { fos ->
                bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, fos)
            }
        } finally {
            bmp.recycle()
        }
        update(ctx) { it.copy(hasCustomBg = true, customBgVersion = System.currentTimeMillis()) }
        true
    }.getOrDefault(false)

    fun clearCustomBackground(ctx: Context) {
        customBgFile(ctx).delete()
        update(ctx) { it.copy(hasCustomBg = false, customBgVersion = System.currentTimeMillis()) }
    }

    fun dispatchPortalTap(isSky: Boolean, normX: Float = 0.5f, normY: Float = if (isSky) 0.26f else 0.64f) {
        for (l in tapListeners) l(isSky, normX, normY)
    }

    fun addConfigListener(l: () -> Unit) { configListeners.add(l) }
    fun removeConfigListener(l: () -> Unit) { configListeners.remove(l) }
    fun addTapListener(l: (Boolean, Float, Float) -> Unit) { tapListeners.add(l) }
    fun removeTapListener(l: (Boolean, Float, Float) -> Unit) { tapListeners.remove(l) }
    private fun notifyConfigChanged() { for (l in configListeners) l() }

    fun worldName(worldId: Int): String = when (worldId) {
        HalcyonLogic.WORLD_MOMIJI -> "Momiji Mist"
        HalcyonLogic.WORLD_EMBER -> "Ember Lagoon"
        else -> "Fuji Sakura"
    }

    fun worldBgColors(worldId: Int): IntArray = when (worldId) {
        HalcyonLogic.WORLD_MOMIJI -> intArrayOf(Color.rgb(26, 22, 43), Color.rgb(77, 42, 60), Color.rgb(35, 23, 39))
        HalcyonLogic.WORLD_EMBER -> intArrayOf(Color.rgb(6, 12, 29), Color.rgb(11, 37, 55), Color.rgb(5, 16, 28))
        else -> intArrayOf(Color.rgb(41, 45, 82), Color.rgb(91, 75, 110), Color.rgb(26, 34, 59))
    }

    /** Primary, secondary, tertiary Material You palette per Halcyon world. */
    fun worldAccentColors(worldId: Int): IntArray = when (worldId) {
        HalcyonLogic.WORLD_MOMIJI -> intArrayOf(Color.rgb(236, 152, 102), Color.rgb(122, 62, 82), Color.rgb(36, 30, 58))
        HalcyonLogic.WORLD_EMBER -> intArrayOf(Color.rgb(74, 214, 224), Color.rgb(22, 74, 104), Color.rgb(10, 22, 46))
        else -> intArrayOf(Color.rgb(242, 176, 198), Color.rgb(114, 102, 156), Color.rgb(44, 52, 96))
    }
}
