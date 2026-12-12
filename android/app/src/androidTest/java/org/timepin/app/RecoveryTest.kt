package org.timepin.app

import android.content.Intent
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo as Node
import androidx.room.Room
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class RecoveryTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private fun fixture() = Book("mobile-" + uid(), "恢复日历" + uid().take(5), "#477899")
    private fun event(title: String) = obj("title" to title, "color" to "#448877",
        "span" to obj("kind" to "date", "start" to "2026-12-12", "end" to "2026-12-13"))
    private fun change(db: Store, book: Book, version: Int, title: String? = null): JSONObject {
        val op = if (version == 0) "event.create" else if (title == null) "event.delete" else "event.replace"
        return requireOk(Commands(db).run(book, obj("op" to op, "v" to 1, "calendarId" to book.id,
            "eventId" to "shift", "operationId" to uid(), "baseVersion" to version.takeIf { it > 0 },
            "event" to title?.let(::event)))).getJSONObject("record")
    }
    private fun restore(item: JSONObject) = obj("eventId" to item.getJSONObject("record").getString("id"),
        "operationId" to uid(), "baseVersion" to item.getLong("baseVersion"), "revision" to item.getLong("seq"))

    fun testRoom5Upgrade() {
        val name = "recovery-" + uid()
        fun open() = Room.databaseBuilder(ctx, Store::class.java, name).addMigrations(Store.recoveryMigration).build()
        val b = fixture()
        val connected = fixture().copy(origin = "http://127.0.0.1", user = "qa")
        try {
            val old = open()
            try {
                old.rows().save(b)
                old.rows().save(connected)
                change(old, b, 0, "原日程")
                change(old, connected, 0, "待提交")
                old.rows().save(PlannerMaterial(b.id, "memo", "m", "{}"))
            } finally { old.close() }
            android.database.sqlite.SQLiteDatabase.openDatabase(ctx.getDatabasePath(name).path, null, 0).use {
                it.execSQL("DROP TABLE book_trash")
                it.execSQL("DROP TABLE event_history")
                it.version = 5
            }
            val db = open()
            try {
                assertEquals(6, db.openHelper.readableDatabase.version)
                assertEquals(b, db.rows().book(b.id))
                assertEquals("shift", db.rows().live(b.id).single().id)
                assertEquals(1, db.rows().queue(connected.id).size)
                assertEquals(1, db.rows().plannerMaterials(b.id, "memo").size)
                assertTrue(db.rows().history(b.id, "shift", Long.MAX_VALUE, 0).isEmpty())
                change(db, b, 1)
                assertEquals("shift", db.rows().deletedEvents(b.id, Long.MAX_VALUE, 0).single().id)
            } finally { db.close() }
        } finally { ctx.deleteDatabase(name) }
    }

    fun testEventVersionsAndImport() {
        val db = Room.inMemoryDatabaseBuilder(ctx, Store::class.java).build()
        val b = fixture()
        fun api(op: String, args: JSONObject = obj()) = plannerRequest(ctx, b, null, op, args, db)
        try {
            db.rows().save(b)
            val start = change(db, b, 0, "早班")
            for (version in 1..21) change(db, b, version, "修订$version")
            val query = obj("eventId" to "shift")
            val page = api("event.history", query)
            assertTrue(page.getBoolean("more"))
            assertEquals(20, page.array("items").length())
            val next = api("event.history", query.put("before", page.getLong("nextBefore")))
            val original = next.array("items").objects().single()
            val stale = restore(original)
            change(db, b, 22)
            assertTrue(runCatching { api("event.restore", stale) }.isFailure)
            val removed = api("event.trash").array("items").objects().single()
            assertEquals(23, removed.getInt("baseVersion"))
            val request = restore(original).put("baseVersion", 23)
            val result = api("event.restore", request)
            assertEquals(canonical(result), canonical(api("event.restore", request)))
            val active = result.getJSONObject("record")
            assertEquals("早班", active.getJSONObject("event").getString("title"))
            assertEquals(start.getLong("addedAt"), active.getLong("addedAt"))
            assertEquals(24, active.getInt("version"))
            assertTrue(api("event.trash").array("items").objects().isEmpty())
            assertTrue(runCatching { api("event.restore", request.copyJson().put("revision", removed.getLong("seq"))) }.isFailure)
            val undo = restore(removed).put("baseVersion", 24)
            db.rows().save(b.copy(role = "reader"))
            assertTrue(runCatching { api("event.restore", undo) }.isFailure)
            db.rows().save(b)
            api("event.restore", undo)
            change(db, b, 25)
            assertEquals(26, api("event.trash").array("items").objects().single().getInt("baseVersion"))
            db.atomic { db.pruneRecovery(System.currentTimeMillis() / 1000 + 31L * 86400) }
            assertTrue(api("event.trash").array("items").objects().isEmpty())
            assertTrue(runCatching { api("event.restore", restore(original).put("baseVersion", 26)) }.isFailure)

            fun batch(title: String) = requireOk(Commands(db).run(b, obj("op" to "import.commit", "v" to 1,
                "operationId" to uid(), "calendarId" to b.id, "batch" to obj("source" to "qa",
                    "rows" to JSONArray().put(obj("externalId" to "one", "event" to event(title)))))))
            val imported = batch("第一次导入")
            requireOk(Commands(db).run(b, obj("op" to "import.undo", "v" to 1, "calendarId" to b.id,
                "operationId" to uid(), "batchId" to imported.getString("batchId"))))
            assertEquals(1, api("event.trash").array("items").length())
            batch("重新导入")
            assertEquals(0, api("event.trash").array("items").length())
            batch("修改导入")
            val id = imported.array("rows").getJSONObject(0).getString("eventId")
            val versions = api("event.history", obj("eventId" to id)).array("items")
            assertEquals(2, versions.length())
            api("event.restore", restore(versions.getJSONObject(0)))
            assertEquals("conflict", batch("手动修改后").array("rows").getJSONObject(0).getString("outcome"))
        } finally { db.close() }
    }

    fun testCalendarDeleteAndReplay() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val b = fixture().copy(visible = false)
        val db = Store.get(ctx)
        val sql = db.rows()
        val device = DeviceCommands(ctx)
        val delete = obj("calendarId" to b.id, "operationId" to uid())
        try {
            sql.save(b)
            change(db, b, 0, "旧排班")
            change(db, b, 1, "新排班")
            sql.save(PlannerMaterial(b.id, "memo", "one", "{}"))
            device.run("calendar.delete", delete)
            assertNull(sql.book(b.id))
            assertTrue(runCatching { device.run("event.trash", obj("calendarId" to b.id)) }.isFailure)
            val source = PhoneCalendar(1, b.name, "qa", "LOCAL", b.color, b.id)
            val day = java.time.LocalDate.now()
            val unavailable = runCatching { SystemCalendars.copy(ctx, source, day, day.plusDays(1)) }
            assertTrue(unavailable.exceptionOrNull()?.message?.contains("回收站") == true)
            val item = device.run("calendar.trash", obj("scope" to "local")).array("items").objects().first { it.getString("id") == b.id }
            assertEquals(1, item.getInt("events"))
            val args = obj("scope" to "local", "target" to b.id, "revision" to item.getString("revision"), "operationId" to uid())
            device.run("calendar.restore", args)
            device.run("calendar.restore", args)
            device.run("calendar.delete", delete)
            assertEquals(b, sql.book(b.id))
            assertEquals(1, sql.plannerMaterials(b.id, "memo").size)
            val history = device.run("event.history", obj("calendarId" to b.id, "eventId" to "shift"))
            val original = history.array("items").objects().single()
            device.run("event.restore", restore(original).put("calendarId", b.id))
            assertEquals("旧排班", JSONObject(sql.live(b.id).single().json).getJSONObject("event").getString("title"))
            device.run("calendar.delete", delete.put("operationId", uid()))
            assertTrue(runCatching { device.run("calendar.restore", args.put("operationId", uid())) }.isFailure)
            sql.archived(b.id)!!.let { sql.removeArchive(b.id); sql.archive(it.copy(deletedAt = 1)) }
            db.atomic { db.pruneRecovery(System.currentTimeMillis() / 1000) }
            assertNull(sql.archived(b.id))
            assertTrue(sql.live(b.id).isEmpty())
            assertTrue(sql.wasDeleted(b.id))
        } finally { clean(db, b) }
    }

    private fun clean(db: Store, book: Book) = db.atomic {
        with(db.rows()) {
            removeBook(book.id)
            removeArchive(book.id)
            clearHistory(book.id)
            clearEvents(book.id)
            clearMaterials(book.id)
            clearReceipts(book.id)
        }
    }

    fun testRecoverySheets() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val db = Store.get(ctx)
        val b = fixture()
        db.rows().save(b)
        change(db, b, 0, "回收站界面验收")
        change(db, b, 1)
        val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        fun tap(label: String) {
            fun find(node: Node?): Node? {
                if (node == null) return null
                if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
                for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
                return null
            }
            fun scroll(node: Node?): Boolean {
                if (node == null) return false
                if (node.isScrollable && node.performAction(Node.ACTION_SCROLL_FORWARD)) return true
                return (0 until node.childCount).any { scroll(node.getChild(it)) }
            }
            repeat(90) {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                var node = find(root)
                if (node != null) {
                    while (node != null && !node.isClickable) node = node.parent
                    if (node?.performAction(Node.ACTION_CLICK) == true) return
                }
                if (it % 8 == 6) scroll(root)
                Thread.sleep(90)
            }
            error("未找到可点击的「$label」")
        }
        try {
            tap("日历工具")
            tap("回收站")
            tap(b.name)
            tap("回收站界面验收")
            tap("恢复此版本")
            tap("确认恢复")
            for (i in 1..60) {
                if (db.rows().entry(b.id, "shift")?.live == true) break
                Thread.sleep(100)
            }
            assertEquals("shift", db.rows().live(b.id).single().id)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
            clean(db, b)
        }
    }

    fun testConnectedRecovery() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val base = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl") ?: error("需要隔离实例")
        check(base.startsWith("http://127.0.0.1:"))
        val db = Room.inMemoryDatabaseBuilder(ctx, Store::class.java).build()
        val b = fixture()
        db.rows().save(b)
        val owner = Account.register(ctx, base, "Recover" + uid().take(8), uid(), "")
        try {
            val sync = Sync(ctx, db, owner)
            sync.all()
            val connected = db.rows().book(b.id)!!
            fun api(op: String, args: JSONObject = obj()) = plannerRequest(ctx, connected, owner, op, args, db)
            change(db, connected, 0, "同步前")
            sync.syncBook(b.id)
            change(db, connected, 1, "同步后")
            sync.syncBook(b.id)
            val old = api("event.history", obj("eventId" to "shift")).array("items").objects().single()
            change(db, connected, 2)
            assertTrue(runCatching { api("event.restore", restore(old)) }.isFailure)
            sync.syncBook(b.id)
            val removed = api("event.trash").array("items").objects().single()
            val args = restore(removed)
            api("event.restore", args)
            api("event.restore", args)
            assertEquals(4, JSONObject(db.rows().live(b.id).single().json).getInt("version"))
            assertTrue(db.rows().history(b.id, "shift", Long.MAX_VALUE, 0).isEmpty())
            owner.api("manage", obj("op" to "calendar.delete", "target" to b.id, "operationId" to uid()))
            sync.syncBook(b.id)
            assertEquals("none", db.rows().book(b.id)?.role)
            assertTrue(runCatching { api("event.history", obj("eventId" to "shift")) }.isFailure)
            val trash = calendarRecovery(ctx, db, "calendar.trash", obj("scope" to "server"))
            val archived = trash.array("items").objects().single { it.getString("id") == b.id }
            calendarRecovery(ctx, db, "calendar.restore", obj("scope" to "server", "target" to b.id,
                "revision" to archived.getString("revision"), "operationId" to uid()))
            assertEquals("manager", db.rows().book(b.id)?.role)
            assertEquals("shift", db.rows().live(b.id).single().id)
        } finally { Sync.logout(ctx, db, owner); db.close() }
    }
}
