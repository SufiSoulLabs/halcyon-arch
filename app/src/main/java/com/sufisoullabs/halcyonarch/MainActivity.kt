package com.sufisoullabs.halcyonarch

import android.app.Activity
import android.app.WallpaperManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Minimal OxygenOS-friendly setup & live interactive preview screen.
 * Pure Android Views (zero Compose/AndroidX bloat) for instant startup and tiny APK size.
 */
class MainActivity : Activity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var previewView: LiveArchPreviewView
    private lateinit var statusText: TextView
    private lateinit var worldButtons: List<Pair<Int, Button>>
    private lateinit var finishButtons: List<Pair<ArchFinish, Button>>
    private lateinit var fpsButtons: List<Pair<Int, Button>>
    private lateinit var weatherPreviewBtn: Button
    private lateinit var pickBgBtn: Button
    private lateinit var clearBgBtn: Button
    private lateinit var cityInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WeatherJobService.schedule(this)

        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F111A"))
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dp(), 44.dp(), 20.dp(), 36.dp())
        }
        root.addView(col)

        // Title
        col.addView(TextView(this).apply {
            text = "Halcyon Arch"
            textSize = 24f
            setTextColor(Color.parseColor("#F5F2EC"))
            paint.isFakeBoldText = true
        })
        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#9DA4B8"))
            setPadding(0, 4.dp(), 0, 14.dp())
        }
        col.addView(statusText)

        // Live Interactive AGSL Preview Card (shows your custom wallpaper behind the arch if picked!)
        previewView = LiveArchPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 340.dp()).apply {
                bottomMargin = 16.dp()
            }
            background = roundedBg(Color.parseColor("#161926"), 22.dp().toFloat(), Color.parseColor("#2A3046"))
            clipToOutline = true
        }
        col.addView(previewView)

        // Mode 1: Tap-to-Play Widget (keeps system wallpaper untouched; tap widget to pop open 60fps arch!)
        col.addView(actionButton("1. Add Tap-to-Play Widget (4×3)", primary = true) {
            val mgr = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, ArchPortalWidgetProvider::class.java)
            if (mgr.isRequestPinAppWidgetSupported) {
                mgr.requestPinAppWidget(provider, null, null)
            } else {
                Toast.makeText(this, "Add 'Halcyon Living Arch' from your launcher widget picker", Toast.LENGTH_LONG).show()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 10.dp()
        })

        // Mode 2: Always-Live Home Screen over YOUR own Gallery photo (zero permissions via System Photo Picker!)
        col.addView(sectionLabel("2. Always-Live Home Screen (use your own wallpaper photo)"))
        val bgRow = rowLayout(10.dp())
        pickBgBtn = pillButton("Pick Wallpaper Photo") { launchPhotoPicker() }
        clearBgBtn = pillButton("Use Halcyon Glow") {
            HalcyonStore.clearCustomBackground(this)
            Toast.makeText(this, "Switched back to Halcyon glow backdrop", Toast.LENGTH_SHORT).show()
            refreshUi()
        }
        bgRow.addView(pickBgBtn)
        bgRow.addView(clearBgBtn)
        col.addView(bgRow)

        col.addView(actionButton("Set Always-Live Home Screen (Tilt + Music)", primary = false) {
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(this@MainActivity, HalcyonWallpaperService::class.java),
                )
            }
            runCatching { startActivity(intent) }.onFailure {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 18.dp()
        })

        // World Selection
        col.addView(sectionLabel("World (Auto cycles Fuji → Momiji → Ember by solar time)"))
        val worldRow1 = rowLayout(6.dp())
        val worldRow2 = rowLayout(14.dp())
        val wbAuto = pillButton("Auto Day/Night") { updateCfg { it.copy(worldMode = -1) } }
        val wbMomiji = pillButton("Momiji Mist") { updateCfg { it.copy(worldMode = HalcyonLogic.WORLD_MOMIJI) } }
        val wbEmber = pillButton("Ember Lagoon") { updateCfg { it.copy(worldMode = HalcyonLogic.WORLD_EMBER) } }
        val wbFuji = pillButton("Fuji Sakura") { updateCfg { it.copy(worldMode = HalcyonLogic.WORLD_FUJI) } }
        worldRow1.addView(wbAuto); worldRow1.addView(wbMomiji)
        worldRow2.addView(wbEmber); worldRow2.addView(wbFuji)
        col.addView(worldRow1); col.addView(worldRow2)
        worldButtons = listOf(-1 to wbAuto, 0 to wbMomiji, 1 to wbEmber, 2 to wbFuji)

        // Arch Material Finish
        col.addView(sectionLabel("Museum Arch Material"))
        val finishRow = rowLayout(14.dp())
        val fbObs = pillButton("Smoked Glass") { updateCfg { it.copy(finish = ArchFinish.OBSIDIAN) } }
        val fbTrav = pillButton("Warm Travertine") { updateCfg { it.copy(finish = ArchFinish.TRAVERTINE) } }
        finishRow.addView(fbObs); finishRow.addView(fbTrav)
        col.addView(finishRow)
        finishButtons = listOf(ArchFinish.OBSIDIAN to fbObs, ArchFinish.TRAVERTINE to fbTrav)

        // Arch Position & Size (for Always-Live Home Screen mode)
        val cfg = HalcyonStore.load(this)
        col.addView(sectionLabel("Always-Live Arch Position & Width"))
        col.addView(SeekBar(this).apply {
            max = 34 // maps 0.28..0.62
            progress = ((cfg.archCenterY - 0.28f) * 100f).toInt().coerceIn(0, 34)
            setOnSeekBarChangeListener(simpleSeek { p ->
                updateCfg { it.copy(archCenterY = 0.28f + p / 100f) }
            })
        })
        col.addView(SeekBar(this).apply {
            max = 32 // maps 0.58..0.90
            progress = ((cfg.archWidthFrac - 0.58f) * 100f).toInt().coerceIn(0, 32)
            setOnSeekBarChangeListener(simpleSeek { p ->
                updateCfg { it.copy(archWidthFrac = 0.58f + p / 100f) }
            })
        })

        // Weather City (Open-Meteo, zero API key)
        col.addView(sectionLabel("Real Weather (Open-Meteo · hourly sync)"))
        val cityRow = rowLayout(8.dp())
        cityInput = EditText(this).apply {
            setText(cfg.city)
            hint = "City (e.g. Bengaluru, Mumbai, Tokyo)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6E7690"))
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            background = roundedBg(Color.parseColor("#181C2B"), 12.dp().toFloat(), Color.parseColor("#2E354D"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.5f).apply { marginEnd = 8.dp() }
        }
        val fetchBtn = pillButton("Update") {
            val q = cityInput.text.toString()
            Toast.makeText(this, "Fetching weather for $q…", Toast.LENGTH_SHORT).show()
            WeatherFetcher.resolveCityAndFetchAsync(this, q) { res ->
                runOnUiThread {
                    res.onSuccess { msg ->
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        refreshUi()
                    }.onFailure { err ->
                        Toast.makeText(this, err.message ?: "Weather fetch failed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        cityRow.addView(cityInput); cityRow.addView(fetchBtn)
        col.addView(cityRow)

        weatherPreviewBtn = pillButton("Test Rain / Snow Effect") {
            updateCfg { it.copy(forceWeatherPreview = !it.forceWeatherPreview) }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = 16.dp() }
        }
        col.addView(weatherPreviewBtn)

        // FPS Cap
        col.addView(sectionLabel("Frame Rate Cap (auto-freezes to 0 fps on Battery Saver)"))
        val fpsRow = rowLayout(16.dp())
        val fps60 = pillButton("60 fps (Silky)") { updateCfg { it.copy(fpsCap = 60) } }
        val fps30 = pillButton("30 fps (Ultra-Lean)") { updateCfg { it.copy(fpsCap = 30) } }
        fpsRow.addView(fps60); fpsRow.addView(fps30)
        col.addView(fpsRow)
        fpsButtons = listOf(60 to fps60, 30 to fps30)

        // OnePlus OxygenOS 16 Helper
        col.addView(sectionLabel("OnePlus OxygenOS 16 Helper"))
        col.addView(actionButton("OxygenOS Battery Settings (Set Unrestricted)", primary = false) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            runCatching { startActivity(intent) }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = 8.dp()
        })

        col.addView(TextView(this).apply {
            text = "Tap the home-screen widget anytime to pop open the 60fps interactive Arch, or pick your Gallery photo above for an always-live home screen."
            textSize = 12f
            setTextColor(Color.parseColor("#7D859E"))
            setPadding(0, 2.dp(), 0, 0)
        })

        setContentView(root)
        refreshUi()
    }

    @Suppress("DEPRECATION")
    private fun launchPhotoPicker() {
        val pickIntent = Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }
        val fallback = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching { startActivityForResult(pickIntent, REQ_PICK_BG) }
            .onFailure { runCatching { startActivityForResult(fallback, REQ_PICK_BG) } }
    }

    @Deprecated("Pure Activity photo picker callback without AndroidX ActivityResult bloat")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_BG && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            Toast.makeText(this, "Applying your wallpaper photo…", Toast.LENGTH_SHORT).show()
            ioExecutor.execute {
                val ok = HalcyonStore.saveCustomBackground(this, uri)
                runOnUiThread {
                    if (ok) {
                        Toast.makeText(this, "Wallpaper photo set! Tap 'Set Always-Live Home Screen'", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Could not load that image", Toast.LENGTH_SHORT).show()
                    }
                    refreshUi()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        previewView.setActive(true)
        refreshUi()
    }

    override fun onPause() {
        previewView.setActive(false)
        super.onPause()
    }

    private fun updateCfg(block: (HalcyonConfig) -> HalcyonConfig) {
        HalcyonStore.update(this, block)
        ArchPortalWidgetProvider.requestRefresh(this)
        refreshUi()
    }

    private fun refreshUi() {
        val cfg = HalcyonStore.load(this)
        val activeWorld = HalcyonLogic.resolveWorld(cfg.worldMode, HalcyonLogic.currentHourOfDay())
        val audioMgr = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val musicText = if (audioMgr?.isMusicActive == true) "♫ Music active" else "♫ Auto music sync ready"
        statusText.text = "${HalcyonStore.worldName(activeWorld)} · ${cfg.city} (${cfg.weatherLabel}) · $musicText"

        stylePill(pickBgBtn, cfg.hasCustomBg)
        pickBgBtn.text = if (cfg.hasCustomBg) "Change Photo ✓" else "Pick Wallpaper Photo"
        stylePill(clearBgBtn, !cfg.hasCustomBg)

        for ((id, btn) in worldButtons) stylePill(btn, cfg.worldMode == id)
        for ((f, btn) in finishButtons) stylePill(btn, cfg.finish == f)
        for ((fps, btn) in fpsButtons) stylePill(btn, cfg.fpsCap == fps)
        stylePill(weatherPreviewBtn, cfg.forceWeatherPreview)
        weatherPreviewBtn.text = if (cfg.forceWeatherPreview) "Weather Effect Preview: ON" else "Preview Weather Effect"
    }

    companion object {
        private const val REQ_PICK_BG = 701
    }

    private fun sectionLabel(text: String): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.parseColor("#8F97B0"))
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
    }

    private fun rowLayout(bottomMarginPx: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = bottomMarginPx }
    }

    private fun actionButton(label: String, primary: Boolean, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(if (primary) Color.parseColor("#0F111A") else Color.parseColor("#EEF1F8"))
            background = roundedBg(
                if (primary) Color.parseColor("#F4D4A8") else Color.parseColor("#1D2234"),
                14 * dp,
                if (primary) null else Color.parseColor("#343C58"),
            )
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, (46 * dp).toInt())
            setOnClickListener { onClick() }
        }
    }

    private fun pillButton(label: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * dp).toInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun stylePill(btn: Button, selected: Boolean) {
        val dp = resources.displayMetrics.density
        btn.setTextColor(if (selected) Color.parseColor("#0F111A") else Color.parseColor("#D8DDEA"))
        btn.background = roundedBg(
            if (selected) Color.parseColor("#F4D4A8") else Color.parseColor("#191D2D"),
            12 * dp,
            if (selected) null else Color.parseColor("#2E354D"),
        )
    }

    private fun roundedBg(fill: Int, radiusPx: Float, strokeColor: Int?): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (strokeColor != null) setStroke(2, strokeColor)
        }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }

    /** Embedded live interactive preview view sharing the exact same HalcyonArchRenderer. */
    private class LiveArchPreviewView(ctx: Context) : View(ctx) {
        private val renderer = HalcyonArchRenderer(ctx)
        private var active = false
        private var lastNanos = 0L

        private val ticker = object : Runnable {
            override fun run() {
                if (!active) return
                invalidate()
                postDelayed(this, 16L)
            }
        }

        fun setActive(on: Boolean) {
            active = on
            removeCallbacks(ticker)
            if (on) {
                lastNanos = System.nanoTime()
                post(ticker)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val now = System.nanoTime()
            val dt = if (lastNanos == 0L) 0f else (now - lastNanos) / 1_000_000_000f
            lastNanos = now
            // Center arch cleanly inside the preview card while reflecting finish/world/weather changes
            val cfg = HalcyonStore.load(context).copy(archCenterY = 0.50f, archWidthFrac = 0.62f)
            renderer.render(canvas, width, height, dt, cfg)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                renderer.handleScreenTap(event.x, event.y)
                performClick()
                return true
            }
            return event.actionMasked == MotionEvent.ACTION_DOWN
        }

        override fun performClick(): Boolean = super.performClick()

        override fun onDetachedFromWindow() {
            setActive(false)
            renderer.release()
            super.onDetachedFromWindow()
        }
    }
}
