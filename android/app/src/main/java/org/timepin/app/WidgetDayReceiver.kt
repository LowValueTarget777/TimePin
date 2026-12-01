package org.timepin.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.ZonedDateTime

class WidgetDayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val force = when (intent.action) {
            Intent.ACTION_LOCALE_CHANGED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> true
            MIDNIGHT, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> false
            else -> return
        }
        // Re-arm before waiting for Room work (the same executor also processes sync).
        val widgets = schedule(context)
        if (widgets.isEmpty()) return
        val pending = goAsync()
        Store.io.execute {
            try {
                Widgets.reconcile(context, force, widgets)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        internal const val MIDNIGHT = "org.timepin.WIDGET_MIDNIGHT"

        internal fun nextMidnight(now: ZonedDateTime): Long =
            now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toEpochMilli()

        @Synchronized
        internal fun schedule(c: Context, keepPending: Boolean = false): Map<Int, String> {
            val widgets = Widgets.installed(c)
            val alarms = c.getSystemService(AlarmManager::class.java)
            val intent = Intent(c, WidgetDayReceiver::class.java).setAction(MIDNIGHT)
            val pending = PendingIntent.getBroadcast(c, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
            if (widgets.isEmpty()) {
                if (pending != null) {
                    alarms.cancel(pending)
                    pending.cancel()
                }
                return widgets
            }
            // A host callback updating one widget must not replace an overnight tick still
            // waiting for the phone to wake: the other widgets need that delivery as well.
            if (pending != null && keepPending) return widgets
            val tick = pending ?: PendingIntent.getBroadcast(c, 0, intent, PendingIntent.FLAG_IMMUTABLE)

            // The launcher only needs a fresh frame when the phone is awake.
            val at = nextMidnight(ZonedDateTime.now())
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                try {
                    alarms.setExact(AlarmManager.RTC, at, tick)
                    return widgets
                } catch (_: SecurityException) {
                    // Exact-alarm access can change between the check and the call.
                }
            }
            alarms.setWindow(AlarmManager.RTC, at, 10 * 60_000L, tick)
            return widgets
        }
    }
}
