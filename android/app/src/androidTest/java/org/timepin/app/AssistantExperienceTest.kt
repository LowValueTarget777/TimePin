package org.timepin.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject

class AssistantExperienceTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val db get() = Store.get(ctx)
    private val vault get() = Vault(ctx)

    override fun setUp() {
        super.setUp()
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
    }

    private fun find(label: String): AccessibilityNodeInfo {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == label ||
                node.text.isNullOrEmpty() && node.hintText?.toString() == label) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        repeat(100) {
            visit(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(75)
        }
        error("没有找到 $label")
    }

    private fun tap(label: String) {
        // A completed reload can replace the entire chat view between lookup and click.
        repeat(10) {
            var view: AccessibilityNodeInfo? = find(label)
            while (view != null && !view.isClickable) view = view.parent
            if (view?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            Thread.sleep(100)
        }
        error("无法点击 $label")
    }

    private fun fill(label: String, text: String) {
        assertTrue(find(label).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    fun testVoiceDraftAndClear() {
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != RecognizerIntent.ACTION_RECOGNIZE_SPEECH) return null
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().putStringArrayListExtra(
                    RecognizerIntent.EXTRA_RESULTS, arrayListOf("查周五早班")))
            }
        }
        val preferences = ctx.getSharedPreferences("display", 0)
        val personal = preferences.getBoolean("personal", true)
        preferences.edit().putBoolean("personal", true).apply()
        val old = vault.get("assistant-preferences")
        vault.set("assistant-preferences", null)
        instrumentation.addMonitor(monitor)
        val app = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync { app.page = "日历助手"; app.reload() }
            tap("语音输入")
            tap("开始说话")
            fill("查周五早班", "查周六早班")
            instrumentation.runOnMainSync {
                assertEquals("查周六早班", app.draft)
                assertFalse(app.modelBusy)
                assertEquals(0, app.history.length())
                app.history.put(obj("role" to "user", "content" to "测试"))
                app.conversation = "测试"
                app.retryChat = "测试" to uid()
            }
            tap("清空对话")
            instrumentation.waitForIdleSync()
            find("例如：把周五的早班改到下午")
            instrumentation.runOnMainSync {
                assertEquals("", app.draft)
                assertEquals("", app.conversation)
                assertEquals(0, app.history.length())
                assertNull(app.retryChat)
            }
            tap("偏好记忆")
            tap("启用偏好记忆")
            fill("例如，默认用北京时间，早班提前半小时提醒", "默认北京时间")
            tap("保存")
            find("语音输入")
            assertEquals("默认北京时间", DeviceCommands(ctx).run("memory.detail", JSONObject()).getString("text"))
        } finally {
            instrumentation.runOnMainSync { app.finish() }
            instrumentation.removeMonitor(monitor)
            preferences.edit().putBoolean("personal", personal).apply()
            vault.set("assistant-preferences", old)
        }
    }

    fun testLocalAndServerPreferences() {
        val url = (instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl")!!
        require(url.startsWith("http://127.0.0.1:"))
        val previous = vault.get("assistant-preferences")
        val device = DeviceCommands(ctx)
        fun detail() = device.run("memory.detail", JSONObject())
        fun set(text: String, version: Int = 0) =
            obj("operationId" to uid(), "baseVersion" to version, "enabled" to text.isNotBlank(), "text" to text)
        fun change(args: JSONObject) = device.run("memory.update", args).getInt("version")
        vault.set("assistant-preferences", null)
        try {
            assertFalse(detail().getBoolean("enabled"))
            val save = set("本机偏好")
            assertEquals(1, change(save))
            assertEquals(1, change(save))
            assertTrue(runCatching { change(set("旧版本")) }.isFailure)
            assertTrue(runCatching { change(set("偏".repeat(1001), 1)) }.isFailure)
            val a = Account.register(ctx, url, "Pref" + uid().take(8), "pref-qa-pass", "")
            assertFalse(detail().getBoolean("enabled"))
            val update = set("账号偏好")
            assertEquals(1, change(update))
            assertEquals(1, change(update))
            val prompt = AssistantMemory.prompt(ctx, a, ChatStream())
            assertTrue(prompt.contains("账号偏好") && !prompt.contains("本机偏好"))
            assertTrue(runCatching { change(set("旧版本")) }.isFailure)
            assertEquals(2, change(set("", 1)))
            assertEquals("", detail().getString("text"))
            Sync.logout(ctx, db, a)
            assertEquals("本机偏好", detail().getString("text"))
            val b = Account.register(ctx, url, "Next" + uid().take(8), "pref-qa-pass", "")
            assertEquals(0, detail().getInt("version"))
            assertTrue(runCatching { device.memory("memory.update", set("错账号"), a) }.isFailure)
            assertFalse(detail().getBoolean("enabled"))
            Sync.logout(ctx, db, b)
            assertEquals(2, change(set("", 1)))
            assertEquals(1, change(save))
            assertEquals("", detail().getString("text"))
            assertEquals("", AssistantMemory.prompt(ctx, null, ChatStream()))
        } finally {
            Account.read(ctx)?.let { Sync.logout(ctx, db, it) }
            vault.set("assistant-preferences", previous)
        }
    }

    private fun ServerSocket.reply(reply: JSONObject): FutureTask<JSONObject> {
        soTimeout = 12000
        val task = FutureTask {
            accept().use { client ->
                client.soTimeout = 5000
                val input = client.getInputStream().buffered()
                val header = java.io.ByteArrayOutputStream()
                while (header.size() < 8192) {
                    val b = input.read()
                    check(b >= 0)
                    header.write(b)
                    if (b == 10 && header.toString("US-ASCII").endsWith("\r\n\r\n")) break
                }
                val size = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                    .find(header.toString("US-ASCII"))!!.groupValues[1].toInt()
                val body = ByteArray(size)
                java.io.DataInputStream(input).readFully(body)
                val bytes = reply.toString().toByteArray()
                client.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                        bytes.size + "\r\nConnection: close\r\n\r\n").toByteArray())
                    write(bytes)
                    flush()
                }
                JSONObject(String(body, Charsets.UTF_8))
            }
        }
        Thread(task).apply { isDaemon = true; start() }
        return task
    }

    fun testPersonalModelAndReview() {
        val model = vault.get("model")
        val previous = vault.get("assistant-preferences")
        val book = Book("mobile-" + uid(), "对话验收", "#335599")
        db.rows().save(book)
        val event = obj("title" to "早班", "span" to Span("date", "2027-01-01", "2027-01-02").json())
        try {
            vault.set("assistant-preferences", obj("enabled" to true, "text" to "默认北京时间", "version" to 1))
            requireOk(Commands(db).run(book, obj("v" to 1, "op" to "event.create", "calendarId" to book.id,
                "operationId" to uid(), "eventId" to "qa-event", "event" to event)))
            val args = obj("eventId" to "qa-event", "baseVersion" to 1, "event" to event.copyJson().put("title", "晚班"))
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                vault.set("model", obj("url" to "http://127.0.0.1:" + server.localPort, "name" to "qa-chat"))
                val history = JSONArray().put(obj("role" to "user", "content" to "周五几点上班？"))
                    .put(obj("role" to "assistant", "content" to "早班"))
                val fn = obj("name" to "event_replace", "arguments" to args.toString())
                val msg = obj("role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(
                    obj("id" to "event", "type" to "function", "function" to fn)))
                val mock = server.reply(obj("choices" to JSONArray().put(obj("message" to msg))))
                val assistant = Assistant(ctx, db)
                val turn = assistant.chat(book, "把它改成晚班", history, true)
                val payload = mock.get()
                assertFalse(payload.getJSONArray("tools").toString().contains("memory_"))
                val messages = payload.getJSONArray("messages")
                assertTrue(messages.getJSONObject(0).getString("content").contains("默认北京时间"))
                assertEquals("周五几点上班？", messages.getJSONObject(1).getString("content"))
                assertTrue(turn.preview.contains("早班") && turn.preview.contains("晚班"))
                fun version() = JSONObject(db.rows().entry(book.id, "qa-event")!!.json).getInt("version")
                assertEquals(1, version())
                assistant.confirm(book, turn)
                assertEquals(2, version())
                assertTrue(runCatching { eventReview(db, book, turn.proposal!!) }.isFailure)
            }
        } finally {
            vault.set("model", model)
            vault.set("assistant-preferences", previous)
            db.atomic {
                db.rows().clearHistory(book.id)
                db.rows().clearEvents(book.id)
                db.rows().clearReceipts(book.id)
                db.rows().removeBook(book.id)
            }
        }
    }

    fun testSingleServerCalendarRequestsConfirmation() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val account = Account("http://127.0.0.1:" + server.localPort, "qa", "timepin_session=example")
            val book = Book(uid(), "单本日历", "#123456", origin = account.origin, user = account.user)
            vault.set("account", account.json())
            try {
                val proposal = obj("op" to "event.create", "eventId" to uid(), "calendarId" to book.id,
                    "event" to obj("title" to "晚班", "span" to Span("date", "2027-01-01", "2027-01-02").json()))
                val mock = server.reply(obj("status" to "confirmation", "text" to "确认", "proposal" to proposal))
                val turn = Assistant(ctx, db).chat(book, "加个晚班", JSONArray(), false)
                assertTrue(mock.get().getBoolean("confirmWrites"))
                assertTrue(turn.confirmation.isNotBlank() && turn.preview.contains("晚班"))
            } finally {
                vault.set("account", null)
            }
        }
    }
}
