package org.timepin.app

import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class ShiftCommandsTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val zone = ZoneId.of("Asia/Shanghai")
    private val date = LocalDate.parse("2026-11-17")
    private fun work(start: String = "22:00", end: String = "06:00", pause: Int = 30, tz: String = zone.id) =
        obj("kind" to "work", "start" to start, "end" to end, "breakMinutes" to pause, "zone" to tz)
    private fun template(id: String = "night") = obj("id" to id, "name" to "夜班", "color" to "#277788",
        "shift" to work(), "operationId" to uid(), "baseVersion" to 0, "reminderMinutes" to JSONArray().put(30))
    private fun day(title: String, on: LocalDate = date) =
        obj("title" to title, "span" to Span("date", on.toString(), on.plusDays(1).toString()).json())

    private fun fixture(run: (Store, Book) -> Unit) {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val db = Room.inMemoryDatabaseBuilder(ctx, Store::class.java).build()
        val b = Book("mobile-" + uid(), "轮班验收", "#446688")
        try {
            db.rows().save(b)
            run(db, b)
        } finally { db.close() }
    }

    private fun storeEvent(db: Store, b: Book, event: JSONObject) {
        requireOk(Commands(db).run(b, obj("op" to "event.create", "v" to 1, "calendarId" to b.id,
            "eventId" to uid(), "operationId" to uid(), "event" to event)))
    }

    fun testLocalTemplates() = fixture { db, b ->
        fun api(op: String, args: JSONObject = obj()) = plannerRequest(ctx, b, null, op, args, db)
        val create = template()
        val first = api("shift.save", create)
        assertEquals(canonical(first), canonical(api("shift.save", create)))
        val update = template().put("name", "大夜班").put("baseVersion", 1)
        assertEquals(first.getLong("seq"), api("shift.save", update).getLong("seq"))
        assertTrue(runCatching { api("shift.save", template()) }.isFailure)
        assertTrue(runCatching { api("shift.save", template("rest").put("shift", obj("kind" to "rest"))) }.isFailure)
        assertTrue(runCatching { api("shift.save", template("bad").put("shift", work(pause = 480))) }.isFailure)
        repeat(50) { api("shift.save", template("id-$it")) }
        val page = api("shift.list")
        assertTrue(page.getBoolean("more"))
        assertEquals(50, page.array("items").length())
        val last = api("shift.list", obj("before" to page.getLong("nextBefore"))).array("items").objects().single()
        assertEquals("大夜班", last.getString("name"))
        val delete = obj("id" to "night", "baseVersion" to 2, "operationId" to uid())
        db.rows().save(b.copy(role = "contributor"))
        assertTrue(runCatching { api("shift.delete", delete) }.isFailure)
        db.rows().save(b)
        assertTrue(api("shift.delete", delete).getBoolean("ok"))
        assertTrue(api("shift.delete", delete).getBoolean("ok"))
        assertTrue(runCatching { api("shift.save", template()) }.isFailure)
        assertFalse(api("shift.list").getBoolean("more"))
    }

    fun testStatisticsAndCompatibility() = fixture { db, b ->
        val night = day("夜班").put("shift", work()).put("shiftVersion", 1)
        val renamed = preservePlannerDetails(day("旧端改名"), night)
        assertEquals("work", renamed.getJSONObject("shift").getString("kind"))
        assertEquals(1, renamed.getInt("shiftVersion"))
        assertFalse(preservePlannerDetails(day("清除").put("shiftVersion", 1), night).has("shift"))
        val range = day("多日")
        range.getJSONObject("span").put("end", date.plusDays(3).toString())
        assertFalse(preservePlannerDetails(range, night).has("shift"))
        storeEvent(db, b, night)
        storeEvent(db, b, day("额外值班").put("shift", work("18:00", "20:00", 0)))
        storeEvent(db, b, day("休息").put("shift", obj("kind" to "rest"))
            .put("repeat", obj("frequency" to "daily", "interval" to 1, "until" to date.plusDays(1).toString()))
            .put("exceptions", JSONArray().put(obj("on" to date.plusDays(1).toString(),
                "move" to day("休息", date.plusDays(2)).getJSONObject("span")))))
        val query = obj("start" to date.toString(), "end" to date.plusDays(3).toString(),
            "holidayDates" to JSONArray().put(date.toString()))
        val stats = db.shiftStats(b, query)
        assertEquals(570, stats.getInt("workMinutes"))
        assertEquals(90, stats.getInt("overtimeMinutes"))
        assertEquals(570, stats.getInt("holidayMinutes"))
        assertEquals(1, stats.getInt("workDays"))
        assertEquals(1, stats.getInt("restDays"))
        assertEquals(1, stats.getInt("nightShifts"))
        assertEquals(2, stats.getInt("daysUntilRest"))
        assertTrue(runCatching { db.shiftStats(b, query.put("from", "2026-11-20")) }.isFailure)
        val dst = LocalDate.parse("2026-03-08")
        storeEvent(db, b, day("夏令时", dst).put("shift", work("00:00", "04:00", 0, "America/New_York")))
        assertEquals(180, db.shiftStats(b, obj("start" to dst.toString(), "end" to dst.plusDays(1).toString())).getInt("workMinutes"))
    }

    fun testPhotoAndRosterRevision() = fixture { db, b ->
        val uri = CalendarMedia.cameraUri(ctx, uid())
        try {
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write("abc".toByteArray()) }
            assertEquals("scan-ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", scanSource(ctx, uri))
        } finally { CalendarMedia.clearCamera(ctx, uri.lastPathSegment!!.removeSuffix(".jpg")) }
        fun apply(batch: JSONObject): List<String> {
            val key = uid()
            val changes = db.previewShifts(b, batch, key, null)
            val rows = changes.filter { it.writable }.map { it.row }
            if (rows.isNotEmpty()) requireOk(Commands(db).run(b, obj("op" to "import.commit", "v" to 1,
                "operationId" to key, "calendarId" to b.id,
                "batch" to obj("source" to batch.getString("source"), "rows" to JSONArray(rows)))))
            return changes.map { it.outcome }
        }
        val originals = listOf(day("A"), day("B"))
        val ordinary = scanBatch("scan-test", originals, listOf(null, day("B", date.plusDays(1))), false)
        assertEquals("2026-11-17-2", ordinary.array("rows").getJSONObject(0).getString("externalId"))
        assertEquals(listOf("created"), apply(ordinary))
        assertEquals(listOf("unchanged"), apply(ordinary))
        assertTrue(runCatching { scanBatch("scan-test", originals, originals, true) }.isFailure)
        val shift = day("夜班").put("span", Span("timed", "2026-11-17T22:00:00+08:00",
            "2026-11-18T06:00:00+08:00", zone.id).json())
        val first = listOf(shift, day("休息", date.plusDays(1)))
        val template = scanBatch("scan-1", first, first, true, zone)
        assertEquals(listOf("created", "created"), apply(template))
        assertEquals(listOf("unchanged", "unchanged"), apply(template))
        val revised = listOf(day("9:30～18:30"))
        assertEquals(listOf("updated"), apply(scanBatch("scan-2", revised, revised, true, zone)))
        val slots = db.agenda(listOf(b), date, date.plusDays(2), zone)
        assertEquals(3, slots.size)
        assertEquals(1, slots.count { it.shift?.getString("kind") == "rest" })
        val updated = slots.single { it.title == "9:30～18:30" }
        assertEquals("09:30", updated.shift?.getString("start"))
        requireOk(Commands(db).run(b, obj("op" to "event.replace", "v" to 1, "calendarId" to b.id,
            "eventId" to updated.id, "baseVersion" to updated.version, "operationId" to uid(), "event" to day("保留手改"))))
        assertEquals(listOf("conflict", "unchanged"), apply(template))
        assertEquals("保留手改", db.agenda(listOf(b), date, date.plusDays(1), zone).single().title)
    }

    fun testConnectedTemplatesAndStats() = fixture { db, b ->
        val base = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl") ?: error("需要隔离实例")
        check(base.startsWith("http://127.0.0.1:"))
        plannerRequest(ctx, b, null, "shift.save", template(), db)
        storeEvent(db, b, day("跨夜").put("shift", work()))
        val owner = Account.register(ctx, base, "Roster" + uid().take(8), uid(), "")
        try {
            Sync(ctx, db, owner).all()
            val linked = db.rows().book(b.id)!!
            val list = plannerRequest(ctx, linked, owner, "shift.list", obj(), db)
            assertEquals("night", list.array("items").objects().single().getString("id"))
            assertTrue(db.rows().plannerMaterials(b.id, "shift").isEmpty())
            val query = obj("calendarId" to linked.serverId, "start" to date.toString(), "end" to date.plusDays(2).toString())
            val local = db.shiftStats(linked, query)
            val remote = owner.api("workspace", query.put("op", "shift.stats"))
            assertEquals(canonical(local), canonical(remote))
            val remove = obj("id" to "night", "baseVersion" to 1, "operationId" to uid())
            assertTrue(plannerRequest(ctx, linked, owner, "shift.delete", remove, db).getBoolean("ok"))
            assertEquals(450, db.shiftStats(linked, query).getInt("workMinutes"))
        } finally { Sync.logout(ctx, db, owner) }
    }
}
