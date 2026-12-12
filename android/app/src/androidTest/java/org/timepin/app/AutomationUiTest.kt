package org.timepin.app

import android.content.Intent
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject

class AutomationUiTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val db get() = Store.get(ctx)

    private fun find(label: String): AccessibilityNodeInfo {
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
        error("没有找到 $label")
    }

    private fun tap(label: String) {
        var view: AccessibilityNodeInfo? = find(label)
        while (view != null && !view.isClickable) view = view.parent
        check(view?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "无法点击 $label" }
    }

    private fun fill(label: String, value: String) {
        check(find(label).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
    }

    private fun withCalendar(run: (Account, Book) -> Unit) {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val url = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl")!!
        require(url.startsWith("http://127.0.0.1:"))
        val account = Account.register(ctx, url, "Notify" + uid().take(8), "notify-qa-pass", "")
        val id = account.api("state").getJSONArray("calendars").getJSONObject(0).getString("id")
        try {
            Sync(ctx, db, account).all()
            val book = requireNotNull(db.rows().book(id))
            run(account, book)
        } finally {
            Sync.logout(ctx, db, account)
        }
    }

    fun testRulesAndInbox() = withCalendar { a, book ->
        val device = DeviceCommands(ctx)
        fun request(op: String) = device.run(op, obj("calendarId" to book.id)).getJSONArray("items").objects()
        assertTrue(request("automation.list").isEmpty())
        assertTrue(device.readOnly("automation.log"))
        val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val app = instrumentation.startActivitySync(intent) as MainActivity
        try {
            instrumentation.runOnMainSync { AutomationScreen(app.planner).open(book) }
            tap("新建规则")
            fill("规则名称", "值班变化")
            fill("标题关键词", "晚班")
            tap("保存规则")
            find("编辑规则 值班变化")
            val rule = request("automation.list").single()
            assertEquals("inbox", rule.getString("destination"))
            assertEquals("change", rule.getString("trigger"))
            assertTrue(rule.getBoolean("enabled"))
            val rows = listOf("晚班一", "晚班二", "其他安排").map { title ->
                obj("event" to obj("title" to title, "span" to Span("date", "2026-12-11", "2026-12-12").json()))
            }
            val batch = obj("calendarId" to book.serverId, "v" to 1, "op" to "import.commit",
                "operationId" to uid(), "batch" to obj("source" to "inbox", "rows" to JSONArray(rows)))
            repeat(2) { requireOk(a.api("commands", batch)) }
            var logs = request("automation.log")
            for (i in 0 until 40) {
                if (logs.isNotEmpty()) break
                Thread.sleep(250)
                logs = request("automation.log")
            }
            val message = logs.single()
            assertEquals(rule.getString("id"), message.getString("ruleId"))
            assertFalse(message.getString("summary").contains("其他安排"))
            tap("执行记录")
            find(message.getString("summary"))
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            tap("编辑规则 值班变化")
            tap("启用规则")
            tap("保存规则")
            find("值班变化 · 已暂停")
            assertFalse(request("automation.list").single().getBoolean("enabled"))
            tap("编辑规则 值班变化")
            tap("删除规则")
            tap("确认删除")
            find("暂无规则。试试订阅改班通知或明日日程。")
            assertTrue(request("automation.list").isEmpty())
        } finally {
            instrumentation.runOnMainSync { app.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    fun testAssistantRequiresConfirmation() = withCalendar { account, book ->
        val vault = Vault(ctx)
        val previous = vault.get("model")
        val args = obj("id" to uid(), "baseVersion" to 0, "name" to "工作提醒", "trigger" to "tomorrow",
            "time" to "20:00", "timeZone" to "Asia/Shanghai", "enabled" to true, "participantOnly" to true,
            "keyword" to "上班", "destination" to "inbox")
        val device = DeviceCommands(ctx)
        fun rules() = device.run("automation.list", obj("calendarId" to book.id)).getJSONArray("items").objects()
        val assistant = Assistant(ctx, db)
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
                socket.soTimeout = 10000
                val mock = FutureTask {
                    socket.accept().use { client ->
                        client.soTimeout = 10000
                        val input = client.getInputStream()
                        val header = java.io.ByteArrayOutputStream()
                        while (header.size() < 12000) {
                            val n = input.read()
                            check(n != -1)
                            header.write(n)
                            if (n == 10 && header.toString("US-ASCII").endsWith("\r\n\r\n")) break
                        }
                        val size = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                            .find(header.toString("US-ASCII"))!!.groupValues[1].toInt()
                        val bytes = ByteArray(size)
                        java.io.DataInputStream(input).readFully(bytes)
                        val tools = JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("tools").objects()
                        val names = tools.map { it.getJSONObject("function").getString("name") }
                        check(names.containsAll(listOf("automation_save", "automation_list", "automation_delete", "automation_log")))
                        val fn = obj("name" to "automation_save", "arguments" to args.toString())
                        val msg = obj("role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(
                            obj("id" to "notify", "type" to "function", "function" to fn)))
                        val reply = obj("choices" to JSONArray().put(obj("finish_reason" to "tool_calls", "message" to msg)))
                            .toString().toByteArray()
                        client.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                                reply.size + "\r\nConnection: close\r\n\r\n").toByteArray())
                            write(reply)
                            flush()
                        }
                    }
                }
                Thread(mock).apply { isDaemon = true; start() }
                vault.set("model", obj("url" to "http://127.0.0.1:${socket.localPort}", "name" to "qa-notify"))
                val turn = assistant.chat(book, "每晚提醒我次日上班安排", JSONArray(), true)
                mock.get()
                assertTrue(turn.text.contains("站内记录") && turn.text.contains("仅我参与") && turn.text.contains("20:00"))
                assertTrue(rules().isEmpty())
                vault.set("account", account.copy(user = uid()).json())
                assertTrue(runCatching { assistant.confirm(book, turn) }.isFailure)
                vault.set("account", account.json())
                repeat(2) { assistant.confirm(book, turn) }
                assertEquals("工作提醒", rules().single().getString("name"))
            }
        } finally {
            vault.set("model", previous)
            vault.set("account", account.json())
        }
    }
}
