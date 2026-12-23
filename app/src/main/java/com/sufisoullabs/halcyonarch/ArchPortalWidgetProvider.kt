package com.sufisoullabs.halcyonarch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import java.util.concurrent.Executors

/**
 * True Standalone Living Museum Arch Widget (0.0% app CPU while animating, keeps user's wallpaper).
 *
 * Uses the OnePlus/ColorOS-proven ViewFlipper + read-only ContentProvider pattern:
 *   1. Bakes a calm 28-frame WebP loop of the active Halcyon world, solar daylight grading,
 *      rippling mirror lake, wish lanterns, and live weather on a background thread.
 *   2. Hands content:// URIs to ViewFlipper (autoStart=true, 130ms/frame) so OxygenOS Launcher
 *      animates the widget at 0% app CPU and pauses automatically when offscreen.
 *   3. Tapping either sky or lake launches ArchPlayActivity with FLAG_ACTIVITY_NO_ANIMATION so
 *      the 60fps interactive Arch springs directly out of the widget's exact screen bounds.
 *   4. Guards against ColorOS 16's repeated onAppWidgetOptionsChanged callbacks via signature dedup.
 */
class ArchPortalWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        val pending = goAsync()
        executor.execute {
            try {
                pushToWidgets(context.applicationContext, appWidgetIds, WidgetBurst.NONE, force = true)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        // ColorOS / OxygenOS 16 re-fires onAppWidgetOptionsChanged after every updateAppWidget:
        // only push if the rendered signature actually changed (prevents infinite redraw loops).
        val pending = goAsync()
        executor.execute {
            try {
                pushToWidgets(context.applicationContext, intArrayOf(appWidgetId), WidgetBurst.NONE, force = false)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        lastPushedSignature = null
        FrameProvider.rootDir(context.applicationContext).deleteRecursively()
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()

        @Volatile
        private var lastPushedSignature: String? = null

        fun requestRefresh(context: Context, burst: WidgetBurst = WidgetBurst.NONE) {
            val appCtx = context.applicationContext
            executor.execute {
                runCatching { pushAllWidgets(appCtx, burst, force = true) }
            }
        }

        private fun pushAllWidgets(context: Context, burst: WidgetBurst, force: Boolean) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, ArchPortalWidgetProvider::class.java))
            if (ids.isEmpty()) return
            pushToWidgets(context, ids, burst, force)
        }

        private fun pushToWidgets(context: Context, appWidgetIds: IntArray, burst: WidgetBurst, force: Boolean) {
            val mgr = AppWidgetManager.getInstance(context)
            val cfg = HalcyonStore.load(context)
            val primaryId = appWidgetIds.firstOrNull() ?: return
            val opts = mgr.getAppWidgetOptions(primaryId)
            val wDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).takeIf { it > 40 } ?: 340
            val hDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 40 } ?: 280

            val loop = ArchWidgetRenderer.bakeIfNeeded(context, cfg, wDp = wDp, hDp = hDp, burst = burst, force = false)
            if (!force && lastPushedSignature == loop.signature) return

            val views = RemoteViews(context.packageName, R.layout.widget_arch_portal)
            views.setViewVisibility(R.id.arch_fallback, View.GONE)
            views.setViewVisibility(R.id.arch_flipper, View.VISIBLE)
            views.removeAllViews(R.id.arch_flipper)
            for (i in 0 until loop.frameCount) {
                val frame = RemoteViews(context.packageName, R.layout.widget_arch_frame)
                frame.setImageViewUri(R.id.arch_frame_img, FrameProvider.frameUri(context, loop.version, i))
                views.addView(R.id.arch_flipper, frame)
            }
            views.setInt(R.id.arch_flipper, "setFlipInterval", ArchWidgetRenderer.FRAME_INTERVAL_MS)
            views.setOnClickPendingIntent(R.id.zone_sky, playPopupIntent(context, ArchPlayActivity.ZONE_SKY, 201))
            views.setOnClickPendingIntent(R.id.zone_lake, playPopupIntent(context, ArchPlayActivity.ZONE_LAKE, 202))

            for (id in appWidgetIds) {
                mgr.updateAppWidget(id, views)
            }
            lastPushedSignature = loop.signature
        }

        private fun playPopupIntent(ctx: Context, zone: String, reqCode: Int): PendingIntent {
            val intent = Intent(ctx, ArchPlayActivity::class.java).apply {
                putExtra(ArchPlayActivity.EXTRA_START_ZONE, zone)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
            return PendingIntent.getActivity(
                ctx,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
