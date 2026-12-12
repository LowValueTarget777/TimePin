package org.timepin.app

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class FocusWidgetTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private fun <T> ui(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
    private fun await(message: String, test: () -> Boolean) {
        for (attempt in 0..80) {
            if (ui(test)) return
            Thread.sleep(75)
        }
        fail(message)
    }

    fun testModesOnHost() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val db = Store.get(ctx)
        val a = Book("mobile-" + uid(), "第一本", "#468855")
        val b = Book("mobile-" + uid(), "第二本", "#3566AA")
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val zone = ZoneId.systemDefault()
        val device = DeviceCommands(ctx)
        val host = ui { AppWidgetHost(ctx, 28026) }
        val manager = AppWidgetManager.getInstance(ctx)
        val auto = SystemCalendarWatcher.enabled(ctx)
        val ids = mutableListOf<Int>()
        var frame: BackdropActivity? = null
        var launched: MainActivity? = null
        fun add(book: Book, date: LocalDate, event: JSONObject) {
            event.put("span", Span("date",date.toString(),date.plusDays(1).toString()).json())
            requireOk(Commands(db).run(book,obj("v" to 1,"op" to "event.create","eventId" to uid(),
                "calendarId" to book.id,"operationId" to uid(),"event" to event)))
        }
        try {
            SystemCalendarWatcher.setEnabled(ctx,false)
            db.initLocal()
            db.rows().save(a)
            db.rows().save(b)
            add(a,today,obj("title" to "小夜班","shift" to obj("kind" to "work","start" to "22:00",
                "end" to "06:00","zone" to "Asia/Shanghai","breakMinutes" to 30)))
            add(a,tomorrow,obj("title" to "休息","shift" to obj("kind" to "rest")))
            add(b,tomorrow,obj("title" to "旅行","countdown" to true))
            add(b,today,obj("title" to "普通日程"))
            val activity = instrumentation.startActivitySync(Intent(ctx,BackdropActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as BackdropActivity
            frame = activity
            val container = ui {
                host.startListening()
                LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL; activity.setContentView(this) }
            }
            fun bind(book: Book): AppWidgetHostView {
                val widget = ui { host.allocateAppWidgetId() }
                ids.add(widget)
                Widgets.save(ctx,widget,setOf(book.id))
                val options = Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,320)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH,320)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,240)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,240)
                }
                assertTrue(manager.bindAppWidgetIdIfAllowed(widget,ComponentName(ctx,FocusWidget::class.java),options))
                Store.io.submit { Widgets.render(ctx, widget, "focus") }.get()
                return ui { host.createView(activity, widget, manager.getAppWidgetInfo(widget)).also {
                    container.addView(it,LinearLayout.LayoutParams(-1,0,1f))
                } }
            }
            val first = bind(a)
            val second = bind(b)
            fun checkCard(view: AppWidgetHostView, heading: String, title: String, prefix: String) {
                await("日程卡片 $heading / $title / $prefix") {
                    val row = view.findViewById<ViewGroup>(R.id.items)?.getChildAt(0)
                    view.findViewById<TextView>(R.id.heading)?.text?.toString()==heading &&
                        row?.findViewById<TextView>(R.id.line)?.text?.toString()==title &&
                        row?.findViewById<TextView>(R.id.agenda_day)?.text?.toString()==prefix
                }
            }
            fun change(widget: Int, book: Book, mode: String) {
                device.run("widgets.update", obj("widgetId" to widget, "calendarIds" to JSONArray(listOf(book.id)), "view" to mode))
            }
            checkCard(first,"今日班次","小夜班","夜班")
            change(ids[1],b,"countdown")
            checkCard(second,"倒计时","旅行","明天")
            change(ids[0],a,"hours")
            checkCard(first,"本月工时","7小时30分","排班")
            assertTrue(runCatching { change(ids[0],a,"week") }.isFailure)
            device.run("background.update",obj("widgetId" to ids[1],"mode" to "solid","color" to "#244168"))
            val detail = device.run("widgets.detail",JSONObject()).getJSONArray("widgets").objects()
                .filter { it.getInt("widgetId") in ids }.associateBy { it.getInt("widgetId") }
            assertEquals("focus", detail.getValue(ids[0]).getString("kind"))
            assertEquals("hours",detail.getValue(ids[0]).getString("view"))
            assertEquals(setOf(a.id),Widgets.selected(ctx,ids[0]))
            assertEquals(setOf(b.id),Widgets.selected(ctx,ids[1]))
            assertEquals("#244168", Backdrops.read(ctx,ids[1]).color)
            assertFalse(Backdrops.read(ctx,ids[0]).color=="#244168")
            assertTrue(ids.all { it in WidgetDayReceiver.schedule(ctx) })
            change(ids[0],a,"shift")
            val nextDay = tomorrow.atStartOfDay(zone)
            Store.io.submit { for (widget in ids) Widgets.render(ctx,widget,"focus",nextDay) }.get()
            checkCard(first,"今日班次","休息","休息")
            checkCard(second,"倒计时","旅行","今天")
            add(b,today,obj("title" to "出发","countdown" to true))
            val changed = Widgets.refresh(ctx,setOf(b.id))
            assertTrue(ids[1] in changed && ids[0] !in changed)
            checkCard(second,"倒计时","出发","今天")
            change(ids[1],b,"quick")
            checkCard(second,"快速添加",b.name,"＋")
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name,null,false)
            val app = try {
                ui { assertTrue(second.findViewById<View>(R.id.agenda_row).performClick()) }
                instrumentation.waitForMonitorWithTimeout(monitor,6000) as? MainActivity ?: error("未打开新建日程")
            } finally { instrumentation.removeMonitor(monitor) }
            launched = app
            await("快速添加未定位选定的可写日历") { app.active==b.id && app.day==today }
            for (attempt in 0..60) {
                if (instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("新增日程")?.isNotEmpty()==true) return
                Thread.sleep(100)
            }
            fail("快速添加没有打开新增日程窗口")
        } finally {
            ui { launched?.finish(); frame?.finish(); host.stopListening(); host.deleteHost() }
            ids.forEach { Widgets.drop(ctx,it) }
            for (book in listOf(a,b)) if (db.rows().book(book.id)!=null)
                device.run("calendar.delete",obj("calendarId" to book.id,"operationId" to uid()))
            SystemCalendarWatcher.setEnabled(ctx,auto)
        }
    }
}
