package com.sufisoullabs.halcyonarch

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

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
)

data class SongState(
    val isPlaying: Boolean = false,
    val title: String = "",
    val accentR: Float = 1.0f,
    val accentG: Float = 0.80f,
    val accentB: Float = 0.55f,
)

/**
 * Pure deterministic domain logic (day/night world selection, solar curve, WMO weather codes,
 * and album-art tint extraction) separated from Android services for fast unit testing.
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

    /** Extracts a softly boosted RGB accent from an album-art pixel array (no AndroidX Palette needed). */
    fun extractAccentFromArgb(pixels: IntArray): FloatArray {
        if (pixels.isEmpty()) return floatArrayOf(1.0f, 0.80f, 0.55f)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var weightSum = 0.0
        for (px in pixels) {
            val r = ((px ushr 16) and 0xFF) / 255.0
            val g = ((px ushr 8) and 0xFF) / 255.0
            val b = (px and 0xFF) / 255.0
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val sat = if (mx > 0.01) (mx - mn) / mx else 0.0
            // Favor vivid, mid-bright colors so dark borders don't muddy the horizon glow
            val w = 0.15 + sat * sat * 2.5 * (0.3 + mx * 0.7)
            sumR += r * w
            sumG += g * w
            sumB += b * w
            weightSum += w
        }
        val r = (sumR / weightSum).toFloat().coerceIn(0.25f, 1.0f)
        val g = (sumG / weightSum).toFloat().coerceIn(0.25f, 1.0f)
        val b = (sumB / weightSum).toFloat().coerceIn(0.25f, 1.0f)
        return floatArrayOf(r, g, b)
    }

    fun currentHourOfDay(): Float {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f
    }
}

object HalcyonStore {
    private const val PREFS = "halcyon_arch_prefs"
    const val ACTION_SKY_TAP = "com.sufisoullabs.halcyonarch.ACTION_SKY_TAP"
    const val ACTION_LAKE_TAP = "com.sufisoullabs.halcyonarch.ACTION_LAKE_TAP"

    @Volatile
    var songState: SongState = SongState()
        private set

    private val configListeners = CopyOnWriteArrayList<() -> Unit>()
    private val tapListeners = CopyOnWriteArrayList<(isSky: Boolean, normX: Float, normY: Float) -> Unit>()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
            .apply()
        notifyConfigChanged()
        return next
    }

    fun updateSong(next: SongState) {
        songState = next
        notifyConfigChanged()
    }

    fun updateSongFromBitmap(isPlaying: Boolean, title: String, art: Bitmap?) {
        val rgb = if (art != null && !art.isRecycled) {
            val tiny = Bitmap.createScaledBitmap(art, 16, 16, true)
            val pixels = IntArray(256)
            tiny.getPixels(pixels, 0, 16, 0, 0, 16, 16)
            if (tiny !== art) tiny.recycle()
            HalcyonLogic.extractAccentFromArgb(pixels)
        } else {
            floatArrayOf(1.0f, 0.80f, 0.55f)
        }
        updateSong(SongState(isPlaying, title, rgb[0], rgb[1], rgb[2]))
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
}
