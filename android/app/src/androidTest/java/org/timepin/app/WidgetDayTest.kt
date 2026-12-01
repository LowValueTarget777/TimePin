package org.timepin.app

import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.test.InstrumentationTestCase
import java.time.Instant
import java.time.YearMonth
import java.time.ZonedDateTime

class WidgetDayTest : InstrumentationTestCase() {
    fun testNextLocalDay() {
        fun checkNext(now: String, expected: String) {
            assertEquals(Instant.parse(expected).toEpochMilli(), WidgetDayReceiver.nextMidnight(ZonedDateTime.parse(now)))
        }
        checkNext("2026-12-31T23:59:59+08:00[Asia/Shanghai]", "2026-12-31T16:00:00Z")
        checkNext("2026-03-08T00:00-05:00[America/New_York]", "2026-03-09T04:00:00Z")
        checkNext("2026-11-01T00:00-04:00[America/New_York]", "2026-11-02T05:00:00Z")
        checkNext("2011-12-29T23:59:59-10:00[Pacific/Apia]", "2011-12-30T10:00:00Z")
    }

    fun testFollowingAndBrowsedMonths() {
        val ctx = instrumentation.targetContext
        check(ctx.packageName.endsWith(".qa"))
        val prefs = ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE)
        val id = -10029
        val december = YearMonth.of(2026, 12)
        val january = december.plusMonths(1)
        val november = december.minusMonths(1)
        try {
            assertEquals(december, Widgets.displayedMonth(ctx, id, december))
            assertEquals(january, Widgets.displayedMonth(ctx, id, january))
            prefs.edit().putInt("offset-" + id, -1).apply()
            assertEquals(november, Widgets.displayedMonth(ctx, id, december))
            assertFalse(prefs.contains("offset-" + id))
            assertEquals(november, Widgets.displayedMonth(ctx, id, january))
            Widgets.move(ctx, id, 1, january)
            assertEquals(december, Widgets.displayedMonth(ctx, id, january))
            Widgets.move(ctx, id, 1, january)
            assertEquals(january.plusMonths(1), Widgets.displayedMonth(ctx, id, january.plusMonths(1)))
        } finally {
            Widgets.drop(ctx, id)
        }
    }

    fun testSharedMidnightAlarmLifecycle() {
        val ctx = instrumentation.targetContext
        check(ctx.packageName.endsWith(".qa"))
        val host = AppWidgetHost(ctx, 54291)
        val manager = AppWidgetManager.getInstance(ctx)
        fun token(): PendingIntent? = PendingIntent.getBroadcast(ctx, 0,
            Intent(ctx, WidgetDayReceiver::class.java).setAction(WidgetDayReceiver.MIDNIGHT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            val month = host.allocateAppWidgetId()
            assertTrue(manager.bindAppWidgetIdIfAllowed(month, ComponentName(ctx, MonthWidget::class.java)))
            assertTrue(WidgetDayReceiver.schedule(ctx).containsKey(month))
            val first = token()
            assertNotNull(first)
            val agenda = host.allocateAppWidgetId()
            assertTrue(manager.bindAppWidgetIdIfAllowed(agenda, ComponentName(ctx, AgendaWidget::class.java)))
            WidgetDayReceiver.schedule(ctx)
            assertEquals(first, token())
            host.deleteAppWidgetId(month)
            assertTrue(WidgetDayReceiver.schedule(ctx).containsKey(agenda))
            assertEquals(first, token())
        } finally {
            host.deleteHost()
            WidgetDayReceiver.schedule(ctx)
        }
        assertEquals(Widgets.installed(ctx).isNotEmpty(), token() != null)
    }
}
