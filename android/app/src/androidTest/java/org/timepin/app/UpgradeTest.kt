package org.timepin.app

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.test.InstrumentationTestCase
import org.json.JSONArray
import java.time.LocalDate

@Suppress("DEPRECATION")
class UpgradeTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val book = Book("mobile-9bf0d024-d2ee-47e9-826f-3ea02809ade4", "升级验收", "#336699")
    private val key = "upgrade-event"
    private val prefs get() = ctx.getSharedPreferences("qaUpgrade", 0)

    // Only use on the disposable, signed QA build. Install the next APK between methods.
    fun testSeed() {
        check(ctx.packageName.endsWith(".qa") && !prefs.contains("ids"))
        val db = Store.get(ctx)
        check(db.rows().book(book.id) == null)
        db.rows().save(book)
        val day = LocalDate.now()
        val event = obj("title" to "旧版夜班", "span" to Span("date", day.toString(), day.plusDays(1).toString()).json())
        requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
            "operationId" to uid(), "eventId" to key, "event" to event)))
        lateinit var host: AppWidgetHost
        instrumentation.runOnMainSync { host = AppWidgetHost(ctx, 12149) }
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = listOf(MonthWidget::class.java, AgendaWidget::class.java).map { provider ->
            val id = host.allocateAppWidgetId()
            assertTrue(mgr.bindAppWidgetIdIfAllowed(id, ComponentName(ctx, provider)))
            Store.io.submit { DeviceCommands(ctx).run("widgets.update", obj("widgetId" to id, "calendarIds" to JSONArray(listOf(book.id)))) }.get()
            assertEquals(setOf(book.id), Widgets.selected(ctx, id))
            id
        }
        assertTrue(prefs.edit().putString("ids", ids.joinToString(",")).putString("row", db.rows().entry(book.id, key)!!.toString()).commit())
    }

    fun testAfterUpgrade() {
        check(ctx.packageName.endsWith(".qa"))
        val db = Store.get(ctx)
        assertEquals(book.name, db.rows().book(book.id)!!.name)
        assertEquals(prefs.getString("row", null), db.rows().entry(book.id, key)!!.toString())
        val ids = prefs.getString("ids", null)!!.split(",").map(String::toInt)
        val manager = AppWidgetManager.getInstance(ctx)
        for ((index, provider) in listOf(MonthWidget::class.java, AgendaWidget::class.java).withIndex()) {
            val id = ids[index]
            assertEquals(ComponentName(ctx, provider), manager.getAppWidgetInfo(id).provider)
            assertEquals(setOf(book.id), Widgets.selected(ctx, id))
        }
    }
}
