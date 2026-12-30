package com.bytefoss.peekwell

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.RemoteViews
import androidx.core.widget.RemoteViewsCompat
import java.util.Date

/**
 * The home-screen widget on a phone: a row per camera, which opens it full screen, and buttons for All cameras, Cycle
 * and pausing every camera's alerts for an hour (Resume while they're paused). No live picture: a widget can't play
 * video. Drawn again whenever the cameras, Motion alerts or the pause change (update), and when a pause runs out.
 */
class CameraWidget : AppWidgetProvider() {
    // also after a reboot or a widget newly placed: both need the pause-end alarm set again, as update does
    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) = update(ctx)

    override fun onAppWidgetOptionsChanged(ctx: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        draw(ctx, manager, id)

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        when (intent.action) {
            ACTION_PAUSE -> Cam.pauseAllAlerts(ctx, if (Cam.getPausedUntil(ctx) > 0) 0 else PAUSE_MINUTES)
            ACTION_REDRAW -> update(ctx)
        }
    }

    companion object {
        private const val ACTION_PAUSE = "com.bytefoss.peekwell.widget.PAUSE"
        private const val ACTION_REDRAW = "com.bytefoss.peekwell.widget.REDRAW"
        private const val PAUSE_MINUTES = 60
        // narrower than this, the three buttons show only their icons
        private const val LABELS_MIN_WIDTH = 250

        /** Draws every placed widget again, after a change it shows. Nothing when none is placed, or on a TV. */
        @JvmStatic
        fun update(ctx: Context) {
            val manager = AppWidgetManager.getInstance(ctx) ?: return // none in a unit test, nor on some TVs
            val ids = manager.getAppWidgetIds(ComponentName(ctx, CameraWidget::class.java)) ?: return
            if (ids.isEmpty()) return
            for (id in ids) draw(ctx, manager, id)
            // Pause 1 h comes back once the pause runs out; an inexact alarm needs no permission, a minute late is fine
            val until = Cam.getPausedUntil(ctx)
            if (until > 0 && until != Long.MAX_VALUE) ctx.getSystemService(AlarmManager::class.java)?.set(AlarmManager.RTC, until + 1000, broadcast(ctx, ACTION_REDRAW))
        }

        private fun broadcast(ctx: Context, action: String): PendingIntent = PendingIntent.getBroadcast(ctx, action.hashCode(),
            Intent(ctx, CameraWidget::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /**
         * Live view, in a task of its own (PlayerActivity's taskAffinity): starting it afresh clears only the widget's
         * own earlier view, never the app's task with a camera half edited or a setup being sent.
         */
        private fun openViewer(ctx: Context, request: Int, intent: Intent, flags: Int = PendingIntent.FLAG_IMMUTABLE): PendingIntent =
            PendingIntent.getActivity(ctx, request, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or flags)

        /** The app as the user left it, as its launcher icon opens it. */
        private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        private fun draw(ctx: Context, manager: AppWidgetManager, id: Int) {
            val cams = Cam.loadCameras(ctx)
            val views = RemoteViews(ctx.packageName, R.layout.widget_cameras)
            val hasCameras = cams.isNotEmpty()
            val isAlertsOn = Cam.isAlertsOn(ctx)
            val pausedUntil = Cam.getPausedUntil(ctx)
            val pausedTime = if (pausedUntil > 0) Cam.describePause(ctx, pausedUntil) else ""

            views.setTextViewText(R.id.widget_status, when {
                !hasCameras -> ""
                !isAlertsOn -> "Alerts off"
                pausedUntil == Long.MAX_VALUE -> "Paused"
                pausedUntil > 0 -> "Paused $pausedTime"
                else -> "${cams.size} camera${if (cams.size == 1) "" else "s"}"
            })
            views.setOnClickPendingIntent(R.id.widget_title, openApp(ctx))
            views.setOnClickPendingIntent(R.id.widget_empty, openApp(ctx))

            // the buttons: All cameras and Cycle open those views; the third pauses, or resumes, every camera's alerts
            views.setViewVisibility(R.id.widget_buttons, if (hasCameras) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.widget_all,
                openViewer(ctx, 1, Intent(ctx, PlayerActivity::class.java).putExtra("mode", PlayerActivity.MODE_ALL)))
            views.setOnClickPendingIntent(R.id.widget_cycle,
                openViewer(ctx, 2, Intent(ctx, PlayerActivity::class.java).putExtra("mode", PlayerActivity.MODE_CYCLE)))
            views.setViewVisibility(R.id.widget_pause, if (isAlertsOn) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.widget_pause, broadcast(ctx, ACTION_PAUSE))
            views.setImageViewResource(R.id.widget_pause_icon, if (pausedUntil > 0) R.drawable.ic_alerts else R.drawable.ic_alerts_off)
            views.setTextViewText(R.id.widget_pause_label, if (pausedUntil > 0) "Resume" else "Pause 1 h")
            views.setContentDescription(R.id.widget_pause,
                if (pausedUntil > 0) "Resume alerts, paused $pausedTime" else "Pause alerts for 1 hour")
            views.setContentDescription(R.id.widget_all, "All cameras")
            views.setContentDescription(R.id.widget_cycle, "Cycle")
            val width = manager.getAppWidgetOptions(id)?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, LABELS_MIN_WIDTH) ?: LABELS_MIN_WIDTH
            val isWide = width >= LABELS_MIN_WIDTH
            val labels = if (isWide) View.VISIBLE else View.GONE
            for (label in listOf(R.id.widget_all_label, R.id.widget_cycle_label, R.id.widget_pause_label)) views.setViewVisibility(label, labels)

            // a row per camera, opening it full screen; one paused from the grid says so, by a word or, narrow, an icon
            views.setPendingIntentTemplate(R.id.widget_list,
                openViewer(ctx, 3, Intent(ctx, PlayerActivity::class.java), PendingIntent.FLAG_MUTABLE))
            val rows = RemoteViewsCompat.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1)
            cams.forEachIndexed { i, cam ->
                val row = RemoteViews(ctx.packageName, R.layout.widget_camera_row)
                row.setTextViewText(R.id.widget_row_name, cam.name)
                row.setTextViewText(R.id.widget_row_state, if (cam.isPaused && isWide) "Paused" else "")
                row.setViewVisibility(R.id.widget_row_paused, if (cam.isPaused && !isWide) View.VISIBLE else View.GONE)
                row.setContentDescription(R.id.widget_row, cam.name + if (cam.isPaused) ", paused" else "")
                row.setOnClickFillInIntent(R.id.widget_row, Intent().putExtra("i", i).putExtra("mode", PlayerActivity.MODE_SINGLE))
                rows.addItem(i.toLong(), row) // by place: every change draws all rows again, and two cameras can share a name
            }
            RemoteViewsCompat.setRemoteAdapter(ctx, views, id, R.id.widget_list, rows.build())
            views.setEmptyView(R.id.widget_list, R.id.widget_empty)
            manager.updateAppWidget(id, views)
        }
    }
}
