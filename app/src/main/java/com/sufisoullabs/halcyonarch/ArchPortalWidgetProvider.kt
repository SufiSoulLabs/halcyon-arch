package com.sufisoullabs.halcyonarch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Transparent 2-zone Museum Arch portal spacer widget.
 * Reserves a clean home-screen slot over the Arch so launcher icons never cover it, and
 * forwards taps on the upper half (sky -> meteor) and lower half (lake -> ripple + lantern)
 * straight to the live wallpaper with zero polling and zero battery cost.
 */
class ArchPortalWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_arch_portal)
            views.setOnClickPendingIntent(R.id.zone_sky, tapPendingIntent(context, HalcyonStore.ACTION_SKY_TAP, 101))
            views.setOnClickPendingIntent(R.id.zone_lake, tapPendingIntent(context, HalcyonStore.ACTION_LAKE_TAP, 102))
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            HalcyonStore.ACTION_SKY_TAP -> HalcyonStore.dispatchPortalTap(isSky = true)
            HalcyonStore.ACTION_LAKE_TAP -> HalcyonStore.dispatchPortalTap(isSky = false)
        }
    }

    private fun tapPendingIntent(ctx: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(ctx, ArchPortalWidgetProvider::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            ctx,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
