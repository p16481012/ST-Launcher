package app.tavernbridge.launcher.entry

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import app.tavernbridge.launcher.R
import app.tavernbridge.launcher.identity.AppIdentity
import app.tavernbridge.launcher.identity.AppIdentityManager

class LauncherWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        val identity = AppIdentityManager.current(context)
        appWidgetIds.forEach { id -> manager.updateAppWidget(id, widgetViews(context, id, identity)) }
    }

    companion object {
        internal fun widgetViews(context: Context, id: Int, identity: AppIdentity): RemoteViews =
            RemoteViews(context.packageName, R.layout.launcher_widget).also { views ->
                views.setImageViewResource(R.id.widget_icon, identity.iconRes)
                views.setTextViewText(R.id.widget_title, identity.displayName(context))
                listOf(
                    R.id.widget_start to LauncherEntryAction.START,
                    R.id.widget_stop to LauncherEntryAction.STOP,
                    R.id.widget_open to LauncherEntryAction.OPEN,
                ).forEach { (viewId, action) ->
                    views.setTextViewText(viewId, action.label(context, identity))
                    views.setOnClickPendingIntent(viewId, LauncherEntryIntents.pendingIntent(context, action, "widget-$id"))
                }
            }

        internal fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, LauncherWidgetProvider::class.java))
            if (ids.isNotEmpty()) LauncherWidgetProvider().onUpdate(context, manager, ids)
        }
    }
}
