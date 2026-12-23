package com.sufisoullabs.halcyonarch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Zero-dependency Open-Meteo weather client (free, no API key, no GPS drain).
 */
object WeatherFetcher {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    fun resolveCityAndFetchAsync(ctx: Context, cityQuery: String, onDone: (Result<String>) -> Unit) {
        val appCtx = ctx.applicationContext
        ioExecutor.execute {
            val res = runCatching {
                val trimmed = cityQuery.trim()
                require(trimmed.isNotEmpty()) { "Enter a city name" }
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=en&format=json"
                val geoJson = JSONObject(httpGet(geoUrl))
                val results = geoJson.optJSONArray("results")
                require(results != null && results.length() > 0) { "City not found" }
                val first = results.getJSONObject(0)
                val name = first.optString("name", trimmed)
                val lat = first.getDouble("latitude")
                val lon = first.getDouble("longitude")
                val (kind, label, tempC) = fetchForecast(lat, lon)
                HalcyonStore.update(appCtx) {
                    it.copy(
                        city = name,
                        lat = lat,
                        lon = lon,
                        weatherKind = kind,
                        weatherLabel = "$label · ${tempC.toInt()}°C",
                    )
                }
                ArchPortalWidgetProvider.requestRefresh(appCtx)
                "$name: $label · ${tempC.toInt()}°C"
            }
            onDone(res)
        }
    }

    fun refreshSavedCitySync(ctx: Context): Boolean {
        val cfg = HalcyonStore.load(ctx)
        return runCatching {
            val (kind, label, tempC) = fetchForecast(cfg.lat, cfg.lon)
            HalcyonStore.update(ctx) {
                it.copy(weatherKind = kind, weatherLabel = "$label · ${tempC.toInt()}°C")
            }
            ArchPortalWidgetProvider.requestRefresh(ctx)
            true
        }.getOrDefault(false)
    }

    private fun fetchForecast(lat: Double, lon: Double): Triple<WeatherKind, String, Double> {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code"
        val json = JSONObject(httpGet(url))
        val cur = json.getJSONObject("current")
        val code = cur.getInt("weather_code")
        val temp = cur.getDouble("temperature_2m")
        val (kind, label) = HalcyonLogic.classifyWmoCode(code)
        return Triple(kind, label, temp)
    }

    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "HalcyonArch/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Doze-friendly periodic weather refresh (~60 min, only when network is available, zero wake locks).
 */
class WeatherJobService : JobService() {
    companion object {
        private const val JOB_ID = 4201
        private val worker = Executors.newSingleThreadExecutor()

        fun schedule(ctx: Context) {
            val scheduler = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, WeatherJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(60L * 60L * 1000L)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        worker.execute {
            WeatherFetcher.refreshSavedCitySync(applicationContext)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
