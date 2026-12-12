package org.timepin.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.time.YearMonth
import java.time.ZoneId
import org.json.JSONObject

class CalendarFilesTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val db get() = Store.get(ctx)
    private val fixture = """
        BEGIN:VCALENDAR
        VERSION:2.0
        BEGIN:VEVENT
        UID:ny-weekly
        SUMMARY:测试周会
        DTSTART;TZID=America/New_York:20260302T093000
        DTEND;TZID=America/New_York:20260302T103000
        RRULE:FREQ=WEEKLY;COUNT=4
        EXDATE;TZID=America/New_York:20260309T093000
        END:VEVENT
        BEGIN:VEVENT
        UID:ny-weekly
        RECURRENCE-ID;TZID=America/New_York:20260316T093000
        DTSTART;TZID=America/New_York:20260317T113000
        DTEND;TZID=America/New_York:20260317T123000
        SUMMARY:测试周会
        END:VEVENT
        BEGIN:VEVENT
        UID:test-free
        SUMMARY:=休息
        DTSTART;VALUE=DATE:20260321
        DTEND;VALUE=DATE:20260322
        DESCRIPTION:换行\n备注\,保留
        X-TIMEPIN-COLOR:#123456
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("\n","\r\n") + "\r\n"

    private fun checkBatch(source: JSONObject) {
        val rows = source.getJSONArray("rows").objects()
        assertEquals(2, rows.size)
        val agenda = rows.single { it.getString("externalId") == "uid-" + hash("ny-weekly").take(32) }.getJSONObject("event")
        assertEquals("America/New_York", agenda.getJSONObject("span").getString("zone"))
        assertEquals("2026-03-23", agenda.getJSONObject("repeat").getString("until"))
        val changes = agenda.getJSONArray("exceptions").objects()
        assertTrue(changes.first().getBoolean("cancel"))
        assertEquals("2026-03-17T11:30:00-04:00", changes.last().getJSONObject("move").getString("start"))
        val rest = rows.single { it.getJSONObject("event").getString("title") == "=休息" }.getJSONObject("event")
        assertEquals("换行\n备注,保留", rest.getString("notes"))
        assertEquals("#123456", rest.getString("color"))
    }

    private fun tap(label: String) {
        fun locate(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) locate(node.getChild(i))?.let { return it }
            return null
        }
        repeat(100) {
            var node = locate(instrumentation.uiAutomation.rootInActiveWindow)
            while (node != null && !node.isClickable) node = node.parent
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            Thread.sleep(75)
        }
        error("无法点击 $label")
    }

    fun testPagedConfirmation() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val book = Book("mobile-" + uid(), "分页验收", "#278B77")
        db.rows().save(book)
        val rows = (1..41).map { i -> obj("externalId" to "item-$i",
            "event" to obj("title" to "第${i}项", "span" to Span("date", "2027-01-01","2027-01-02").json())) }
        val batch = obj("source" to "ics", "rows" to org.json.JSONArray(rows))
        val app = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync { app.previewShiftBatch(book, batch) {} }
            tap("新增 · 2027-01-01\n第1项 · 全天")
            tap("下一页")
            tap("新增 · 2027-01-01\n第41项 · 全天")
            tap("确认导入")
            for (i in 0 until 80) {
                if (db.rows().liveCount(book.id) > 0) break
                Thread.sleep(60)
            }
            val names = db.rows().live(book.id).map { JSONObject(it.json).getJSONObject("event").getString("title") }
            assertEquals(39, names.size)
            assertFalse(names.contains("第1项") || names.contains("第41项"))
        } finally {
            instrumentation.runOnMainSync { app.finish() }
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testPickerAndOfflineExports() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val book = Book("mobile-" + uid(), "文件验收", "#278B77")
        db.rows().save(book)
        val source = uid()
        val output = uid()
        val inputUri = CalendarMedia.cameraUri(ctx, source)
        val outputUri = CalendarMedia.cameraUri(ctx, output)
        ctx.contentResolver.openOutputStream(inputUri)!!.use { it.write(fixture.toByteArray()) }
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                val uri = when (intent.action) {
                    Intent.ACTION_OPEN_DOCUMENT -> inputUri
                    Intent.ACTION_CREATE_DOCUMENT -> outputUri
                    else -> return null
                }
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        instrumentation.addMonitor(picker)
        var screen: MainActivity? = null
        try {
            val preview = LocalIcs.preview(fixture, "UTC").getJSONObject("batch")
            checkBatch(preview)
            for (bad in listOf("FREQ=WEEKLY;BYDAY=MO,TU", "FREQ=HOURLY", "FREQ=MONTHLY;BYSETPOS=1")) {
                assertTrue(runCatching { LocalIcs.preview(fixture.replace("FREQ=WEEKLY;COUNT=4", bad), "UTC") }.isFailure)
            }
            val app = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            screen = app
            instrumentation.runOnMainSync { CalendarFiles(app.planner).open(book) }
            tap("导入 ICS")
            tap("选择文件")
            tap("确认导入")
            for (i in 0 until 80) {
                if (db.rows().liveCount(book.id) == 2) break
                Thread.sleep(60)
            }
            assertEquals(2, db.rows().liveCount(book.id))
            tap("整本导出 ICS")
            var raw = ""
            for (i in 0 until 80) {
                raw = ctx.contentResolver.openInputStream(outputUri)!!.bufferedReader().use { it.readText() }
                if (raw.contains("END:VCALENDAR")) break
                Thread.sleep(60)
            }
            val exported = LocalIcs.preview(raw, "UTC").getJSONObject("batch").getJSONArray("rows").objects()
            assertEquals(2, exported.size)
            assertEquals(2, exported.single { it.getJSONObject("event").has("repeat") }.getJSONObject("event").getJSONArray("exceptions").length())
            val month = YearMonth.of(2026, 3)
            val zone = ZoneId.of("America/New_York")
            val slots = db.agenda(listOf(book), month.atDay(1), month.plusMonths(1).atDay(1), zone)
            assertEquals(4, slots.size)
            val print = CalendarPrint(book, month, MonthOptions.read(ctx), slots, zone)
            val bytes = ByteArrayOutputStream()
            print.csv(bytes)
            assertTrue(bytes.toString("UTF-8").contains("'=休息"))
            bytes.reset()
            print.pdf(bytes)
            assertTrue(bytes.toByteArray().take(4).toByteArray().contentEquals("%PDF".toByteArray()))
            bytes.reset()
            print.png(bytes)
            val bitmap = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
            assertTrue(bitmap.width > 1000)
            bitmap.recycle()
        } finally {
            screen?.let { instrumentation.runOnMainSync { it.finish() } }
            instrumentation.removeMonitor(picker)
            CalendarMedia.clearCamera(ctx, source)
            CalendarMedia.clearCamera(ctx, output)
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testServerConversion() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val url = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl")!!
        require(url.startsWith("http://127.0.0.1:"))
        val a = Account.register(ctx, url, "Ics" + uid().take(8), "file-qa-password", "")
        try {
            val cal = a.api("state").getJSONArray("calendars").getJSONObject(0).getString("id")
            val sync = Sync(ctx, db, a)
            sync.all()
            val book = db.rows().book(cal)!!
            val device = DeviceCommands(ctx)
            val scan = obj("calendarId" to cal, "content" to fixture, "timeZone" to "UTC")
            val batch = device.run("ics.preview", scan).getJSONObject("batch")
            checkBatch(batch)
            val commit = obj("calendarId" to cal, "v" to 1, "op" to "import.commit", "batch" to batch, "operationId" to uid())
            repeat(2) { requireOk(Commands(db).run(book, commit, a)) }
            sync.syncBook(cal)
            val reply = device.run("ics.export", obj("calendarId" to cal))
            assertEquals(2, reply.getInt("count"))
            val parsed = LocalIcs.preview(reply.getString("content"), "UTC")
            assertEquals(2, parsed.getJSONObject("batch").getJSONArray("rows").length())
            assertEquals(0, device.run("subscription.list", obj("calendarId" to cal)).getJSONArray("items").length())
            assertTrue(runCatching { device.run("subscription.add", obj("calendarId" to cal, "operationId" to uid(),
                "name" to "拒绝私网", "timeZone" to "UTC", "url" to "https://127.0.0.1/private.ics")) }.isFailure)
        } finally {
            Sync.logout(ctx, db, a)
        }
    }
}
