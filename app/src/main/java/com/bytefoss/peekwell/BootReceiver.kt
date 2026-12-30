package com.bytefoss.peekwell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Starts motion watching when the TV boots, and again once Peekwell has updated itself (which stops it). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            MotionService.syncService(ctx, false)
        } catch (e: IllegalStateException) {
            // a phone may refuse a background start (ForegroundServiceStartNotAllowedException, after an update
            // installed from adb or a store): alerts start the next time Peekwell is opened, rather than a crash now
            Log.w("peekwell", "couldn't start alerts in the background: $e")
        }
    }
}
