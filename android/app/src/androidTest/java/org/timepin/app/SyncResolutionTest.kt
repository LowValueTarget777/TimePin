package org.timepin.app

import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import org.json.JSONObject

class SyncResolutionTest : InstrumentationTestCase() {
    fun testIndependentConflictsAndRecovery() {
        val ctx = instrumentation.targetContext
        check(ctx.packageName == "org.timepin.app.qa" && Account.read(ctx) == null)
        val url = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl")!!
        require(url.startsWith("http://127.0.0.1:"))
        val db = Store.get(ctx)
        val sql = db.rows()
        val device = DeviceCommands(ctx)
        val vault = Vault(ctx)
        val a = Account.register(ctx, url, "Sync" + uid().take(8), "resolution-qa-pass", "")
        val cal = a.api("state").getJSONArray("calendars").getJSONObject(0).getString("id")
        val sync = Sync(ctx, db, a)
        fun command(id: String, title: String, base: Int = 0) = obj("calendarId" to cal, "v" to 1,
            "op" to if (base == 0) "event.create" else "event.replace", "eventId" to id, "operationId" to uid(),
            "event" to obj("title" to title, "span" to obj("kind" to "date", "start" to "2026-12-03", "end" to "2026-12-04")))
            .apply { if (base > 0) put("baseVersion", base) }
        fun remote(id: String) = requireOk(a.api("commands", obj("v" to 1, "calendarId" to cal,
            "op" to "event.get", "eventId" to id))).getJSONObject("record").getJSONObject("event").getString("title")
        fun local(id: String) = JSONObject(sql.entry(cal, id)!!.json).getJSONObject("event").getString("title")
        fun edit(id: String, title: String, base: Int = 1) =
            requireOk(Commands(db).run(sql.book(cal)!!, command(id, title, base)))
        fun detail(seq: Long) = device.run("drafts.detail", obj("seq" to seq)).getJSONObject("resolution")
        fun resolution(seq: Long, choice: String) = obj("seq" to seq, "calendarId" to cal,
            "revision" to detail(seq).getString("revision"), "choice" to choice, "operationId" to uid())
        try {
            for (id in listOf("alpha", "bravo", "charlie")) requireOk(a.api("commands", command(id, "初始")))
            sync.all()
            val initial = SyncHealth.read(ctx, a)
            assertTrue(initial.lastSuccessAt > 0)
            assertEquals("", initial.lastError)
            val offline = a.copy(endpoint = "http://127.0.0.1:1")
            vault.set("account", offline.json())
            assertTrue(runCatching { Sync(ctx, db, offline).all() }.isFailure)
            assertTrue(runCatching { device.run("sync.run", obj("calendarId" to cal)) }.isFailure)
            val failure = SyncHealth.read(ctx, a)
            assertEquals(initial.lastSuccessAt, failure.lastSuccessAt)
            assertTrue(failure.lastError.isNotEmpty())
            assertTrue(device.run("sync.detail", obj("calendarId" to cal)).getString("lastError").isNotEmpty())
            assertEquals("", SyncHealth.read(ctx, a.copy(user = uid())).lastError)
            edit("alpha", "本机一")
            edit("alpha", "本机二", 2)
            edit("bravo", "本机三")
            edit("charlie", "独立修改")
            requireOk(a.api("commands", command("alpha", "远端一", 1)))
            requireOk(a.api("commands", command("bravo", "远端三", 1)))
            vault.set("account", a.json())
            sync.all()
            assertEquals("", SyncHealth.read(ctx, a).lastError)
            assertEquals("", device.run("sync.detail", obj("calendarId" to cal)).getString("lastError"))
            assertEquals("独立修改", remote("charlie"))
            assertEquals("远端一", remote("alpha"))
            val queue = sql.queue(cal)
            assertEquals(listOf("conflict", "pending", "conflict"), queue.map { it.state })
            assertNull(sql.nextUpload(cal))
            val (first, dependent, third) = queue
            val useRemote = resolution(third.seq, "remote")
            val useLocal = resolution(first.seq, "local")
            assertTrue(detail(first.seq).getBoolean("canRetryLocal"))
            vault.set("account", a.copy(user = uid()).json())
            assertTrue(runCatching { device.run("sync.resolve", useRemote) }.isFailure)
            vault.set("account", a.json())
            assertTrue(runCatching { device.run("sync.resolve", useRemote.copyJson().put("seq", first.seq)) }.isFailure)
            device.run("sync.resolve", useRemote)
            device.run("sync.resolve", useRemote)
            assertEquals("远端三", local("bravo"))
            assertEquals("本机二", local("alpha"))
            assertEquals(listOf(first, dependent), sql.queue(cal))
            requireOk(a.api("commands", command("alpha", "新远端", 2)))
            assertTrue(runCatching { device.run("sync.resolve", useLocal) }.isFailure)
            assertEquals("新远端", detail(first.seq).getJSONObject("remoteEvent").getString("title"))
            val refreshed = resolution(first.seq, "local")
            device.run("sync.resolve", refreshed)
            device.run("sync.resolve", refreshed)
            assertEquals("本机一", remote("alpha"))
            assertEquals("本机一", local("alpha"))
            assertEquals("needs_review", sql.queue(cal).single().state)
            assertEquals(dependent.command, sql.queue(cal).single().command)
            device.run("sync.resolve", resolution(dependent.seq, "remote"))
            assertEquals(0, sql.queueCount(cal))
            assertEquals("本机一", remote("alpha"))
            assertEquals("独立修改", local("charlie"))
        } finally {
            Sync.logout(ctx, db, a)
            db.atomic {
                for (draft in sql.queue(cal)) { sql.detach(draft.seq); sql.dequeue(draft.seq) }
                sql.removeBook(cal)
            }
        }
    }
}
