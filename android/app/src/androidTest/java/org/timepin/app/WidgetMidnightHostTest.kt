package org.timepin.app

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class WidgetMidnightHostTest : InstrumentationTestCase() {
    // Set an isolated emulator to 23:59:30 and supply -e widgetMidnightDate YYYY-MM-DD.
    // Nothing changes the device clock or directly requests a render in this test.
    fun testWidgetsAdvanceAtLocalMidnight() {
        val args = (instrumentation as InstrumentationTestRunner).arguments
        val start = args.getString("widgetMidnightDate")?.let(LocalDate::parse) ?: return
        val now = ZonedDateTime.now()
        val next = start.plusDays(1)
        val untilMidnight = Duration.between(now, next.atStartOfDay(now.zone)).toMillis()
        check(now.toLocalDate() == start && untilMidnight in 5_000..90_000) {
            "Set the isolated emulator to just before midnight on $start (device is $now)"
        }
        val ctx = instrumentation.targetContext
        check(ctx.packageName.endsWith(".qa"))
        val manager = AppWidgetManager.getInstance(ctx)
        val host = ui { AppWidgetHost(ctx, 8174) }
        val ids = mutableListOf<Int>()
        val db = Store.get(ctx)
        val book = Book("mobile-" + uid(), "跨日组件验收", "#48B0F4")
        db.rows().save(book)
        try {
            for ((day, title) in listOf(start to "月末班", next to "次日班")) {
                val span = obj("kind" to "date", "start" to day.toString(), "end" to day.plusDays(1).toString())
                requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
                    "operationId" to uid(), "eventId" to uid(), "event" to obj("title" to title, "span" to span))))
            }
            ui { host.startListening() }
            val options = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 360)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 360)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 400)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 400)
            }
            fun bind(provider: Class<*>): AppWidgetHostView {
                val id = ui { host.allocateAppWidgetId() }
                ids.add(id)
                Widgets.save(ctx, id, setOf(book.id))
                assertTrue("Grant the QA package appwidget binding", manager.bindAppWidgetIdIfAllowed(
                    id, ComponentName(ctx, provider), options))
                return ui { host.createView(ctx, id, manager.getAppWidgetInfo(id)) }
            }
            val month = bind(MonthWidget::class.java)
            val agenda = bind(AgendaWidget::class.java)
            fun contents(day: LocalDate): Boolean {
                val end = day.plusDays(6)
                val monthLabel = month.findViewById<TextView>(R.id.heading)?.text?.toString()
                val agendaRange = agenda.findViewById<TextView>(R.id.widget_subtitle)?.text?.toString()
                val agendaLabels = descriptions(agenda)
                val eventLabelsMatch = if (day == start) {
                    "今天，月末班，全天" in agendaLabels && "明天，次日班，全天" in agendaLabels
                } else {
                    "今天，次日班，全天" in agendaLabels && agendaLabels.none { "月末班" in it }
                }
                return monthLabel == "${day.monthValue}月" && eventLabelsMatch &&
                    agendaRange == "${day.monthValue}.${day.dayOfMonth} — ${end.monthValue}.${end.dayOfMonth}"
            }
            val beforeDeadline = SystemClock.elapsedRealtime() + untilMidnight - 1000
            await("Initial widget data for $start", beforeDeadline) { contents(start) }
            val originalMarkers = ui { todayMarkers(month) }
            // From here only observe host views. Opening an activity, resizing or asking
            // the provider to redraw could mask a missing midnight alarm.
            val afterDeadline = beforeDeadline + 46_000
            await("Month heading, agenda range and appointments did not advance to $next", afterDeadline) {
                contents(next)
            }
            assertEquals(listOf(start.toString()), originalMarkers)
            assertEquals(listOf(next.toString()), ui { todayMarkers(month) })
        } finally {
            ui { host.stopListening(); host.deleteHost() }
            ids.forEach { Widgets.drop(ctx, it) }
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    private fun descriptions(view: View): List<String> = buildList {
        view.contentDescription?.toString()?.let { add(it) }
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descriptions(view.getChildAt(i)))
    }

    private fun todayMarkers(view: View): List<String> = descriptions(view)
        .filter { it.split('，').getOrNull(1) == "今天" }.map { it.substringBefore('，') }

    private fun await(label: String, deadline: Long, condition: () -> Boolean) {
        do {
            if (ui(condition)) return
            SystemClock.sleep(200)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("$label (device time ${ZonedDateTime.now()})")
    }

    private fun <T> ui(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
}
