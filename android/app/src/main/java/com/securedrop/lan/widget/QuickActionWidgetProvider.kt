package com.securedrop.lan.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.securedrop.lan.MainActivity
import com.securedrop.lan.R

class QuickActionWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_quick_actions)
            views.setOnClickPendingIntent(R.id.widget_btn_send, tabPendingIntent(context, "SEND", 101))
            views.setOnClickPendingIntent(R.id.widget_btn_receive, tabPendingIntent(context, "RECEIVE", 102))
            views.setOnClickPendingIntent(R.id.widget_btn_kiosk, tabPendingIntent(context, "TV_HUB", 103))
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    private fun tabPendingIntent(context: Context, tab: String, reqCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("open_tab", tab)
        }
        return PendingIntent.getActivity(
            context, reqCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
