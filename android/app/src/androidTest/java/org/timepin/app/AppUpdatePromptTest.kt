package org.timepin.app

import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class AppUpdatePromptTest : InstrumentationTestCase() {
    private val ctx get() = instrumentation.targetContext
    private val prefs get() = ctx.getSharedPreferences("app-updates", 0)
    private var screen: MainActivity? = null

    // Only the member release endpoint has an implementation. A foreground sync cannot upload
    // calendars into this fixture, and an unexpected APK download is counted without serving a file.
    private class Releases(private val pkg: String) : Closeable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val origin = "http://127.0.0.1:" + socket.localPort
        val checks = AtomicInteger()
        val downloads = AtomicInteger()
        @Volatile var code = 0
        @Volatile var name: String? = null
        @Volatile var notes = "改班后保留事件颜色\n小组件支持多日排班"
        @Volatile var unavailable = false
        @Volatile var holdLatest: CountDownLatch? = null
        private val worker = thread(isDaemon = true, name = "qa-app-releases") {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: IOException) {
                    if (socket.isClosed) break else throw e
                }
                try { client.use(::reply) } catch (_: IOException) { /* Client closed the connection. */ }
            }
        }
        private fun reply(client: Socket) {
            client.soTimeout = 3000
            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return
            var member = false
            while (true) {
                val header = reader.readLine().orEmpty()
                if (header.isEmpty()) break
                if (header.equals("Cookie: timepin_session=qa-release", ignoreCase = true)) member = true
            }
            val latest = path == "/api/v1/releases/$pkg/latest"
            if (latest) {
                checks.incrementAndGet()
                holdLatest?.await(8, TimeUnit.SECONDS)
            }
            if (path.endsWith("/apk")) downloads.incrementAndGet()
            val status = when {
                !latest -> "404 Not Found"
                !member -> "401 Unauthorized"
                unavailable -> "503 Service Unavailable"
                else -> "200 OK"
            }
            val release = if (code == 0) org.json.JSONObject.NULL else obj(
                "packageName" to pkg, "versionCode" to code, "versionName" to (name ?: "QA-$code"),
                "notes" to notes, "bytes" to 4096, "sha256" to "a".repeat(64))
            val bytes = obj("release" to release).toString().toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(bytes) }
        }
        override fun close() { socket.close(); worker.join(3500) }
    }

    private fun start(): MainActivity {
        finish()
        val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return (instrumentation.startActivitySync(intent) as MainActivity).also { screen = it }
    }

    private fun finish() {
        screen?.let { app ->
            instrumentation.runOnMainSync { app.finish() }
            eventually("Activity 未关闭") { app.isDestroyed }
        }
        screen = null
    }

    private fun eventually(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 7000
        do {
            if (condition()) return
            Thread.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail(message)
    }

    private fun node(label: String) = instrumentation.uiAutomation.rootInActiveWindow
        ?.findAccessibilityNodeInfosByText(label)?.firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }

    private fun click(label: String) {
        eventually("缺少可点击的 $label") {
            var target = node(label)
            while (target != null && !target.isClickable) target = target.parent
            target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun settle() {
        Store.net.submit { }.get(8, TimeUnit.SECONDS)
        instrumentation.waitForIdleSync()
    }

    private fun assertNotes(text: String) {
        eventually("更新说明标题或完整正文未显示") { node("更新说明") != null && node(text) != null }
    }

    fun testForegroundSkipAndManualCheck() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx) == null) { "请在已退出账号的独立 QA 包中运行" }
        val autoImport = SystemCalendarWatcher.enabled(ctx)
        val oldKeys = prefs.all.keys
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
        Releases(ctx.packageName).use { server ->
            val account = Account(server.origin, "qa-member", "timepin_session=qa-release")
            val lastCheck = account.origin + "/" + account.user
            fun expireCheck() = prefs.edit().remove(lastCheck).commit()
            fun title() = "发现新版本 QA-${server.code}"
            val commands = DeviceCommands(ctx)
            fun command(op: String, code: Int = installed + 1) = commands.run(op, obj("versionCode" to code))
            try {
                SystemCalendarWatcher.setEnabled(ctx, false)
                assertTrue(runCatching { command("updates.detail") }.exceptionOrNull() is IllegalStateException)
                assertTrue(runCatching { command("updates.skip") }.exceptionOrNull() is IllegalStateException)
                Vault(ctx).set("account", account.json())
                assertFalse(command("updates.detail").getBoolean("skipped"))
                for (old in listOf(installed - 1, installed)) {
                    assertTrue(runCatching { command("updates.skip", old) }.exceptionOrNull() is IllegalArgumentException)
                }
                server.code = installed + 1
                val firstReply = CountDownLatch(1)
                server.holdLatest = firstReply
                val first = start()
                // A release can arrive while a modal already has the application's focus.
                lateinit var editor: android.app.AlertDialog
                instrumentation.runOnMainSync { editor = first.calendarDialog().setTitle("QA 日程编辑中").show() }
                eventually("编辑对话框未取得焦点") { node("QA 日程编辑中") != null }
                firstReply.countDown()
                server.holdLatest = null
                settle()
                assertNotNull("更新中断了已有对话框", node("QA 日程编辑中"))
                instrumentation.runOnMainSync { editor.dismiss() }
                eventually("首次进入未自动提示更新") { node(title()) != null }
                assertNotes(server.notes)
                click("跳过此版本")
                eventually("手动跳过未通过设备接口回读") { command("updates.detail").getBoolean("skipped") }
                repeat(2) {
                    val receipt = command("updates.skip")
                    assertTrue(receipt.getBoolean("skipped"))
                    assertEquals(installed + 1, receipt.getInt("versionCode"))
                }

                start()
                settle()
                assertEquals("12 小时内重复查询", 1, server.checks.get())
                assertNull(node(title()))
                expireCheck()
                val about = start()
                settle()
                assertEquals(2, server.checks.get())
                assertNull("重开应用后再次弹出已跳过版本", node(title()))

                instrumentation.runOnMainSync { about.page = "设置"; about.showSettings(SettingGroup.ABOUT) }
                click("检查更新")
                eventually("手动检查必须能找回已跳过版本") { node(title()) != null }
                assertNotes(server.notes)
                assertNotNull(node("下载并安装"))
                click("稍后")
                server.code++
                server.notes = ""
                expireCheck()
                start()
                eventually("更高版本未自动提示") { node(title()) != null }
                assertNotes("此版本未提供更新说明")
                assertNotNull("旧发布缺少说明也可安装", node("下载并安装"))
                click("稍后")

                // The same version is still new after switching accounts on this instance.
                server.code = installed + 1
                finish()
                Vault(ctx).set("account", account.copy(origin = server.origin + "/second").json())
                assertFalse("相同用户在另一实例不应继承跳过", command("updates.detail").getBoolean("skipped"))
                Vault(ctx).set("account", account.copy(user = "another-member").json())
                assertFalse("另一成员没有跳过该版本", command("updates.detail").getBoolean("skipped"))
                start()
                eventually("另一成员的提醒被错误跳过") { node(title()) != null }
                click("稍后")
                finish()
                Vault(ctx).set("account", account.json())
                for (code in listOf(0, installed, installed + 2)) {
                    server.code = code
                    server.unavailable = code > installed
                    expireCheck()
                    val before = server.checks.get()
                    val app = start()
                    settle()
                    assertEquals(before + 1, server.checks.get())
                    assertEquals("自动检查应安静结束", "", app.notice)
                    assertNull(node("下载并安装"))
                }

                server.unavailable = false
                server.code = installed
                server.name = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
                server.notes = "本机版本第一项\n\n本机版本第二项"
                expireCheck()
                val current = start()
                settle()
                assertNull("前台自动检查不应弹出当前版本的说明", node("更新说明"))
                instrumentation.runOnMainSync { current.page = "设置"; current.showSettings(SettingGroup.ABOUT) }
                click("检查更新")
                eventually("手动检查未显示已安装版本") { node("当前已是最新版本") != null }
                assertNotes(server.notes)
                assertNull(node("下载并安装"))
                assertNull(node("跳过此版本"))
                click("关闭")

                // A withdrawn or differently named release can leave the server behind this installation.
                server.name = "另一份 QA 版本"
                server.notes = "其他版本专用说明"
                for (code in listOf(installed - 1, installed, 0)) {
                    server.code = code
                    instrumentation.runOnMainSync { current.notice = "" }
                    click("检查更新")
                    val expected = if (code == 0) "服务器尚未发布此应用的安装包" else "服务器没有比当前版本更新的安装包"
                    eventually("检查结果未提示 $expected") { current.notice == expected }
                    assertNull("误显示了其他构建的说明", node(server.notes))
                    assertNull(node("下载并安装"))
                }
                assertEquals("用户未确认下载", 0, server.downloads.get())
            } finally {
                finish()
                Vault(ctx).set("account", null)
                val edit = prefs.edit()
                (prefs.all.keys - oldKeys).forEach { edit.remove(it) }
                edit.commit()
                SystemCalendarWatcher.setEnabled(ctx, autoImport)
            }
        }
    }
}
