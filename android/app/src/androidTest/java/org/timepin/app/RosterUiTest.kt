package org.timepin.app

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

class RosterUiTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val db get() = Store.get(ctx)
    private val night get() = obj("name" to "测试夜班", "color" to "#278B77", "reminderMinutes" to JSONArray().put(30),
        "shift" to obj("kind" to "work", "zone" to "Asia/Shanghai", "start" to "22:00", "end" to "06:00", "breakMinutes" to 30))
    private val rest get() = obj("name" to "测试休息", "color" to "#357CB3", "reminderMinutes" to JSONArray(),
        "shift" to obj("kind" to "rest"))

    private fun node(label: String): AccessibilityNodeInfo {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.contentDescription?.toString() == label || n.text?.toString() == label) return n
            for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
            return null
        }
        repeat(100) {
            find(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(70)
        }
        error("没有找到 $label")
    }

    private fun tap(label: String) {
        var item: AccessibilityNodeInfo? = node(label)
        while (item != null && !item.isClickable) item = item.parent
        check(item?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "无法点击 $label" }
    }

    private fun withBook(action: (Book) -> Unit) {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null)
        val book = Book("mobile-" + uid(), "排班验收", "#278B77")
        db.rows().save(book)
        try {
            action(book)
        } finally {
            DeviceCommands(ctx).run("calendar.delete", obj("calendarId" to book.id, "operationId" to uid()))
        }
    }

    fun testCyclePickAndConfirm() = withBook { book ->
        plannerRequest(ctx, book, null, "shift.save", night.put("id", uid()).put("baseVersion", 0).put("operationId", uid()))
        val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val app = instrumentation.startActivitySync(intent) as MainActivity
        try {
            instrumentation.runOnMainSync {
                app.day = LocalDate.parse("2026-11-28")
                RosterScreen(app.planner, book).open()
            }
            tap("新建班次")
            val value = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "测试休息") }
            check(node("班次名称").performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value))
            tap("休息日 · 不计工时，不发提醒")
            tap("保存模板")
            tap("循环排班")
            tap("加入循环 测试夜班")
            tap("加入循环 测试休息")
            tap("填入月历")
            node("2026-11-28 测试夜班")
            node("2026-11-29 测试休息")
            tap("2026-11-30 测试夜班")
            tap("2026-11-30 测试休息")
            node("2026-11-30 未排")
            tap("预览排班")
            node("核对导入变更")
            assertTrue(db.rows().live(book.id).isEmpty())
            tap("确认导入")
            repeat(80) { if (db.rows().live(book.id).size < 2) Thread.sleep(50) }
            assertEquals(2, db.rows().live(book.id).size)
            val stats = db.shiftStats(book, obj("start" to "2026-11-01", "end" to "2026-12-01",
                "from" to "2026-11-28", "holidayDates" to JSONArray().put("2026-11-28")))
            assertEquals(450, stats.getInt("workMinutes"))
            assertEquals(450, stats.getInt("holidayMinutes"))
            assertEquals(1, stats.getInt("nightShifts"))
            assertEquals(1, stats.getInt("daysUntilRest"))
        } finally {
            instrumentation.runOnMainSync { app.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    fun testOvernightDelivery() = withBook { book ->
        val manager = ctx.getSystemService(NotificationManager::class.java)
        check(manager.areNotificationsEnabled()) { "请授予 QA 包通知权限" }
        val day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(2)
        val starts = day.atTime(22, 0).atZone(ZoneId.of("Asia/Shanghai"))
        val rows = cycleRoster(day, day.plusDays(1), listOf(night, rest))
        val wasOn = Reminders.enabled(ctx)
        val excluded = Reminders.muted(ctx)
        try {
            requireOk(Commands(db).run(book, obj("v" to 1, "op" to "import.commit", "operationId" to uid(),
                "calendarId" to book.id, "batch" to rosterBatch("default", rows))))
            Reminders.configure(ctx, on = true, excluded = db.accountBooks(ctx).map { it.id }.toSet() - book.id)
            fun checkSchedule(at: Long) {
                Store.io.submit {
                    ctx.getSharedPreferences("reminders", 0).edit().putLong("checked",
                        starts.minusMinutes(31).toInstant().toEpochMilli()).apply()
                    Reminders.reschedule(ctx, at)
                }.get()
            }
            fun alerts() = manager.activeNotifications.filter { it.notification.extras.getString("android.title") == "测试夜班" }
            checkSchedule(starts.minusMinutes(31).toInstant().toEpochMilli())
            assertTrue(alerts().isEmpty())
            checkSchedule(starts.minusMinutes(30).toInstant().toEpochMilli())
            repeat(70) { if (alerts().isEmpty()) Thread.sleep(50) }
            val alert = alerts().single()
            assertEquals(starts.toInstant().toEpochMilli(), alert.notification.`when`)
            assertTrue(alert.notification.extras.getString("android.text")!!.contains("次日 06:00"))
            manager.cancel(alert.tag, alert.id)
            repeat(70) { if (alerts().isNotEmpty()) Thread.sleep(50) }
            checkSchedule(starts.plusHours(3).toInstant().toEpochMilli())
            repeat(70) { if (alerts().isEmpty()) Thread.sleep(50) }
            assertEquals(1, alerts().size)
            assertTrue(manager.activeNotifications.none { it.notification.extras.getString("android.title") == "测试休息" })
        } finally {
            Reminders.configure(ctx, on = wasOn, excluded = excluded)
        }
    }
}
