package org.timepin.app

import android.content.Intent
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

class TeamUiTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext

    private fun view(label: String): AccessibilityNodeInfo {
        fun locate(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) locate(node.getChild(i))?.let { return it }
            return null
        }
        repeat(100) {
            locate(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(75)
        }
        error("找不到 $label")
    }

    private fun tap(label: String) {
        var node: AccessibilityNodeInfo? = view(label)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
    }

    private fun back() = instrumentation.uiAutomation.performGlobalAction(
        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)

    fun testSharedCalendarFlow() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val url = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl")!!
        require(url.startsWith("http://127.0.0.1:"))
        val db = Store.get(ctx)
        val device = DeviceCommands(ctx)
        val password = "calendar-team-qa"
        val peerName = "Peer" + uid().take(8)
        val second = request(url, "/api/v1/register", obj("name" to peerName, "password" to password))
        val peer = Account(url, second.body.getString("id"), second.cookie)
        val ownerName = "Lead" + uid().take(8)
        val owner = Account.register(ctx, url, ownerName, password, "")
        val id = owner.api("state").getJSONArray("calendars").getJSONObject(0).getString("id")
        val sync = Sync(ctx, db, owner)
        fun run(op: String, args: JSONObject = obj()): JSONObject {
            if (!device.readOnly(op) && !args.has("operationId")) args.put("operationId", uid())
            return device.run(op, args.put("calendarId", id))
        }
        fun peerAction(op: String, args: JSONObject) = peer.api("workspace", args
            .put("calendarId", id).put("op", op).put("operationId", uid()))
        fun shift(key: String, title: String, user: String, hour: String) {
            val event = obj("title" to title, "span" to Span("date", "2027-02-08", "2027-02-09").json(),
                "shift" to obj("kind" to "work", "start" to hour, "end" to "18:00",
                    "zone" to "Asia/Shanghai", "breakMinutes" to 0), "participants" to JSONArray().put(user))
            requireOk(owner.api("commands", obj("op" to "event.create", "event" to event, "eventId" to key,
                "calendarId" to id, "v" to 1, "operationId" to uid())))
        }
        fun record(key: String) = JSONObject(db.rows().entry(id, key)!!.json)
        var screen: MainActivity? = null
        try {
            owner.api("manage", obj("op" to "calendar.grant", "target" to id, "subjectKind" to "user",
                "subject" to peerName, "role" to "editor", "operationId" to uid()))
            shift("early", "早班", owner.user, "08:00")
            shift("late", "晚班", peer.user, "13:00")
            sync.all()
            val book = db.rows().book(id)!!
            val membership = run("collab.members")
            assertEquals(2, membership.getJSONArray("items").length())
            assertEquals(0, membership.getJSONArray("calendarIds").length())
            val sources = obj("calendarIds" to JSONArray().put(id), "baseVersion" to 0)
            peerAction("availability.share", sources.copyJson())
            repeat(2) { run("availability.share", sources) }
            val query = run("availability.query", obj("date" to "2027-02-11", "timeZone" to "Asia/Shanghai",
                "memberIds" to JSONArray(listOf(owner.user, peer.user))))
            assertFalse(query.has("calendarIds"))
            assertFalse(query.toString().contains("早班"))
            assertEquals("00:00", query.getJSONArray("slots").getJSONObject(0).getString("start"))
            val poll = run("poll.create", obj("title" to "聚会日期", "dates" to JSONArray(listOf("2027-02-12", "2027-02-13"))))
            peerAction("poll.vote", obj("id" to poll.getString("id"), "dates" to JSONArray().put("2027-02-12")))
            val app = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            screen = app
            val team = TeamScreen(app.planner)
            val first = record("early")
            instrumentation.runOnMainSync { team.readers(book, first) }
            tap("确认我已读")
            view("当前版本 · 1 / 2 已确认")
            back()
            instrumentation.runOnMainSync { team.open(book) }
            tap("日期投票")
            tap("选择方便的日期")
            tap("2027-02-12")
            tap("提交投票")
            val voters = run("poll.list").getJSONArray("items").getJSONObject(0)
            if (voters.getJSONArray("votes").length() != 2) Thread.sleep(500)
            assertEquals(2, run("poll.list").getJSONArray("items").getJSONObject(0).getJSONArray("votes").length())
            tap("结束投票")
            tap("确认结束")
            view("$ownerName · 已结束")
            back()
            back()
            instrumentation.runOnMainSync { team.request(book, first) }
            tap("查找对方班次")
            tap("$peerName · 2027-02-08 · 晚班")
            tap("提交申请")
            var swaps = run("swap.list").getJSONArray("items")
            for (i in 0..30) {
                if (swaps.length() != 0) break
                Thread.sleep(100)
                swaps = run("swap.list").getJSONArray("items")
            }
            val request = swaps.getJSONObject(0)
            assertEquals("pending", request.getString("status"))
            peerAction("swap.respond", obj("id" to request.getString("id"), "decision" to "accept"))
            sync.syncBook(id)
            assertEquals(peer.user, record("early").getJSONObject("event").getJSONArray("participants").getString(0))
            assertEquals(owner.user, record("late").getJSONObject("event").getJSONArray("participants").getString(0))
            val reads = run("event.readers", obj("eventId" to "early"))
            assertTrue(reads.getJSONArray("items").objects().none { it.getBoolean("read") })
            assertTrue(runCatching { run("event.ack", obj("eventId" to "early", "baseVersion" to 1)) }.isFailure)
        } finally {
            screen?.let { instrumentation.runOnMainSync { it.finish() } }
            instrumentation.waitForIdleSync()
            Sync.logout(ctx, db, owner)
        }
    }
}
