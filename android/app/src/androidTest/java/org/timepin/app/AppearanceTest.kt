package org.timepin.app

import android.animation.ValueAnimator
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.RemoteViews
import java.io.File
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class AppearanceTest : InstrumentationTestCase() {
    private val ctx
        get() = instrumentation.targetContext

    private val db
        get() = Store.get(ctx)

    // Other instrumentation cases log in and publish every standalone calendar.
    // Use the same IDs as the app and retire only this case's own offline fixtures.
    private val temporaryBooks = mutableSetOf<String>()

    private fun temporaryBook(name: String, color: String) =
        Book("mobile-" + uid(), name, color).also { temporaryBooks.add(it.id) }

    override fun tearDown() {
        try {
            if (temporaryBooks.isNotEmpty()) {
                instrumentation.waitForIdleSync()
                db.atomic {
                    for (id in temporaryBooks) {
                        if (db.rows().book(id)?.origin != "") continue
                        db.rows().clearEvents(id)
                        db.rows().clearHistory(id)
                        db.rows().clearReceipts(id)
                        db.rows().removeBook(id)
                    }
                }
            }
        } finally {
            super.tearDown()
        }
    }

    private fun <T> ui(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun waitFor(what: String, detail: () -> String = { "" }, ready: () -> Boolean) {
        repeat(120) {
            if (ui(ready)) return
            Thread.sleep(75)
        }
        fail(what + detail())
    }

    private fun find(view: View, label: String): View? {
        if (view.contentDescription == label || (view is TextView && view.text.toString() == label))
            return view
        if (view is ViewGroup)
            for (i in 0 until view.childCount) find(view.getChildAt(i), label)?.let {
                return it
            }
        return null
    }

    private fun dateNumbers(row: ViewGroup): List<TextView> =
        listOf(R.id.d0, R.id.d1, R.id.d2, R.id.d3, R.id.d4, R.id.d5, R.id.d6)
            .map { row.findViewById<TextView>(it) }

    private fun boundsIn(row: ViewGroup, view: View): android.graphics.Rect =
        android.graphics.Rect(0, 0, view.width, view.height).also { row.offsetDescendantRectToMyCoords(view, it) }

    private fun capture(view: View, name: String) {
        if (
            (instrumentation as InstrumentationTestRunner).arguments.getString("snapshots") != "yes"
        )
            return
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            File(ctx.filesDir, name + ".png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun sample(): Book {
        check(ctx.packageName.endsWith(".qa"))
        val b = temporaryBook("工作班表", "#248365")
        db.rows().save(b)
        val today = LocalDate.now()
        val first = today.withDayOfMonth(1)
        val marker = "visual-sample-$today"
        db.atomic {
            for (i in 0 until first.lengthOfMonth() + 7) {
                val date = first.plusDays(i.toLong())
                val kind = Math.floorMod((date.toEpochDay() - today.toEpochDay()).toInt(), 5)
                val title = listOf("门店早班", "盘点交接", "休息", "培训", "晚班")[kind]
                val color = listOf("#358467", "#476DAD", "#7E72AD", "#B4773A", "#44847E")[kind]
                val span =
                    if (kind == 2)
                        obj(
                            "kind" to "date",
                            "start" to date.toString(),
                            "end" to date.plusDays(1).toString(),
                        )
                    else {
                        val hour = listOf(9, 12, 0, 10, 14)[kind]
                        obj(
                            "kind" to "timed",
                            "zone" to "Asia/Shanghai",
                            "start" to "%sT%02d:00:00+08:00".format(date, hour),
                            "end" to "%sT%02d:00:00+08:00".format(date, hour + 8),
                        )
                    }
                requireOk(
                    Commands(db)
                        .run(
                            b,
                            obj(
                                "v" to 1,
                                "op" to "event.create",
                                "calendarId" to b.id,
                                "operationId" to if (i == 0) marker else uid(),
                                "eventId" to "day-" + i,
                                "event" to obj("title" to title, "color" to color, "span" to span),
                            ),
                        )
                )
            }
        }
        return b
    }

    private fun launch(extras: String = ""): MainActivity {
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val launch =
            instrumentation.uiAutomation.executeShellCommand(
                "am start --activity-clear-task -n " + ctx.packageName + "/org.timepin.app.MainActivity " + extras
            )
        android.os.ParcelFileDescriptor.AutoCloseInputStream(launch).use { it.readBytes() }
        return try {
            instrumentation.waitForMonitorWithTimeout(monitor, 6000) as? MainActivity
                ?: error("日历未启动")
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun dialogItem(label: String): AccessibilityNodeInfo {
        repeat(40) {
            instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.text?.toString() == label }
                ?.let {
                    return it
                }
            Thread.sleep(75)
        }
        error("弹窗缺少「" + label + "」")
    }

    fun testCalendarDirectoryAvailability() {
        check(ctx.packageName.endsWith(".qa"))
        val vault = Vault(ctx)
        val previousAccount = vault.get("account")
        val autoImport = SystemCalendarWatcher.enabled(ctx)
        val offline = Account("http://127.0.0.1:1", "qa-directory", "offline")
        val local = Book("mobile-" + uid(), "我的离线排班", "#227755")
        val shared = local.copy(id = uid(), name = "只读排班", origin = offline.origin, user = offline.user,
            role = "reader", visible = false)
        val pending = shared.copy(id = uid(), name = "待同步排班", role = "manager", publication = "{}")
        val detached = shared.copy(id = uid(), name = "已断开的共享日历", role = "none")
        val fixtures = listOf(local, shared, pending, detached)
        var activity: MainActivity? = null
        try {
            SystemCalendarWatcher.setEnabled(ctx, false)
            vault.set("account", offline.json())
            val existing = db.accountBooks(ctx).count { it.role != "none" }
            fixtures.forEach { db.rows().save(it) }
            val a = launch()
            activity = a
            waitFor("月历载入本机日历") { a.books.any { it.id == local.id } }
            ui {
                a.page = "设置"
                a.active = detached.id
                a.reload()
            }
            waitFor("设置卡片只统计可访问的日历") {
                a.active != detached.id && find(a.root, "管理日历  ·  ${existing + 3} 本") != null
            }
            ui { find(a.root, "管理日历，" + a.book().name)!!.performClick() }
            fun row(book: Book) = find(a.root, "打开${book.name}的日历设置")
            waitFor("目录显示本机、隐藏的只读日历和待同步日历") {
                find(a.root, "共 ${existing + 3} 本") != null &&
                    listOf(local, shared, pending).all { row(it) != null } && row(detached) == null
            }
            db.rows().save(shared.copy(role = "none"))
            ui { a.reload() }
            waitFor("撤权后条目和数量同时更新") {
                find(a.root, "共 ${existing + 2} 本") != null && row(shared) == null
            }
            db.rows().save(shared)
            ui { a.reload() }
            waitFor("重新授权后日历重新出现") {
                find(a.root, "共 ${existing + 3} 本") != null && row(shared) != null
            }
            assertEquals(detached, db.rows().book(detached.id))
        } finally {
            activity?.let { ui { it.finish() } }
            instrumentation.waitForIdleSync()
            fixtures.forEach { db.rows().removeBook(it.id) }
            vault.set("account", previousAccount)
            SystemCalendarWatcher.setEnabled(ctx, autoImport)
        }
    }

    fun testAssistantCalendarSelection() {
        check(ctx.packageName.endsWith(".qa"))
        val one = temporaryBook("选择验收甲", "#227755")
        val two = temporaryBook("选择验收乙", "#557799")
        db.rows().save(one)
        db.rows().save(two)
        val a=launch("-a android.intent.action.MAIN")
        try {
            ui { a.prefs.edit().putBoolean("personal",true).apply(); a.page="日历助手";a.reload() }
            fun check(label:String)=find(a.window.decorView,label) as? android.widget.CheckBox
            waitFor("助手默认勾选全部日历"){check("全部日历")?.isChecked==true && check(two.name)?.isChecked==true}
            ui { check("全部日历")!!.performClick() }
            waitFor("空选择暂停发送"){find(a.root,"发送")?.isEnabled==false}
            ui { check(two.name)!!.performClick() }
            waitFor("只选指定日历"){check(two.name)?.isChecked==true && check(one.name)?.isChecked==false && find(a.root,"发送")?.isEnabled==true}
            ui { a.onBackPressed() }
            waitFor("收回助手"){a.page=="月历"}
        } finally {ui {a.finish()}}
    }

    fun testNewEventDefaultsToAllDay() {
        check(ctx.packageName.endsWith(".qa"))
        val book = temporaryBook("全天验收", "#338866")
        val day = LocalDate.of(2040, 12, 31)
        db.rows().save(book)
        val activity = launch()
        try {
            waitFor("测试日历加载") { activity.books.any { it.id == book.id } }
            ui { activity.day = day; activity.editEvent(book.id) }
            val all = dialogItem("全天")
            assertTrue(all.isChecked)
            assertTrue(all.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertFalse(dialogItem("全天").isChecked)
            dialogItem("09:00")
            assertTrue(dialogItem("全天").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val title = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "跨年全天")
            }
            val fields = dialogItem("全天").parent
            val titleField = (0 until fields.childCount).mapNotNull(fields::getChild)
                .single { it.className == "android.widget.EditText" }
            assertTrue(titleField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, title))
            assertTrue(dialogItem("保存").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            for (attempt in 0 until 80) {
                val entry = db.rows().live(book.id).singleOrNull()
                if (entry != null) {
                    val span = JSONObject(entry.json).getJSONObject("event").getJSONObject("span")
                    assertEquals("date", span.getString("kind"))
                    assertEquals(day.toString(), span.getString("start"))
                    assertEquals(day.plusDays(1).toString(), span.getString("end"))
                    return
                }
                Thread.sleep(75)
            }
            fail("全天事件未保存")
        } finally {
            ui { activity.finish() }
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testEventColorAndZone() {
        check(ctx.packageName.endsWith(".qa"))
        val book = temporaryBook("编辑验收", "#338866")
        val id = uid()
        db.rows().save(book)
        requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "eventId" to id,
            "calendarId" to book.id, "operationId" to uid(), "event" to obj("title" to "时区验收",
                "span" to obj("kind" to "timed", "zone" to "Asia/Shanghai",
                    "start" to "2041-08-09T09:00:00+08:00", "end" to "2041-08-09T10:00:00+08:00")))))
        val activity = launch()
        fun click(label: String) {
            var node = dialogItem(label)
            while (!node.isClickable && node.parent != null) node = node.parent
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            waitFor("测试日历加载") { activity.books.any { it.id == book.id } }
            ui { activity.editEvent(book.id, id) }
            assertFalse(dialogItem("全天").isChecked)
            click("Asia/Shanghai")
            click("UTC")
            click("自定义颜色")
            val value = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "#123ABC") }
            assertTrue(dialogItem(book.color).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value))
            click("使用")
            dialogItem("自定义颜色 · #123ABC")
            click("保存")
            for (attempt in 0 until 80) {
                val event = JSONObject(db.rows().entry(book.id, id)!!.json).getJSONObject("event")
                if (event.optString("color") == "#123ABC") {
                    assertEquals("UTC",event.getJSONObject("span").getString("zone"))
                    return
                }
                Thread.sleep(75)
            }
            fail("时区与自定义颜色未保存")
        } finally {
            ui { activity.finish() }
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testWidgetOpenSelectsDate() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val today = LocalDate.now()
        val next = today.plusDays(1)
        val book = Book("mobile-" + uid(), "组件入口验收", "#248365")
        val titles = mapOf(today to "组件全天验收甲", next to "组件全天验收乙")
        val host = ui { AppWidgetHost(ctx, 9241) }
        val manager = AppWidgetManager.getInstance(ctx)
        val ids = mutableListOf<Int>()
        val imports = SystemCalendarWatcher.enabled(ctx)
        var surface: BackdropActivity? = null
        var activity: MainActivity? = null
        try {
            SystemCalendarWatcher.setEnabled(ctx, false)
            db.rows().save(book)
            val events = titles.map { (date, title) -> Triple(date, date.toString(), title) } +
                (2..4).map { Triple(today, "extra-$it", "同时段验收 $it") }
            for ((date, id, title) in events) {
                val span = obj("kind" to "date", "start" to date.toString(), "end" to date.plusDays(1).toString())
                requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
                    "operationId" to uid(), "eventId" to id, "event" to obj("title" to title, "span" to span))))
            }
            // A visible host delivers the provider's real RemoteViews click handlers to Android's activity manager.
            val hostActivity = instrumentation.startActivitySync(android.content.Intent(ctx, BackdropActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)) as BackdropActivity
            surface = hostActivity
            val container = ui {
                host.startListening()
                android.widget.LinearLayout(hostActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    hostActivity.setContentView(this)
                }
            }
            fun bind(provider: Class<*>): AppWidgetHostView {
                val id = ui { host.allocateAppWidgetId() }
                ids.add(id)
                Widgets.save(ctx, id, setOf(book.id))
                val size = Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 360)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 360)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 400)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 400)
                }
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(ctx, provider), size))
                Store.io.submit { Widgets.render(ctx, id, provider == MonthWidget::class.java) }.get()
                return ui { host.createView(hostActivity, id, manager.getAppWidgetInfo(id)).also {
                    container.addView(it, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
                } }
            }
            val month = bind(MonthWidget::class.java)
            val agenda = bind(AgendaWidget::class.java)
            fun monthDay(): View? {
                val matches = ArrayList<View>()
                month.findViewsWithText(matches, titles.getValue(today), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                return matches.firstOrNull { it.contentDescription.toString().startsWith(today.toString()) }
            }
            val agendaLabel = "明天，" + titles.getValue(next) + "，全天"
            waitFor("两个组件尚未呈现全天班次") { monthDay() != null && find(agenda, agendaLabel) != null }
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            val app = try {
                ui { assertTrue(monthDay()!!.performClick()) }
                instrumentation.waitForMonitorWithTimeout(monitor, 6000) as? MainActivity ?: error("月历组件未打开 App")
            } finally { instrumentation.removeMonitor(monitor) }
            activity = app
            fun selected(date: LocalDate) {
                waitFor("组件应定位到 $date") {
                    app.books.any { it.id == book.id } && app.page == "月历" && app.day == date &&
                        (find(app.root, date.toString())?.parent as? View)?.isSelected == true
                }
                // Wait for any event fetch queued by the navigation callback before checking focus.
                Store.io.submit { }.get()
                instrumentation.waitForIdleSync()
                instrumentation.uiAutomation.waitForIdle(200, 4000)
                assertTrue("从组件打开 $date 时弹出了窗口", ui { app.hasWindowFocus() })
            }
            selected(today)
            ui {
                val cell = find(app.root, today.toString())!!.parent as ViewGroup
                val overflow = ArrayList<View>()
                cell.findViewsWithText(overflow, "查看全部", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                assertTrue(overflow.single().performClick())
            }
            dialogItem("全天   同时段验收 4")
            ui { assertTrue(find(agenda, agendaLabel)!!.performClick()) }
            selected(next)
            ui { assertTrue(agenda.findViewById<View>(R.id.widget_open).performClick()) }
            selected(today)
            fun openEvent(target: String) = ui {
                app.startActivity(android.content.Intent(app, MainActivity::class.java).setAction("org.timepin.OPEN")
                    .setData(android.net.Uri.parse(target)).putExtra("day", next.toString())
                    .putExtra("cal", book.id).putExtra("event", next.toString()))
            }
            // Launchers may retain the old event intent over an in-place upgrade.
            openEvent("timepin://widget/${ids.last()}/event/$next/$next")
            selected(next)
            openEvent("timepin://reminder/${book.id}/$next/$next")
            dialogItem("编辑日程")
            dialogItem(titles.getValue(next))
            assertTrue(dialogItem("取消").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("提醒编辑器未关闭") { app.hasWindowFocus() }
            ui { assertTrue(month.findViewById<View>(R.id.add).performClick()) }
            if (ui { app.books.count { it.role !in setOf("none", "reader") } > 1 }) {
                dialogItem("写入日历")
                var option = dialogItem(book.name)
                while (!option.isClickable) option = option.parent
                assertTrue(option.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            dialogItem("新增日程")
            dialogItem(today.toString())
            assertTrue(dialogItem("取消").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            ui { activity?.finish(); host.stopListening(); host.deleteHost(); surface?.finish() }
            ids.forEach { Widgets.drop(ctx, it) }
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
            SystemCalendarWatcher.setEnabled(ctx, imports)
        }
    }

    fun testMonthRangeSelection() {
        check(ctx.packageName.endsWith(".qa"))
        val a = launch("-a org.timepin.OPEN --es day 2032-01-05 --ez selectOnly true")
        val monday = LocalDate.of(2032, 1, 5)
        val saturday = monday.plusDays(5)
        val previousYear = LocalDate.of(2031, 12, 31)
        fun cell(date: LocalDate) = find(a.root, date.toString())!!.parent as View
        fun shown(label: String) = find(a.root, label)?.isShown == true
        var start = 0L
        fun send(action: Int, date: LocalDate) {
            val box = ui {
                val number = find(a.root, date.toString())!!
                android.graphics.Rect().also {
                    assertTrue(number.getLocalVisibleRect(it))
                    val origin = IntArray(2)
                    number.getLocationOnScreen(origin)
                    it.offset(origin[0], origin[1])
                }
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) start = now
            val touch = MotionEvent.obtain(start, now, action, box.exactCenterX(), box.exactCenterY(), 0)
            try {
                touch.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(instrumentation.uiAutomation.injectInputEvent(touch, true))
            } finally {
                touch.recycle()
            }
        }
        fun drag(from: LocalDate, to: LocalDate) {
            send(MotionEvent.ACTION_DOWN, from)
            send(MotionEvent.ACTION_MOVE, to)
            send(MotionEvent.ACTION_UP, to)
            instrumentation.waitForIdleSync()
        }
        try {
            waitFor("月历未显示") { a.hasWindowFocus() && shown(monday.toString()) }
            val initial = ui { boundsIn(a.root, cell(monday)) }
            send(MotionEvent.ACTION_DOWN, saturday)
            send(MotionEvent.ACTION_MOVE, monday)
            waitFor("反向拖选未实时计数") { shown("1月5日 – 1月10日 · 共 6 天") }
            ui {
                assertEquals(initial, boundsIn(a.root, cell(monday)))
                assertFalse(shown("新增日程"))
                for (offset in 0L..5L) assertTrue(cell(monday.plusDays(offset)).isSelected)
                assertFalse(cell(monday.minusDays(1)).isSelected)
                assertFalse(cell(saturday.plusDays(1)).isSelected)
            }
            send(MotionEvent.ACTION_MOVE, saturday)
            waitFor("回到起点应为一天") { shown("1月10日 · 共 1 天") }
            send(MotionEvent.ACTION_MOVE, previousYear)
            send(MotionEvent.ACTION_UP, previousYear)
            waitFor("跨年松手后应保留范围") {
                shown("12月31日 – 1月10日 · 共 11 天") && a.day == previousYear && a.month.monthValue == 1
            }
            ui {
                capture(a.root, "range-count")
                find(a.root, "清除日期范围")!!.performClick()
                assertFalse(shown("清除日期范围"))
                assertTrue(shown("新增日程"))
                assertTrue(cell(previousYear).isSelected)
                assertFalse(cell(monday).isSelected)
            }
            drag(previousYear, monday)
            assertTrue(ui { shown("12月31日 – 1月5日 · 共 6 天") && a.day == monday })
            send(MotionEvent.ACTION_DOWN, monday)
            send(MotionEvent.ACTION_MOVE, saturday)
            send(MotionEvent.ACTION_CANCEL, saturday)
            waitFor("中断新拖选应回到上次范围") { shown("12月31日 – 1月5日 · 共 6 天") && a.day == monday }
            send(MotionEvent.ACTION_DOWN, saturday)
            send(MotionEvent.ACTION_UP, saturday)
            waitFor("点按日期未退出拖选") { !shown("清除日期范围") && a.day == saturday }
            send(MotionEvent.ACTION_DOWN, monday)
            send(MotionEvent.ACTION_MOVE, previousYear)
            send(MotionEvent.ACTION_CANCEL, previousYear)
            waitFor("取消操作应恢复原选择") {
                !shown("清除日期范围") && cell(saturday).isSelected && a.day == saturday
            }
            drag(monday, saturday)
            ui { find(a.root, "下个月")!!.performClick() }
            waitFor("翻月应清除计数") { shown("2032-02-15") && !shown("清除日期范围") }
        } finally {
            ui { a.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    fun testAgendaOpensToday() {
        check(ctx.packageName.endsWith(".qa"))
        val book = temporaryBook("日程定位", "#248365")
        db.rows().save(book)
        val today = LocalDate.now()
        val month = java.time.YearMonth.from(today)
        fun add(title: String, start: LocalDate, end: LocalDate) {
            val span = obj("kind" to "date", "start" to start.toString(), "end" to end.toString())
            requireOk(Commands(db).run(book, obj(
                "v" to 1, "op" to "event.create", "calendarId" to book.id,
                "eventId" to uid(), "operationId" to uid(),
                "event" to obj("title" to title, "span" to span),
            )))
        }
        if (today.dayOfMonth > 1) add("月初记录", month.atDay(1), today)
        val a = launch("-a org.timepin.OPEN --es day ${today.minusMonths(1)} --ez selectOnly true")
        val heading = "今天　${today.monthValue}月${today.dayOfMonth}日　周" +
            "一二三四五六日"[today.dayOfWeek.value - 1]
        fun tap(label: String) = ui { assertTrue(find(a.root, label)!!.performClick()) }
        fun list(): android.widget.ScrollView? {
            var current = find(a.root, heading)
            while (current != null && current !is android.widget.ScrollView) current = current.parent as? View
            return current as? android.widget.ScrollView
        }
        fun atToday(): Boolean {
            val scroll = list() ?: return false
            return a.day == today && a.month == month && scroll.isLaidOut &&
                boundsIn(scroll, find(a.root, heading)!!).top == scroll.scrollY
        }
        try {
            waitFor("未显示上个月") { a.books.any { it.id == book.id } && a.month == month.minusMonths(1) }
            tap("日程")
            waitFor("没有事件时也应定位到今天") { atToday() && find(a.root, "今天暂无日程") != null }
            if (today.dayOfMonth > 1) {
                ui {
                    assertNotNull(find(a.root, "月初记录"))
                    assertTrue(list()!!.scrollY > 0)
                    list()!!.scrollTo(0, 0)
                }
                tap("今天")
                waitFor("今天按钮应返回当日") { atToday() }
            }
            tap("上个月")
            waitFor("应允许手动翻月") { a.month == month.minusMonths(1) && list() == null }
            add("跨日值班", today.minusDays(1), today.plusDays(1))
            repeat(12) { add("今天的日程 $it", today, today.plusDays(1)) }
            tap("日程")
            waitFor("再次点日程应看到今天和延续到今天的安排") {
                atToday() && find(a.root, "今天暂无日程") == null &&
                    find(find(a.root, heading)!!.parent as View, "跨日值班") != null
            }
            instrumentation.uiAutomation.waitForIdle(300, 4000)
            val before = ui {
                capture(a.root, "agenda-today")
                list()!!.also { it.scrollBy(0, a.dp(80)) }
            }
            val offset = ui { before.scrollY }
            assertFalse(ui { atToday() })
            ui { a.reload() }
            waitFor("刷新时应保留滚动位置") {
                list() !== before && list()?.isLaidOut == true && list()?.scrollY == offset
            }
            tap("日程")
            waitFor("再次点日程应重新定位") { atToday() }
        } finally {
            ui { a.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    fun testDateSelectionAndNavigation() {
        check(ctx.packageName.endsWith(".qa"))
        val book = temporaryBook("交互验收", "#248365")
        db.rows().save(book)
        val empty = LocalDate.of(2033, 4, 6)
        val occupied = empty.plusDays(1)
        val shift = "交互验收班次"
        val titles = listOf(shift, "交互验收晚班", "交互验收培训", "交互验收备勤")
        for ((index, title) in titles.withIndex()) {
            val id = if (index == 0) "shift" else "shift-$index"
            if (db.rows().entry(book.id, id) != null) continue
            requireOk(
                Commands(db)
                    .run(
                        book,
                        obj(
                            "v" to 1,
                            "op" to "event.create",
                            "calendarId" to book.id,
                            "operationId" to uid(),
                            "eventId" to id,
                            "event" to
                                obj(
                                    "title" to title,
                                    "span" to
                                        obj(
                                            "kind" to "date",
                                            "start" to occupied.toString(),
                                            "end" to occupied.plusDays(1).toString(),
                                        ),
                                ),
                        ),
                    )
            )
        }
        // A widget can look empty even when an additional app-visible calendar has an event.
        val a = launch("-a org.timepin.OPEN --es day " + occupied + " --ez selectOnly true")
        fun cell(date: LocalDate) = find(a.root, date.toString())!!.parent as View
        fun pageOf(label: String): View {
            var v = find(a.root, label)!!
            while (v.parent !is PageHost) v = v.parent as View
            return v
        }
        fun close(label: String) {
            assertTrue(dialogItem(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            // The editor can release focus while the IME still covers the next
            // tap target on compact screens. Wait for the closing animation.
            waitFor("弹窗或输入法没有关闭") {
                a.hasWindowFocus() && (android.os.Build.VERSION.SDK_INT < 30 ||
                    a.root.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == false)
            }
            instrumentation.uiAutomation.waitForIdle(300, 4000)
        }
        // Deliver screen coordinates through Android's normal hit testing (including the gaps between chips).
        fun touch(view: View, topEdge: Boolean = false, swipeLeft: Boolean = false) {
            val (x, y) = ui {
                val visible = android.graphics.Rect()
                assertTrue("点击目标未显示 ${view.contentDescription ?: (view as? TextView)?.text} · ${view.width}×${view.height}，父视图高度 ${(view.parent as? View)?.height}", view.getLocalVisibleRect(visible))
                val origin = IntArray(2)
                view.getLocationOnScreen(origin)
                (origin[0] + visible.exactCenterX()) to
                    (origin[1] + if (topEdge) visible.top + 1f else visible.exactCenterY())
            }
            val start = android.os.SystemClock.uptimeMillis()
            fun send(action: Int, px: Float) {
                val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, px, y, 0)
                // Transparent themes also deliver touch to the system wallpaper.
                // Send a normal touchscreen event only while our activity owns focus.
                try {
                    assertTrue(ui { a.hasWindowFocus() })
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                } finally { event.recycle() }
            }
            send(android.view.MotionEvent.ACTION_DOWN, x)
            val end = if (swipeLeft) x - a.dp(125) else x
            if (swipeLeft) send(android.view.MotionEvent.ACTION_MOVE, end)
            send(android.view.MotionEvent.ACTION_UP, end)
            instrumentation.waitForIdleSync()
        }
        try {
            waitFor("桌面空日期应直接定位") {
                a.books.any { it.id == book.id } && a.hasWindowFocus() && cell(occupied).isSelected
            }
            ui {
                val previous = cell(occupied)
                val next = cell(empty)
                next.performClick()
                next.performClick()
                assertTrue(next.isSelected)
                assertFalse(previous.isSelected)
                assertSame(next, cell(empty))
                assertEquals(empty, a.day)
            }
            instrumentation.waitForIdleSync()
            assertTrue("空日期弹出了窗口", ui { a.hasWindowFocus() })
            ui { find(a.root, "新增日程")!!.performClick() }
            if (ui { a.books.count { it.role != "none" && it.role != "reader" } > 1 }) {
                var option = dialogItem(book.name)
                while (!option.isClickable) option = option.parent
                assertTrue(option.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            dialogItem(empty.toString())
            close("取消")
            touch(ui { cell(occupied) }, topEdge = true)
            touch(ui { find(a.root, occupied.toString())!! })
            assertTrue("点有日程的日期只能选中", ui { a.day == occupied && cell(occupied).isSelected && a.hasWindowFocus() })
            for (title in titles.take(2)) {
                val chip=ui { find(a.root,title)!! }
                if (ui { chip.getLocalVisibleRect(android.graphics.Rect()) }) {
                    touch(chip)
                } else {
                    touch(ui { find(cell(occupied), "查看全部 4 条日程")!! })
                    var item = dialogItem("全天   " + title)
                    while (!item.isClickable) item=item.parent
                    assertTrue("应能通过 +N 打开隐藏的班次",item.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                }
                dialogItem("编辑日程")
                dialogItem(title)
                close("取消")
            }
            touch(ui { find(cell(occupied), "查看全部 4 条日程")!! })
            dialogItem("全天   " + titles.last())
            close("关闭")

            touch(ui { find(a.root, shift)!! }, swipeLeft = true)
            waitFor("从事件色条滑动应翻月") { a.hasWindowFocus() && find(a.root, "2033-05-15") != null }
            ui {
                find(a.root, "下个月")!!.performClick()
                find(a.root, "上个月")!!.performClick()
            }
            waitFor("连续翻月后日期错误") { find(a.root, "2033-05-15") != null }
            ui { find(a.root, book.name)!!.performClick() }
            waitFor("日历未隐藏") { !a.books.single { it.id == book.id }.visible }
            ui { find(a.root, "上个月")!!.performClick() }
            waitFor("没有返回四月") { find(a.root, empty.toString()) != null }
            ui {
                assertNull(find(a.root, shift))
                cell(occupied).performClick()
            }
            instrumentation.waitForIdleSync()
            assertTrue("隐藏日历后仍弹出旧班次", ui { a.hasWindowFocus() })
            ui { find(a.root, book.name)!!.performClick() }
            waitFor("重新显示日历后缺少班次") { find(a.root, shift) != null }
            ui { find(a.root, "设置")!!.performClick() }
            waitFor("未进入设置") { find(a.root, "外观") != null }
            ui {
                val animate = ValueAnimator.areAnimatorsEnabled()
                val expected =
                    (instrumentation as InstrumentationTestRunner).arguments.getString("motion")
                if (expected != null) assertEquals(expected == "on", animate)
                find(a.root, "导入日历")!!.performClick()
                val detail = pageOf("识别手机系统日历")
                assertEquals(animate, detail.translationX > 0f)
                a.onBackPressed()
                val home = pageOf("外观")
                assertEquals(animate, home.translationX < 0f)
                assertEquals(1, (home.parent as ViewGroup).childCount)
            }
            waitFor("返回动画没有结束") {
                val home = pageOf("外观")
                home.translationX == 0f && home.alpha == 1f
            }
        } finally {
            ui { a.finish() }
            instrumentation.waitForIdleSync()
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testMonthOptionsInAppAndWidget() {
        db.rows().save(temporaryBook("农历验收", "#248365"))
        val old = MonthOptions.read(ctx)
        val options = MonthOptions("monday", false, true, "CN", 18)
        val host = ui { AppWidgetHost(ctx, 609) }
        val manager = AppWidgetManager.getInstance(ctx)
        try {
            MonthOptions.save(ctx, options)
            val a = launch("-a org.timepin.OPEN --es day 2026-02-17 --ez selectOnly true")
            try {
                waitFor("春节与农历未显示") { a.books.isNotEmpty() && find(a.root, "春节 · 正月") != null }
                ui {
                    val number = find(a.root, "2026-02-17") as TextView
                    val week = number.parent.parent as ViewGroup
                    val baselines = (0 until week.childCount).mapNotNull { i ->
                        val cell = week.getChildAt(i) as? ViewGroup ?: return@mapNotNull null
                        val date = cell.getChildAt(0) as TextView
                        cell.top + date.top + date.baseline
                    }
                    assertEquals(7, baselines.size)
                    assertEquals(1, baselines.distinct().size)
                    assertEquals(
                        18f,
                        number.textSize / ctx.resources.displayMetrics.scaledDensity,
                        0.1f,
                    )
                    val weekdays = find(a.root, "周一")!!.parent as ViewGroup
                    assertEquals(7, weekdays.childCount)
                    assertEquals("周一", (weekdays.getChildAt(0) as TextView).text.toString())
                }
            } finally {
                ui { a.finish() }
                instrumentation.waitForIdleSync()
            }
            ui { host.startListening() }
            val id = ui { host.allocateAppWidgetId() }
            val component = ComponentName(ctx, MonthWidget::class.java)
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, component))
            val delta =
                java.time.temporal.ChronoUnit.MONTHS.between(
                        java.time.YearMonth.now(),
                        java.time.YearMonth.of(2026, 2),
                    )
                    .toInt()
            Widgets.move(ctx, id, delta)
            manager.updateAppWidgetOptions(
                id,
                Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 340)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 265)
                },
            )
            Store.io.submit { Widgets.render(ctx, id, true) }.get()
            val widget = ui { host.createView(ctx, id, manager.getAppWidgetInfo(id)) }
            val holidayLabel = if (LocalDate.now() == LocalDate.of(2026, 2, 17)) "2026-02-17，今天" else "2026-02-17"
            waitFor("组件缺少节假日与农历") { find(widget, "$holidayLabel，春节 · 正月") != null }
            ui {
                val header = widget.findViewById<ViewGroup>(R.id.items).getChildAt(0)
                assertEquals("一", header.findViewById<TextView>(R.id.d0).text.toString())
                assertEquals(View.GONE, header.findViewById<View>(R.id.week_number).visibility)
            }
            MonthOptions.save(ctx, options.copy(lunarFormat = "numeric"))
            Store.io.submit { Widgets.render(ctx, id, true) }.get()
            waitFor("桌面月历未切换到数字农历") { find(widget, "$holidayLabel，春节 · 1/1") != null }
        } finally {
            MonthOptions.save(ctx, old)
            ui {
                host.stopListening()
                host.deleteHost()
            }
        }
    }

    fun testDragResizeAndAllDayShiftTitle() = verifyShiftSizes(reconcileOnOpen = false)

    fun testReconcileResizeAndAllDayShiftTitle() = verifyShiftSizes(reconcileOnOpen = true)

    private fun verifyShiftSizes(reconcileOnOpen: Boolean) {
        check(ctx.packageName.endsWith(".qa"))
        val book = Book("mobile-" + uid(), "组件缩放验收", "#278B77")
        val today = LocalDate.now()
        val title = "12:00-21:00"
        class TrackedView(c: Context) : AppWidgetHostView(c) {
            var updates = 0
            override fun updateAppWidget(views: RemoteViews?) {
                super.updateAppWidget(views)
                updates++
            }
        }
        val host = ui { object : AppWidgetHost(ctx, 641) {
            override fun onCreateView(c: Context, id: Int, info: AppWidgetProviderInfo): AppWidgetHostView = TrackedView(c)
        } }
        val manager = AppWidgetManager.getInstance(ctx)
        val display = MonthOptions.read(ctx)
        try {
            MonthOptions.save(ctx, MonthOptions(weekNumbers = true, holidayRegion = "off", fontSize = 14))
            db.rows().save(book)
            val span = obj("kind" to "date", "start" to today.toString(), "end" to today.plusDays(1).toString())
            val row = obj("externalId" to "shift", "event" to obj("title" to title, "span" to span))
            requireOk(Commands(db).run(book, obj("v" to 1, "op" to "import.commit", "calendarId" to book.id,
                "operationId" to uid(), "batch" to obj("source" to "shifts", "rows" to org.json.JSONArray().put(row)))))
            ui { host.startListening() }
            for (month in listOf(true, false)) {
                val component = ComponentName(ctx, if (month) MonthWidget::class.java else AgendaWidget::class.java)
                val id = ui { host.allocateAppWidgetId() }
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, component))
                val info = manager.getAppWidgetInfo(id)
                assertEquals(AppWidgetProviderInfo.RESIZE_BOTH, info.resizeMode)
                Widgets.save(ctx, id, setOf(book.id))
                val view = ui { host.createView(ctx, id, info) as TrackedView }
                val sizes = if (month) listOf(520 to 300, 340 to 265, 250 to 210, 210 to 425, 128 to 104, 520 to 300)
                    else listOf(340 to 220, 110 to 68, 340 to 220)
                for ((w, h) in sizes) {
                    val before = ui { view.updates }
                    manager.updateAppWidgetOptions(id, Bundle().apply {
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                    })
                    if (reconcileOnOpen) Store.io.submit { Widgets.reconcile(ctx) }.get()
                    var pending = "组件宿主未送达更新"
                    waitFor("组件未在 ${w}×${h} 更新全天班次布局", { "（$pending）" }) {
                        if (view.updates == before) return@waitFor false
                        val density = ctx.resources.displayMetrics.density
                        val width = (w * density).toInt()
                        val height = (h * density).toInt()
                        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        view.layout(0, 0, width, height)
                        val focus = view.findViewById<TextView>(R.id.focus_title)
                        val label = if (!month) view.findViewById<TextView>(R.id.line)
                            else if (focus?.visibility == View.VISIBLE) focus
                            else find(view, "$today，今天，$title")?.findViewById<TextView>(R.id.line)
                        if (label == null || label.visibility != View.VISIBLE || label.layout == null) return@waitFor false
                        val text = label.text.toString()
                        if (!text.replace("\n", "").contains(title)) return@waitFor false
                        if (month && w == 210 && text.count { it == '\n' } != 1) return@waitFor false
                        if (month && w == 520 && '\n' in text) return@waitFor false
                        if (!month && (view.findViewById<View>(R.id.agenda_time)?.visibility == View.GONE) != (h == 68)) return@waitFor false
                        // A resize can deliver the old RemoteViews and its replacement in successive frames.
                        // Measure and inspect the same attached hierarchy within this UI turn.
                        if (month && label !== focus) {
                            val column = find(view, "$today，今天，$title") as ViewGroup
                            val week = column.parent as ViewGroup
                            val baselines = dateNumbers(week).map { boundsIn(week, it).top + it.baseline }
                            assertEquals("空白日与多行班次的日期应在同一基线",1,baselines.distinct().size)
                        }
                        val layout = label.layout
                        for (line in 0 until layout.lineCount) {
                            if (layout.getEllipsisCount(line) > 0 || layout.getLineWidth(line) > label.width + 1) {
                                pending = "第 ${line + 1} 行被省略或超出格宽 ${label.width}"
                                return@waitFor false
                            }
                        }
                        val last = layout.lineCount - 1
                        if (layout.getLineBottom(last) > label.height + 1 || text.length != layout.getLineEnd(last)) {
                            pending = "标题高度 ${layout.getLineBottom(last)}，可用 ${label.height}，格宽 ${label.width}，字号 ${label.textSize}，各行 " +
                                (0..last).map { text.substring(layout.getLineStart(it),layout.getLineEnd(it)).trimEnd() } +
                                "，标题自然宽度 " + android.text.Layout.getDesiredWidth(label.text, text.indexOf('\n') + 1, text.length, label.paint)
                            return@waitFor false
                        }
                        var bottom = label.totalPaddingTop + layout.getLineBottom(last)
                        var child: View = label
                        while (child !== view) {
                            bottom += child.top
                            val parent = child.parent as ViewGroup
                            if (bottom > parent.height + 1) {
                                pending = "标题底部 $bottom 超出父布局 ${parent.height}"
                                return@waitFor false
                            }
                            child = parent
                        }
                        true
                    }
                    assertEquals(setOf(book.id), Widgets.selected(ctx, id))
                }
            }
        } finally {
            ui { host.stopListening(); host.deleteHost() }
            MonthOptions.save(ctx, display)
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testThemeBackAndColorPicker() {
        check(ctx.packageName.endsWith(".qa"))
        val prefs = ctx.getSharedPreferences("display",0)
        val backdrops = ctx.getSharedPreferences("widgets",0)
        val previousTheme = prefs.getString("theme",null)
        val previousMode = backdrops.getString("back-mode-0",null)
        val previousColor = backdrops.getString("back-color-0",null)
        fun open(): BackdropActivity {
            val intent = android.content.Intent(ctx,BackdropActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val screen = instrumentation.startActivitySync(intent) as BackdropActivity
            waitFor("背景编辑器未显示") { screen.window.decorView.width > 0 }
            return screen
        }
        var screen: BackdropActivity? = null
        try {
            prefs.edit().remove("theme").commit()
            backdrops.edit().remove("back-mode-0").remove("back-color-0").commit()
            assertEquals("frost",ctx.calendarMode())
            assertEquals("solid",Backdrops.read(ctx).mode)
            assertEquals("#DCE7F4",Backdrops.read(ctx).color)
            for (theme in listOf("frost","glass","light","dark")) {
                prefs.edit().putString("theme",theme).commit()
                val a = open()
                screen = a
                val root = a.window.decorView
                ui {
                    val back = find(root,"返回") as android.widget.ImageButton
                    assertTrue(back.background is android.graphics.drawable.GradientDrawable)
                    assertTrue(back.foreground is android.graphics.drawable.RippleDrawable)
                    assertTrue(back.width / ctx.resources.displayMetrics.density >= 48)
                    val code = find(root,"自定义颜色") as android.widget.EditText
                    assertEquals("#DCE7F4",code.text.toString())
                    if (theme == "frost") capture(root, "android-frost-back")
                    find(root,"丁香")!!.performClick()
                    val red = find(root,"红色") as? android.widget.SeekBar ?:
                        (find(root,"红色")!!.parent as ViewGroup).getChildAt(1) as android.widget.SeekBar
                    val start = android.os.SystemClock.uptimeMillis()
                    for ((type, position) in listOf(android.view.MotionEvent.ACTION_DOWN to .85f,
                        android.view.MotionEvent.ACTION_MOVE to .3f, android.view.MotionEvent.ACTION_UP to .3f)) {
                        val event = android.view.MotionEvent.obtain(start,android.os.SystemClock.uptimeMillis(),type,
                            red.width * position, red.height / 2f, 0)
                        try { red.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    assertTrue(code.text.toString().matches(Regex("#[0-9A-F]{2}C9EB")))
                    assertTrue(code.text.toString() != "#D8C9EB")
                    code.setText("#12")
                    assertFalse(find(root,"保存背景")!!.isEnabled)
                    code.setText("#124EAC")
                    assertEquals(18,red.progress)
                    if (theme == "dark") find(root,"保存背景")!!.performClick() else back.performClick()
                }
                waitFor("未关闭背景编辑器") { a.isFinishing || a.isDestroyed }
                assertEquals(if (theme == "dark") "#124EAC" else "#DCE7F4",Backdrops.read(ctx).color)
            }
        } finally {
            ui { screen?.finish() }
            prefs.edit().putString("theme",previousTheme).commit()
            backdrops.edit().putString("back-mode-0",previousMode).putString("back-color-0",previousColor).commit()
        }
    }

    fun testWidgetSystemThemeSwitch() {
        check(ctx.packageName.endsWith(".qa"))
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        val original = shell("cmd uimode night").substringAfterLast(" ").trim()
        check(original in setOf("auto","yes","no")) { "未知系统亮暗模式 $original" }
        val miuiSettings = (instrumentation as InstrumentationTestRunner).arguments.getString("miuiDisplaySettings") == "yes"
        if (miuiSettings) {
            check(original in listOf("yes", "no"))
            shell("am start -W -a android.settings.DISPLAY_SETTINGS")
        }
        fun setMode(mode: String) {
            if (!miuiSettings) {
                shell("cmd uimode night " + mode)
                return
            }
            if (shell("cmd uimode night").endsWith(" " + mode)) return
            val label = if (mode == "yes") "深色模式" else "浅色模式"
            val automation = instrumentation.uiAutomation
            val deadline = android.os.SystemClock.elapsedRealtime() + 6000
            do {
                val root = automation.rootInActiveWindow
                if (root?.packageName == "com.android.settings") {
                    var node = root.findAccessibilityNodeInfosByText(label)
                        .firstOrNull { it.text?.toString() == label }
                    while (node != null && !node.isClickable) node = node.parent
                    if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
                }
                Thread.sleep(100)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            fail("MIUI 显示设置缺少可点击的 $label")
        }
        val host = ui { AppWidgetHost(ctx, 652) }
        val manager = AppWidgetManager.getInstance(ctx)
        val display = ctx.getSharedPreferences("display",0)
        val oldTheme = display.getString("theme",null)
        val ids = mutableListOf<Int>()
        try {
            display.edit().putString("theme","system").commit()
            ui { host.startListening() }
            val views = listOf(MonthWidget::class.java, AgendaWidget::class.java).mapIndexed { index, type ->
                val id = ui { host.allocateAppWidgetId() }
                ids.add(id)
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(ctx,type)))
                if (index == 1) Backdrops.save(ctx,id,obj("mode" to "system"))
                Store.io.submit { Widgets.render(ctx,id,index == 0) }.get()
                ui { host.createView(ctx,id,manager.getAppWidgetInfo(id)) }
            }
            for (night in listOf("yes","no")) {
                setMode(night)
                val ink = android.graphics.Color.parseColor(if (night == "yes") "#F0F3EB" else "#203832")
                waitFor("两个组件未跟随系统 $night", {
                    "系统模式 " + (ctx.resources.configuration.uiMode and 48) + "，标题颜色 " +
                        ui { views.map { it.findViewById<TextView>(R.id.heading)?.currentTextColor?.toUInt()?.toString(16) } }
                }) {
                    views.all { it.findViewById<TextView>(R.id.heading)?.currentTextColor == ink }
                }
            }
        } finally {
            try {
                setMode(original)
            } finally {
                if (miuiSettings) shell("input keyevent KEYCODE_BACK")
                display.edit().putString("theme",oldTheme).commit()
                ui { host.stopListening(); host.deleteHost() }
                ids.forEach { Backdrops.drop(ctx,it) }
            }
        }
    }

    fun testLunarDisplaySelection() {
        db.rows().save(temporaryBook("农历验收", "#248365"))
        val original = MonthOptions.read(ctx)
        val a = launch()
        try {
            waitFor("月历未加载") { a.books.isNotEmpty() && a.root.width > 0 }
            ui { find(a.root,"设置")!!.performClick() }
            waitFor("外观入口未显示") { find(a.root,"外观，" + a.themeName())?.isLaidOut == true }
            ui { find(a.root,"外观，" + a.themeName())!!.performClick() }
            waitFor("月历设置入口未显示") { find(a.root,"显示设置")?.isLaidOut == true }
            ui { (find(a.root,"显示设置")!!.parent as View).performClick() }
            val current = if (!original.lunar) "关闭" else if (original.lunarFormat == "numeric") "数字 · 11/25" else "中文 · 廿五"
            waitFor("农历选项未就绪") { find(a.root,"农历 · " + current)?.isLaidOut == true }
            ui {
                val row = find(a.root,"农历 · " + current) as ViewGroup
                assertTrue(row.getChildAt(0) is android.widget.ImageView)
                row.performClick()
            }
            val choice = if (current == "数字 · 11/25") "中文 · 廿五" else "数字 · 11/25"
            instrumentation.uiAutomation.waitForIdle(300,4000)
            var option = dialogItem(choice)
            while (!option.isClickable) option = requireNotNull(option.parent)
            assertTrue(option.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("农历格式未保存", { MonthOptions.read(ctx).toString() }) {
                MonthOptions.read(ctx).lunar && find(a.root,"农历 · " + choice) != null
            }
        } finally {
            ui { a.finish() }
            MonthOptions.save(ctx,original)
        }
    }

    fun testGlassPaletteAndTransparency() {
        val lilac = GlassPalette(android.graphics.Color.parseColor("#D8C9EB"),false)
        val mint = GlassPalette(android.graphics.Color.parseColor("#B8D8D0"),false)
        assertTrue(lilac.panel != mint.panel && lilac.accent != mint.accent && lilac.ink != mint.ink)
        for (hex in listOf("#DCE7F4","#000000","#808080","#FFFFFF","#722644","#698DD4")) {
            val colors = GlassPalette(android.graphics.Color.parseColor(hex),false)
            for (color in listOf(colors.ink,colors.muted,colors.accent)) {
                val a = android.graphics.Color.luminance(color)
                val b = android.graphics.Color.luminance(colors.panel)
                assertTrue("色彩对比不足 $hex",(maxOf(a,b)+.05)/(minOf(a,b)+.05) >= 4.5)
            }
        }
        val glass = ctx.getDrawable(R.drawable.widget_clear)!!
        val bitmap = Bitmap.createBitmap(240,120,Bitmap.Config.ARGB_8888)
        glass.setBounds(0,0,240,120)
        glass.draw(Canvas(bitmap))
        assertEquals(0,bitmap.getPixel(0,0))
        assertTrue(android.graphics.Color.alpha(bitmap.getPixel(120,60)) in 1..254)
    }

    fun testWidgetEventBackgrounds() {
        check(ctx.packageName.endsWith(".qa"))
        val book = Book("mobile-" + uid(), "颜色验收", "#48B0F4")
        val today = LocalDate.now()
        val colors = linkedMapOf("体检" to "#75578F", "休息" to book.color,
            "12:00-21:00" to "#2EC889", "年假" to book.color)
        fun sameDay(title: String) = title == "体检" || title == "休息"
        val shiftId = uid()
        val host = ui { AppWidgetHost(ctx, 9071) }
        val manager = AppWidgetManager.getInstance(ctx)
        val device = DeviceCommands(ctx)
        val widgets = mutableListOf<Int>()
        var screen: BackdropActivity? = null
        var app: MainActivity? = null
        try {
            db.rows().save(book)
            for ((title, color) in colors) {
                val date = if (sameDay(title)) today else today.plusDays(2)
                val event = obj("title" to title, "span" to obj("kind" to "date",
                    "start" to date.toString(), "end" to date.plusDays(1).toString()))
                if (color != book.color) event.put("color", color)
                requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
                    "operationId" to uid(), "eventId" to if (title == "12:00-21:00") shiftId else uid(), "event" to event)))
            }
            ui { host.startListening() }
            val views = listOf(MonthWidget::class.java, AgendaWidget::class.java).map { provider ->
                val id = ui { host.allocateAppWidgetId() }
                widgets.add(id)
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(ctx, provider)))
                Widgets.save(ctx, id, setOf(book.id))
                manager.updateAppWidgetOptions(id, Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 450)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 450)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 480)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 480)
                })
                val args = obj("widgetId" to id)
                assertTrue(device.run("background.detail", args).getBoolean("eventBackground"))
                device.run("background.update", args.put("mode","solid")
                    .put("color", if (provider == MonthWidget::class.java) "#DCE7F4" else "#192333"))
                ui { host.createView(ctx, id, manager.getAppWidgetInfo(id)) }
            }
            fun labels(root: View): List<TextView> = when (root) {
                is TextView -> listOf(root)
                is ViewGroup -> (0 until root.childCount).flatMap { labels(root.getChildAt(it)) }
                else -> emptyList()
            }
            fun verify(index: Int, enabled: Boolean) {
                waitFor("组件 ${widgets[index]} 的事件颜色与开关不符") {
                    val root = views[index]
                    val density = ctx.resources.displayMetrics.density
                    val width = (450 * density).toInt()
                    val height = (480 * density).toInt()
                    root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, width, height)
                    val edgePairs = mutableSetOf<Pair<Int, Int>>()
                    val widths = mutableListOf<Int>()
                    val titles = labels(root).filter { it.id == R.id.line }
                    val expected = colors.filterKeys { index != 0 || sameDay(it) || today.plusDays(2).month == today.month }
                    // Draw once so all event backgrounds are checked in the same composed host frame.
                    val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        root.draw(Canvas(frame))
                        expected.all { (title, hex) ->
                            val label = titles.firstOrNull { it.text.toString().replace("\n","") == title } ?: return@all false
                            val bounds = android.graphics.Rect(0, 0, label.width, label.height)
                            root.offsetDescendantRectToMyCoords(label, bounds)
                            if (bounds.isEmpty || bounds.left < 0 || bounds.top < 0 || bounds.right > width || bounds.bottom > height) return@all false
                            if (index == 1 || sameDay(title)) edgePairs.add(bounds.left to bounds.right)
                            widths.add(bounds.width())
                            val track = ((label.parent as View).parent as View)
                            if (label.width != track.width - track.paddingLeft - track.paddingRight) return@all false
                            val color = android.graphics.Color.parseColor(hex)
                            val bg = (label.background as? android.graphics.drawable.ColorDrawable)?.color
                            val directFill = enabled && android.os.Build.VERSION.SDK_INT >= 31
                            if (bg != (if (directFill) color else android.graphics.Color.TRANSPARENT)) return@all false
                            if (enabled && label.currentTextColor != onColor(color)) return@all false
                            val pixels = IntArray(bounds.width() * bounds.height())
                            frame.getPixels(pixels, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
                            (pixels.count { it == color } > pixels.size / 2) == enabled
                        } && edgePairs.size == 1 && widths.max() - widths.min() <= 1
                    } finally { frame.recycle() }
                }
            }
            verify(0, true)
            verify(1, true)
            ui {
                capture(views[0], "month-event-colors")
                capture(views[1], "agenda-event-colors")
            }
            val launcherId = (instrumentation as InstrumentationTestRunner).arguments.getString("launcherMonthId")
            if (launcherId != null) verifyLauncherColors(launcherId.toInt(), book, colors.filterKeys(::sameDay))
            val foreground = launch()
            app = foreground
            colors["休息"] = "#1686A9"
            colors["年假"] = colors.getValue("休息")
            device.run("calendar.update", obj("calendarId" to book.id, "operationId" to uid(),
                "name" to book.name, "color" to colors.getValue("休息")))
            verify(0, true)
            verify(1, true)
            colors["12:00-21:00"] = "#E34D69"
            val record = JSONObject(db.rows().entry(book.id, shiftId)!!.json)
            val edit = obj("v" to 1, "op" to "event.replace", "calendarId" to book.id, "eventId" to shiftId,
                "operationId" to uid(), "baseVersion" to record.getLong("version"),
                "event" to record.getJSONObject("event").put("color", colors.getValue("12:00-21:00")))
            ui { foreground.execute(book, edit) }
            verify(0, true)
            verify(1, true)
            fun editor(): BackdropActivity {
                val monitor = instrumentation.addMonitor(BackdropActivity::class.java.name, null, false)
                try {
                    ui { foreground.startActivity(android.content.Intent(foreground, BackdropActivity::class.java)
                        .putExtra("widgetId", widgets[0])) }
                    val activity = instrumentation.waitForMonitorWithTimeout(monitor, 6000) as? BackdropActivity
                        ?: error("组件外观页未打开")
                    waitFor("组件外观页未就绪") { find(activity.window.decorView, "事件彩色背景")?.isLaidOut == true }
                    screen = activity
                    return activity
                } finally { instrumentation.removeMonitor(monitor) }
            }
            fun toggle(activity: BackdropActivity) = ui {
                val switch = find(activity.window.decorView, "事件彩色背景") as android.widget.Switch
                assertTrue(switch.isChecked)
                switch.performClick()
            }
            val cancelled = editor()
            toggle(cancelled)
            ui { cancelled.finish() }
            instrumentation.waitForIdleSync()
            val saved = editor()
            toggle(saved)
            ui { find(saved.window.decorView, "保存外观")!!.performClick() }
            verify(0, false)
            verify(1, true)
            for ((index,id) in widgets.withIndex()) {
                assertEquals(setOf(book.id), Widgets.selected(ctx,id))
                assertEquals(index == 1, device.run("background.detail",obj("widgetId" to id)).getBoolean("eventBackground"))
            }
            device.run("background.update", obj("widgetId" to widgets[0], "eventBackground" to true))
            device.run("background.update", obj("widgetId" to widgets[1], "mode" to "system", "eventBackground" to false))
            verify(0, true)
            verify(1, false)
            assertFalse(device.run("background.detail",obj()).has("eventBackground"))
            assertTrue(runCatching { device.run("background.update",obj("eventBackground" to false)) }.isFailure)
        } finally {
            ui { screen?.finish(); app?.finish(); host.stopListening(); host.deleteHost() }
            widgets.forEach { Widgets.drop(ctx,it) }
            device.run("calendar.delete",obj("calendarId" to book.id,"operationId" to uid()))
        }
    }

    // Optional real-launcher check. Start on the home page containing the chosen QA month widget.
    private fun verifyLauncherColors(id: Int, book: Book, colors: Map<String, String>) {
        check(Account.read(ctx) == null && Widgets.installed(ctx)[id] == "month" && Backdrops.eventBackground(ctx, id))
        val original = Widgets.selected(ctx, id)
        val display = MonthOptions.read(ctx)
        val manager = AppWidgetManager.getInstance(ctx)
        val options = manager.getAppWidgetOptions(id)
        val heightKey = AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT
        check(options.containsKey(heightKey))
        val automation = instrumentation.uiAutomation
        val serviceInfo = automation.serviceInfo
        val oldFlags = serviceInfo.flags
        var observed = ""
        try {
            serviceInfo.flags = oldFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            automation.serviceInfo = serviceInfo
            MonthOptions.save(ctx, display.copy(fontSize = 12))
            manager.updateAppWidgetOptions(id, Bundle(options).apply { putInt(heightKey, maxOf(450, options.getInt(heightKey))) })
            Widgets.save(ctx, id, setOf(book.id))
            Widgets.render(ctx, id, true)
            repeat(40) {
                val root = automation.rootInActiveWindow
                if (root != null && root.packageName != ctx.packageName) {
                    val rows = mutableListOf<AccessibilityNodeInfo>()
                    fun collect(node: AccessibilityNodeInfo) {
                        if (node.viewIdResourceName == ctx.packageName + ":id/line") rows.add(node)
                        for (i in 0 until node.childCount) node.getChild(i)?.let(::collect)
                    }
                    collect(root)
                    val screenshot = automation.takeScreenshot()
                    if (screenshot != null) try {
                        val chips = android.graphics.Rect()
                        val matches = colors.all { (title, hex) ->
                            val candidates = rows.filter { it.text?.toString() == title }
                            observed = "${root.packageName}, $title, ${rows.size} titles, ${candidates.size} matches"
                            candidates.any { node ->
                                val bounds = android.graphics.Rect()
                                node.getBoundsInScreen(bounds)
                                if (node.text?.toString() != title || bounds.isEmpty ||
                                    !bounds.intersect(0, 0, screenshot.width, screenshot.height)) return@any false
                                val pixels = IntArray(bounds.width() * bounds.height())
                                screenshot.getPixels(pixels, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
                                val color = android.graphics.Color.parseColor(hex)
                                val matchesColor = pixels.count { it == color } > pixels.size / 2
                                observed += ", $bounds, sample=${Integer.toHexString(pixels[pixels.size / 2])}"
                                if (matchesColor) chips.union(bounds)
                                matchesColor
                            }
                        }
                        if (matches) {
                            if ((instrumentation as InstrumentationTestRunner).arguments.getString("snapshots") == "yes") {
                                val crop = Bitmap.createBitmap(screenshot, chips.left, chips.top, chips.width(), chips.height())
                                try {
                                    File(ctx.filesDir, "launcher-event-colors.png").outputStream().use {
                                        crop.compress(Bitmap.CompressFormat.PNG, 100, it)
                                    }
                                } finally { crop.recycle() }
                            }
                            return
                        }
                    } finally { screenshot.recycle() }
                }
                Thread.sleep(200)
            }
            fail("当前桌面的「体检」和「休息」未显示各自的事件色 ($observed)")
        } finally {
            serviceInfo.flags = oldFlags
            automation.serviceInfo = serviceInfo
            MonthOptions.save(ctx, display)
            if (original != null) Widgets.save(ctx, id, original)
            else ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE).edit().remove("books-$id").commit()
            manager.updateAppWidgetOptions(id, options)
            Widgets.render(ctx, id, true)
        }
    }

    fun testWidgetBackdropIsolation() {
        check(ctx.packageName.endsWith(".qa"))
        val monthId = 910401
        val agendaId = 910402
        try {
            assertEquals("follow",Backdrops.read(ctx,monthId).mode)
            val photo = Bitmap.createBitmap(40,20,Bitmap.Config.ARGB_8888)
            photo.eraseColor(android.graphics.Color.MAGENTA)
            val data = android.util.Base64.encodeToString(Backdrops.encode(photo),android.util.Base64.NO_WRAP)
            Backdrops.save(ctx,monthId,obj("mode" to "photo","image" to data))
            val source = Backdrops.read(ctx,monthId)
            assertTrue(source.photo.isNotEmpty())
            Backdrops.save(ctx,agendaId,obj("mode" to "solid","color" to "#294658"))
            val solid = Backdrops.art(ctx,Backdrops.resolve(ctx,agendaId),160,75,true,agendaId)
            assertEquals(android.graphics.Color.parseColor("#294658"),solid.getPixel(80,37))
            val blurred = Backdrops.art(ctx,source,160,80,true,monthId)
            assertTrue(android.graphics.Color.alpha(blurred.getPixel(80,40)) in 200..254)
            val rounded = Backdrops.widgetTexture(ctx, source, monthId, 320, 160)
            assertEquals(0, rounded.getPixel(0, 0))
            assertEquals(blurred.getPixel(80, 40), rounded.getPixel(80, 40))
            assertTrue(runCatching { Backdrops.save(ctx,agendaId,obj("mode" to "photo")) }.isFailure)
            assertEquals("solid",Backdrops.read(ctx,agendaId).mode)
            Backdrops.save(ctx,monthId,obj("mode" to "follow"))
            assertEquals(Backdrops.followed(ctx),Backdrops.resolve(ctx,monthId))
            Backdrops.save(ctx,monthId,obj("mode" to "photo"))
            assertEquals(source,Backdrops.read(ctx,monthId))
        } finally {
            Backdrops.drop(ctx,monthId)
            Backdrops.drop(ctx,agendaId)
        }
    }

    fun testSettingsAndWidgets() {
        val icon = ctx.getDrawable(ctx.applicationInfo.icon) as android.graphics.drawable.AdaptiveIconDrawable
        assertEquals(android.graphics.Color.rgb(21, 93, 79),
            (icon.background as android.graphics.drawable.ColorDrawable).color)
        val book = sample()
        for (theme in listOf("light", "dark", "frost", "glass")) {
            ctx.getSharedPreferences("display", 0).edit().putString("theme", theme).commit()
            val a = launch()
            try {
                waitFor("月历未显示") { a.books.any { it.id == book.id } && a.root.width > 0 }
                waitFor("$theme 主题的月历色条与保存的事件色不一致") {
                    val slot = a.slots.firstOrNull { it.cal == book.id && it.title == "门店早班" } ?: return@waitFor false
                    val desc = slot.title + " " + slot.span.label(java.time.ZoneId.systemDefault())
                    val chip = find(a.root, desc) as? TextView ?: return@waitFor false
                    if (chip.width < 2 || chip.height < 2) return@waitFor false
                    val bitmap = Bitmap.createBitmap(chip.width, chip.height, Bitmap.Config.ARGB_8888)
                    try {
                        chip.background.draw(Canvas(bitmap))
                        val saved = android.graphics.Color.parseColor(slot.color)
                        bitmap.getPixel(chip.width / 2, chip.height / 2) == saved && chip.currentTextColor == onColor(saved)
                    } finally { bitmap.recycle() }
                }
                ui {
                    assertEquals(theme in setOf("frost","glass"), a.frosted)
                    if (theme == "dark") capture(a.root, "android-month")
                    find(a.root, "设置")!!.performClick()
                }
                waitFor("设置卡片未显示") {
                    var page = find(a.root, "导入日历") ?: return@waitFor false
                    while (page.parent !is PageHost) page = page.parent as View
                    page.isLaidOut && page.alpha == 1f && page.translationY == 0f
                }
                ui { capture(a.root, "android-settings-" + theme) }
                for ((card, row) in
                    listOf(
                        "导入日历" to "识别手机系统日历",
                        "账号与同步" to (if (Account.read(ctx)==null) "发现局域网服务器" else "立即同步"),
                        "日历助手" to "配置个人模型",
                        "桌面组件" to "添加近期日程到桌面",
                        ("外观，" + a.themeName()) to "显示设置",
                        "日程通知" to "选择提醒日历",
                    )) {
                    ui { find(a.root, card)!!.performClick() }
                    waitFor("缺少设置入口 " + row) { find(a.root, row) != null }
                    if (row == "显示设置") {
                        ui { (find(a.root,row)!!.parent as View).performClick() }
                        waitFor("未打开月历显示") { find(a.root, "月历字号 · 标准") != null }
                        ui { a.onBackPressed() }
                        waitFor("未返回外观") { find(a.root, "显示设置") != null }
                    }
                    ui { a.onBackPressed() }
                    waitFor("未回到设置首页") { find(a.root, "外观") != null }
                }
            } finally {
                ui { a.finish() }
                instrumentation.waitForIdleSync()
            }
        }
    }

    fun testWidgetLayouts() {
        val book = sample()
        val host = ui { AppWidgetHost(ctx, 608) }
        val manager = AppWidgetManager.getInstance(ctx)
        try {
            ui { host.startListening() }
            for (month in listOf(true, false)) {
                val provider =
                    ComponentName(
                        ctx,
                        if (month) MonthWidget::class.java else AgendaWidget::class.java,
                    )
                val id = ui { host.allocateAppWidgetId() }
                assertTrue("组件绑定授权", manager.bindAppWidgetIdIfAllowed(id, provider))
                Widgets.save(ctx, id, setOf(book.id))
                for (size in listOf(340 to (if (month) 265 else 218), 160 to 110)) {
                    val (w, h) = size
                    val solid = month == (w == 340)
                    Backdrops.save(ctx, id, obj("mode" to if (solid) "solid" else "frost", "color" to "#294658"))
                    val options =
                        Bundle().apply {
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w)
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h)
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                        }
                    manager.updateAppWidgetOptions(id, options)
                    Store.io.submit { Widgets.render(ctx, id, month) }.get()
                    val view = ui { host.createView(ctx, id, manager.getAppWidgetInfo(id)) }
                    waitFor("系统没有应用组件布局") {
                        (view.findViewById<ViewGroup>(R.id.items)?.childCount ?: 0) > 0
                    }
                    ui {
                        val density = ctx.resources.displayMetrics.density
                        val width = (w * density).toInt()
                        val height = (h * density).toInt()
                        view.measure(
                            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                        )
                        view.layout(0, 0, width, height)
                        // A software canvas exposes square fills even when clipToOutline is set.
                        val backdrop = view.findViewById<View>(R.id.backdrop)
                        val bitmap = Bitmap.createBitmap(backdrop.width, backdrop.height, Bitmap.Config.ARGB_8888)
                        try {
                            backdrop.draw(Canvas(bitmap))
                            for (x in listOf(0, bitmap.width - 1)) for (y in listOf(0, bitmap.height - 1)) {
                                assertEquals("组件四角应露出壁纸", 0, bitmap.getPixel(x, y))
                            }
                            val center = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                            if (solid) assertEquals(android.graphics.Color.parseColor("#294658"), center)
                            else assertTrue(android.graphics.Color.alpha(center) in 200..254)
                        } finally {
                            bitmap.recycle()
                        }
                        assertTrue(
                            view.findViewById<View>(R.id.setup).isShown ||
                                view.findViewById<View>(R.id.setup).width > 0
                        )
                        val items = view.findViewById<ViewGroup>(R.id.items)
                        assertTrue(items.height > 0)
                        assertTrue(
                            items.getChildAt(items.childCount - 1).bottom <= items.height + 1
                        )
                        if (!month) {
                            val date = items.getChildAt(0).findViewById<TextView>(R.id.agenda_day)
                            assertEquals("今天", date.text.toString())
                            assertTrue(date.height >= date.lineHeight)
                            if (w == 340) {
                                val lastTime =
                                    items
                                        .getChildAt(items.childCount - 1)
                                        .findViewById<TextView>(R.id.agenda_time)
                                assertTrue("末行班次时间被裁切", lastTime.height >= lastTime.lineHeight - 2)
                            }
                            val firstTitle = items.getChildAt(0).findViewById<TextView>(R.id.line)
                            assertTrue(firstTitle.text.startsWith("门店早班"))
                        } else {
                            val day =
                                items
                                    .getChildAt(items.childCount - 1)
                                    .findViewById<TextView>(R.id.d0)
                            assertTrue("底部日期被裁切", day.height >= day.lineHeight - 2)
                        }
                        if (w == 340)
                            capture(
                                backdrop.parent as View,
                                if (month) "android-month-widget" else "android-agenda-widget",
                            )
                    }
                }
            }
        } finally {
            ui {
                host.stopListening()
                host.deleteHost()
            }
        }
    }

    fun testWidgetTodayBadge() {
        check(ctx.packageName.endsWith(".qa"))
        val book = Book("mobile-" + uid(), "今日徽标验收", "#358467")
        val host = ui { AppWidgetHost(ctx, 9083) }
        val manager = AppWidgetManager.getInstance(ctx)
        val id = ui { host.allocateAppWidgetId() }
        val today = LocalDate.now()
        val original = MonthOptions.read(ctx)
        try {
            db.rows().save(book)
            val span = obj("kind" to "date", "start" to today.toString(), "end" to today.plusDays(1).toString())
            requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
                "operationId" to uid(), "eventId" to uid(), "event" to obj("title" to "早班", "span" to span))))
            ui { host.startListening() }
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(ctx, MonthWidget::class.java)))
            for (theme in listOf("light", "dark", "glass")) {
                val compact = theme == "glass"
                val width = if (compact) 160 else 550
                val height = when (theme) { "light" -> 510; "dark" -> 200; else -> 110 }
                val options = MonthOptions(lunar = !compact, holidayRegion = "off",
                    lunarFormat = if (theme == "dark") "numeric" else "text")
                MonthOptions.save(ctx, options)
                val lunar = if (options.lunar) DateNotes.lunar(today, options.lunarFormat) else ""
                val paper = if (theme == "light") "#DCE7F4" else "#23302C"
                Widgets.save(ctx, id, if (compact) emptySet() else setOf(book.id))
                Backdrops.save(ctx, id, obj("mode" to if (compact) "glass" else "solid", "color" to paper))
                manager.updateAppWidgetOptions(id, Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
                })
                Store.io.submit { Widgets.render(ctx, id, true) }.get()
                val root = ui { host.createView(ctx, id, manager.getAppWidgetInfo(id)) }
                waitFor("未加载 $theme 月历") {
                    (root.findViewById<ViewGroup>(R.id.items)?.childCount ?: 0) > 0
                }
                ui {
                    val density = ctx.resources.displayMetrics.density
                    val w = (width * density).toInt()
                    val h = (height * density).toInt()
                    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, w, h)
                    val items = root.findViewById<ViewGroup>(R.id.items)
                    val days = (0 until items.childCount).flatMap { weekIndex ->
                        val row = items.getChildAt(weekIndex) as ViewGroup
                        (0 until row.childCount).map { row.getChildAt(it) }
                    }
                    val marked = days.single { it.contentDescription?.toString()?.split('，')?.contains("今天") == true }
                    val expectedDescription = listOf(today.toString(), "今天", lunar, if (compact) "" else "早班")
                        .filter { it.isNotEmpty() }.joinToString("，")
                    assertEquals(expectedDescription, marked.contentDescription)
                    val row = marked.parent as ViewGroup
                    val dates = dateNumbers(row)
                    val badge = dates[options.lead(today)]
                    assertEquals("高亮应仅包含公历日号", today.dayOfMonth.toString(), badge.text.toString())
                    assertEquals("应只高亮一天", listOf(badge), dates.filter { it.background != null })
                    assertEquals("高亮改变了日期基线", 1, dates.map { boundsIn(row, it).top + it.baseline }.distinct().size)

                    val frame = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
                    try {
                        val bounds = android.graphics.Rect(0, 0, row.width, row.height)
                        root.offsetDescendantRectToMyCoords(row, bounds)
                        val canvas = Canvas(frame)
                        canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                        root.draw(canvas)
                        val cell = boundsIn(row, badge)
                        cell.bottom = minOf(cell.bottom, row.height)
                        val pixels = IntArray(cell.width() * cell.height())
                        frame.getPixels(pixels, 0, cell.width(), cell.left, cell.top, cell.width(), cell.height())
                        // On a compact badge the digits and the rim together can occupy more
                        // pixels than the fill. Sample the two drawn colors independently.
                        val fill = (badge.background.current as android.graphics.drawable.GradientDrawable).color!!.defaultColor
                        val fillPixels = pixels.count { it == fill }
                        val inkPixels = pixels.count { it == badge.currentTextColor }
                        val diagnostics = "$theme $cell 字色=%08X (%d) 填色=%08X (%d/%d) 底色=$paper"
                            .format(badge.currentTextColor, inkPixels, fill, fillPixels, pixels.size)
                        fun contrast(a: Int, b: Int): Double {
                            val x = android.graphics.Color.luminance(a)
                            val y = android.graphics.Color.luminance(b)
                            return (maxOf(x, y) + .05) / (minOf(x, y) + .05)
                        }
                        if ((instrumentation as InstrumentationTestRunner).arguments.getString("snapshots") == "yes") {
                            File(ctx.filesDir, "android-widget-today-$theme.png").outputStream().use {
                                frame.compress(Bitmap.CompressFormat.PNG, 100, it)
                            }
                        }
                        assertTrue("今日徽标底色覆盖不足 $diagnostics", fillPixels > pixels.size / if (compact) 6 else 4)
                        assertTrue("今日字色未绘出 $diagnostics", inkPixels > 0)
                        assertEquals(diagnostics, 255, android.graphics.Color.alpha(fill))
                        assertTrue("今日数字与徽标对比不足 $diagnostics", contrast(badge.currentTextColor, fill) >= 4.5)
                        assertTrue("今日徽标与背景对比不足 $diagnostics", contrast(android.graphics.Color.parseColor(paper), fill) >= 3)
                        val note = marked.findViewById<TextView>(R.id.widget_day_note)
                        if (options.lunar) {
                            assertNotNull("开启农历时应在徽标外显示注释", note)
                            assertEquals(View.VISIBLE, note.visibility)
                            // A short widget can append the event dot to the annotation.
                            assertEquals(lunar, note.text.toString().trim().removeSuffix("·"))
                            val noteBounds = boundsIn(row, note)
                            assertFalse("农历与公历徽标重叠 $theme $cell $noteBounds", android.graphics.Rect.intersects(cell, noteBounds))
                            if (theme == "light") {
                                assertTrue("宽高足够时农历应在下一行", noteBounds.top >= cell.bottom)
                                val event = marked.findViewById<TextView>(R.id.line)
                                assertEquals("早班", event.text.toString())
                                assertTrue("农历遮挡班次", boundsIn(row, event).top >= noteBounds.bottom)
                            } else assertTrue("矮组件应将数字农历排在日号旁", noteBounds.left >= cell.right && noteBounds.top < cell.bottom)
                            val notePixels = IntArray(note.width * note.height)
                            frame.getPixels(notePixels, 0, note.width, noteBounds.left, noteBounds.top, note.width, note.height)
                            assertFalse("农历区域仍有今天的填色", notePixels.any { it == fill })
                            assertTrue("宿主未画出农历文字 $theme $noteBounds", notePixels.any { it == note.currentTextColor })
                        } else assertTrue("关闭农历后不应有注释", note == null || note.visibility != View.VISIBLE || note.text.isEmpty())
                    } finally { frame.recycle() }
                }
            }
        } finally {
            MonthOptions.save(ctx, original)
            ui { host.stopListening(); host.deleteHost() }
            Widgets.drop(ctx, id)
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }
}
