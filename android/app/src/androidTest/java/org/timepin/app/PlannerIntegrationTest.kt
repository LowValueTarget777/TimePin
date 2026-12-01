package org.timepin.app

import android.app.NotificationManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.ViewGroup
import android.widget.TextView
import java.time.*
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray

@Suppress("DEPRECATION")
class PlannerIntegrationTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private fun <T> ui(fn: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(fn)) }
        return result.get().getOrThrow()
    }
    fun testWeekAndSelectedDayOnHost() {
        val db=Store.get(ctx)
        val book=Book("mobile-"+uid(),"组件验收","#376567")
        val date=LocalDate.now().plusDays(17)
        val host=ui { AppWidgetHost(ctx,10423) }
        val manager=AppWidgetManager.getInstance(ctx)
        db.rows().save(book)
        try {
            for ((i,day) in listOf(date,date.plusDays(2)).withIndex()) {
                requireOk(Commands(db).run(book,obj("v" to 1,"op" to "event.create","calendarId" to book.id,
                    "operationId" to uid(),"eventId" to uid(),"event" to obj("title" to "班次$i",
                    "span" to Span("date",day.toString(),day.plusDays(1).toString()).json()))))
            }
            ui { host.startListening() }
            for ((provider,mode) in listOf(MonthWidget::class.java to "week", AgendaWidget::class.java to "day")) {
                val id=ui {host.allocateAppWidgetId()}
                assertTrue(manager.bindAppWidgetIdIfAllowed(id,ComponentName(ctx,provider)))
                manager.updateAppWidgetOptions(id, Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,320)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,240)
                })
                Store.io.submit { DeviceCommands(ctx).run("widgets.update",obj("widgetId" to id,"calendarIds" to JSONArray(listOf(book.id)),
                    "view" to mode,"date" to date.toString())) }.get()
                val view=ui {host.createView(ctx,id,manager.getAppWidgetInfo(id))}
                val expected=if(mode=="week") "周历" else "当日日程"
                for (attempt in 1..50) {
                    if (ui {view.findViewById<TextView>(R.id.heading)?.text?.toString()} == expected) break
                    Thread.sleep(100)
                }
                ui {
                    assertEquals(expected,view.findViewById<TextView>(R.id.heading).text.toString())
                    val items=view.findViewById<ViewGroup>(R.id.items)
                    if(mode=="day") {
                        assertEquals(1,items.childCount)
                        assertEquals("班次0",items.getChildAt(0).findViewById<TextView>(R.id.line).text.toString())
                    } else {
                        assertEquals(2,items.childCount)
                        assertNotNull(items.getChildAt(1).findViewById<TextView>(R.id.d6))
                    }
                }
                assertEquals(setOf(book.id),Widgets.selected(ctx,id))
                ui {host.deleteAppWidgetId(id)}
            }
        } finally {
            ui { host.stopListening();host.deleteHost() }
            DeviceCommands(ctx).run("calendar.delete",obj("calendarId" to book.id,"operationId" to uid()))
        }
    }

    fun testSummaryAndMultipleReminders() {
        val db=Store.get(ctx)
        val book=Book("mobile-"+uid(),"提醒验收","#336699")
        val manager=ctx.getSystemService(NotificationManager::class.java)
        val original=Reminders.options(ctx,null)
        require(Account.read(ctx)==null)
        val zone=ZoneId.systemDefault()
        val now=ZonedDateTime.now(zone).withHour(12).withMinute(0).withSecond(0).withNano(0)
        val start=now.plusMinutes(20)
        db.rows().save(book)
        try {
            for ((index,name) in listOf("我的测试班","其他人的班","无提醒").withIndex()) {
                val e=obj("title" to name,"span" to Span("timed",stamp(start),stamp(start.plusHours(1)),zone.id).json(),
                    "participants" to JSONArray(listOf(if(index==1) "other" else "local")),
                    "reminderMinutes" to JSONArray(if(index==2) emptyList<Int>() else listOf(20,10)))
                requireOk(Commands(db).run(book,obj("op" to "event.create","v" to 1,"calendarId" to book.id,"eventId" to uid(),"operationId" to uid(),"event" to e)))
            }
            Reminders.configure(ctx,on=true,excluded=db.accountBooks(ctx).filter{it.id!=book.id}.map{it.id}.toSet())
            Reminders.acceptOptions(ctx,null,Reminders.Options(true,"12:00").json())
            Store.io.submit {
                val ms=now.toInstant().toEpochMilli()
                ctx.getSharedPreferences("reminders",0).edit().putLong("checked",ms-1000).commit()
                Reminders.reschedule(ctx,ms)
            }.get()
            fun titles()=manager.activeNotifications.map {it.notification.extras.getString("android.title")}
            assertTrue(titles().containsAll(listOf("今日日程 · 2 项","我的测试班")))
            assertFalse(titles().any{it=="其他人的班" || it=="无提醒"})
            manager.cancelAll()
            Store.io.submit { Reminders.reschedule(ctx,now.plusMinutes(10).toInstant().toEpochMilli()) }.get()
            assertTrue(titles().contains("我的测试班"))
        } finally {
            Reminders.configure(ctx,on=false,excluded=emptySet()); Reminders.acceptOptions(ctx,null,original.json())
            DeviceCommands(ctx).run("calendar.delete",obj("calendarId" to book.id,"operationId" to uid()))
        }
    }

    fun testImageToDraftAndAvailability() {
        val args=(instrumentation as InstrumentationTestRunner).arguments
        val server=requireNotNull(args.getString("serverUrl"))
        val name="scan"+uid().take(8)
        val client=request(server,"/api/v1/register",obj("name" to name,"password" to uid()),calendarServer=true)
        val state=request(server,"/api/v1/state",cookie=client.cookie,calendarServer=true).body
        val user=state.getJSONObject("user").getString("id")
        val calendar=state.getJSONArray("calendars").getJSONObject(0).getString("id")
        val a=Account(server,user,client.cookie)
        val date=LocalDate.of(2026,11,19)
        val pic=CalendarMedia.availabilityImage(setOf(date,date.plusDays(2)))
        val id=uid()
        try {
            val uri=CalendarMedia.cameraUri(ctx,id)
            ctx.contentResolver.openOutputStream(uri)!!.use { assertTrue(pic.compress(Bitmap.CompressFormat.JPEG,90,it)) }
            val decoded=CalendarMedia.readImage(ctx,uri)
            assertTrue(decoded.width>=600)
            val events=CalendarMedia.scan(ctx,decoded,calendar,date,a,false)
            assertEquals("早班",events.getJSONObject(0).getString("title"))
            val reply=a.api("commands",obj("v" to 1,"op" to "event.query","calendarId" to calendar,
                "window" to obj("start" to date.toString(),"end" to date.plusDays(1).toString(),"zone" to "UTC")))
            assertEquals(0,reply.getJSONArray("occurrences").length())
            decoded.recycle()
        } finally { CalendarMedia.clearCamera(ctx,id); pic.recycle() }
    }
}
