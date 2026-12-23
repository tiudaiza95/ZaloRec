package com.zalorec.android.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.zalorec.android.R
import com.zalorec.android.ui.ResumeActivity
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PermissionHelper

class ZaloRecWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PauseAction.PAUSE.name, PauseAction.WAIT.name -> {
                // A launcher can keep an old RemoteViews across process death or a second tap.
                if (acceptsWidgetPause(intent.action, PermissionHelper.pauseMode(context))) {
                    PermissionHelper.pauseForBanking(context)
                } else {
                    refresh(context)
                }
            }
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        fun refresh(context: Context) {
            val app = context.applicationContext
            val manager = app.getSystemService(AppWidgetManager::class.java) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, ZaloRecWidget::class.java))
            if (ids.isEmpty()) return
            val mode = PermissionHelper.pauseMode(app)
            val views = RemoteViews(app.packageName, R.layout.widget_zalorec).apply {
                val button = R.id.widgetToggle
                val (label, background, color) = mode.widgetStyle()
                setTextViewText(button, app.getString(label))
                setInt(button, "setBackgroundResource", background)
                setTextColor(button, app.getColor(color))
                setOnClickPendingIntent(button, clickIntent(app, mode.action))
            }
            manager.updateAppWidget(ids, views)
        }

        private fun clickIntent(context: Context, action: PauseAction): PendingIntent = when (action) {
            PauseAction.PAUSE, PauseAction.WAIT -> {
                val intent = Intent(context, ZaloRecWidget::class.java)
                    .setAction(action.name)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                PendingIntent.getBroadcast(context, 32, intent, PendingIntent.FLAG_IMMUTABLE)
            }
            PauseAction.RESUME, PauseAction.REVIEW -> {
                val intent = Intent(context, ResumeActivity::class.java)
                    .setAction(action.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                PendingIntent.getActivity(context, 32, intent, PendingIntent.FLAG_IMMUTABLE)
            }
        }
    }
}

internal fun acceptsWidgetPause(requested: String?, current: PauseMode): Boolean =
    requested == PauseAction.PAUSE.name && current.action == PauseAction.PAUSE

internal data class WidgetStyle(
    @param:StringRes val label: Int, @param:DrawableRes val background: Int, @param:ColorRes val color: Int
)

internal fun PauseMode.widgetStyle() = when (this) {
    PauseMode.ON -> WidgetStyle(R.string.widget_on, R.drawable.widget_on, R.color.status_ready_fg)
    PauseMode.OFF -> WidgetStyle(R.string.widget_off, R.drawable.widget_idle, R.color.brand_blue_dark)
    PauseMode.SETUP -> WidgetStyle(R.string.widget_setup, R.drawable.widget_idle, R.color.brand_blue_dark)
    PauseMode.STOPPING -> WidgetStyle(R.string.widget_stopping, R.drawable.widget_warning, R.color.status_warn_fg)
    PauseMode.INACTIVE -> WidgetStyle(R.string.widget_inactive, R.drawable.widget_warning, R.color.status_warn_fg)
    PauseMode.CHECK_SETTINGS -> WidgetStyle(R.string.widget_check, R.drawable.widget_warning, R.color.status_warn_fg)
}
