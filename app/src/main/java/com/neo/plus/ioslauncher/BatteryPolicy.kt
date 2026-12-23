package com.neo.plus.ioslauncher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Owner-selected battery policy. This stores the user's choice and never changes Android's
 * system Battery Saver setting behind their back.
 *
 * Modes:
 *  - pause_all: user asks NEO PLUS not to start optional background work
 *  - run_all: do not apply NEO PLUS battery restrictions
 *  - restrict: apply only the owner-selected restrictions (selection UI is a follow-up)
 *  - smart: ask at 30%, warn again below 15%, and preserve the chosen mode
 */
object BatteryPolicy {
    const val PAUSE_ALL = "pause_all"
    const val RUN_ALL = "run_all"
    const val RESTRICT = "restrict"
    const val SMART = "smart"
    private const val PREF = "neo_battery_policy"
    private const val CHANNEL = "neo_battery_choices"
    private const val NOTIFICATION_ID = 4810

    fun mode(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString("mode", SMART) ?: SMART

    fun setMode(ctx: Context, value: String) {
        if (value !in setOf(PAUSE_ALL, RUN_ALL, RESTRICT, SMART)) return
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString("mode", value).putBoolean("owner_selected", true).apply()
        // Apply only NEO PLUS's own policy. Android's global Battery Saver is never changed here.
        when (value) {
            PAUSE_ALL -> {
                Proactive.setEnabled(ctx, false)
                try { OrbService.stop(ctx) } catch (_: Exception) { }
                // Explicit Pause All also asks each currently active assistant task to stop.
                try { TaskLog.visible().filter { it.active }.forEach { it.stop() } } catch (_: Exception) { }
            }
            RUN_ALL, SMART, RESTRICT -> Proactive.setEnabled(ctx, true)
        }
        val message = when (value) {
            PAUSE_ALL -> "Pause All selected. NEO PLUS voice and proactive checks are paused; active tasks received stop requests."
            RUN_ALL -> "Run All selected. NEO PLUS proactive checks are enabled. Open the launcher to resume microphone listening."
            RESTRICT -> "Restrict selected. Per-app and per-action restriction controls are not yet available in this build."
            else -> "Smart Management selected. NEO PLUS will ask before applying optional restrictions."
        }
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID + 1, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("NEO PLUS battery mode")
                .setContentText(message)
                .setAutoCancel(true).build())
        } catch (_: Exception) { }
    }

    fun shouldAsk(ctx: Context, percent: Int): Boolean =
        mode(ctx) == SMART && percent <= 30

    fun showChoice(ctx: Context, percent: Int, critical: Boolean) {
        val app = ctx.applicationContext
        try {
            val nm = app.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Battery management", NotificationManager.IMPORTANCE_HIGH))
            }
            val title = if (critical) "Battery critically low: $percent%" else "Battery at $percent% — choose NEO PLUS mode"
            val body = if (critical) "Choose how NEO PLUS should handle background work. Plug in your charger soon."
                else "Would you like to pause work, run everything, restrict selected actions, or let Smart Management decide?"
            val builder = NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .addAction(0, "Pause All", action(app, PAUSE_ALL, 1))
                .addAction(0, "Run All", action(app, RUN_ALL, 2))
                .addAction(0, "Restrict", action(app, RESTRICT, 3))
                .addAction(0, "Smart", action(app, SMART, 4))
            nm.notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) { }
    }

    private fun action(ctx: Context, mode: String, request: Int): PendingIntent {
        val intent = Intent(ctx, BatteryModeReceiver::class.java)
            .setAction("com.neo.plus.ioslauncher.BATTERY_MODE")
            .putExtra("mode", mode)
        return PendingIntent.getBroadcast(ctx, request, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

class BatteryModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val selected = intent?.getStringExtra("mode") ?: return
        BatteryPolicy.setMode(context, selected)
        try {
            context.getSystemService(NotificationManager::class.java).cancel(4810)
        } catch (_: Exception) { }
    }
}
