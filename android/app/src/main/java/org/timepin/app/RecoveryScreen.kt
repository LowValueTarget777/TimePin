package org.timepin.app

import android.graphics.Color
import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

/** Every page, confirmation and retry belongs to the same signed-in session. */
internal class RecoveryScreen(private val app: MainActivity) {
    private val session = Account.read(app)
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    private fun time(seconds: Long) = stamp.format(Instant.ofEpochSecond(seconds))

    fun open() = with(app) {
        detailSheet("回收站") { box, sheet ->
            box.addView(text("日历和日程保留 30 天。要查看修改记录，请在编辑日程时打开「历史版本」。", 14, muted))
            fun item(label: String, icon: Int, click: () -> Unit) {
                box.addView(settingRow(label, icon, green) { sheet.dismiss(); click() })
            }
            item("本机已删除日历", R.drawable.ic_calendar) { calendars("local") }
            if (session != null) item("服务器已删除日历", R.drawable.ic_sync) { calendars("server") }
            box.addView(medium("按日历找回日程", 16).apply { setPadding(0, dp(18), 0, dp(5)) })
            val eligible = books.filter { it.role in setOf("manager","editor","contributor") && it.publication.isEmpty() }
            if (eligible.isEmpty()) box.addView(text("暂无可编辑的日历", 14, muted))
            for (book in eligible) item(book.name, R.drawable.ic_trash) { events(book) }
        }
    }

    private fun request(op: String, args: JSONObject, done: (JSONObject) -> Unit) {
        val commands = DeviceCommands(app)
        app.work(Store.net, {
            check(Account.read(app) == session) { "账号已切换，请重新打开" }
            runCatching { commands.run(op, args) }
        }) { result ->
            if (Account.read(app) != session) return@work
            result.onSuccess(done).onFailure { e ->
                if (e is java.io.IOException) {
                    app.calendarDialog().setTitle("暂时无法连接").setMessage("恢复连接后可重试本次操作。")
                        .setNegativeButton("关闭", null)
                        .setPositiveButton("重试") { _, _ -> request(op, args, done) }.show()
                } else app.message(when ((e as? HttpFailure)?.status) {
                    401 -> "登录已过期"
                    403 -> "当前账号没有恢复权限"
                    404 -> "找不到项目或服务器版本过旧"
                    409 -> "项目已变化，请重新打开"
                    else -> e.message ?: "操作失败"
                })
            }
        }
    }

    private fun card(box: LinearLayout, title: String, subtitle: String, tint: Int, click: () -> Unit) = with(app) {
        val line = row().apply {
            background = shape(blend(panel, tint, .08f), 16)
            setPadding(dp(14), dp(12), dp(10), dp(12))
        }
        line.addView(column().apply {
            addView(medium(title, 16))
            addView(text(subtitle, 13, muted))
        }, weighted())
        line.addView(icon(R.drawable.ic_next, muted, 4), dp(22), dp(22))
        press(line, "查看$title，$subtitle", 16, click)
        box.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
    }

    private fun restore(op: String, args: JSONObject, title: String, explanation: String, done: () -> Unit) {
        app.calendarDialog().setTitle(title).setMessage(explanation)
            .setNegativeButton("取消", null).setPositiveButton("确认恢复") { _, _ ->
                request(op, args.put("operationId", uid())) {
                    done()
                    app.reload()
                    app.autoSync()
                    app.message("已恢复")
                }
            }.show()
    }

    private fun calendars(scope: String, offset: Int = 0) {
        val local = scope == "local"
        request("calendar.trash", obj("scope" to scope, "offset" to offset)) { result ->
            with(app) {
                detailSheet(if (local) "本机已删除日历" else "服务器已删除日历") { box, sheet ->
                    val items = result.array("items").objects()
                    if (items.isEmpty()) box.addView(text("近 30 天没有可恢复的日历", 14, muted))
                    for (item in items) {
                        val name = item.getString("name")
                        val count = item.getInt("events")
                        val subtitle = "$count 条日程 · " + time(item.getLong("deletedAt")) + " 删除"
                        card(box, name, subtitle, Color.parseColor(item.getString("color"))) {
                            val info = when {
                                !local -> "原来的单独授权、邀请和只读链接不会恢复。团组成员仍按当前身份访问。"
                                session != null -> "恢复后会自动同步到当前登录账号。"
                                else -> "恢复后可继续在本机使用。"
                            }
                            restore("calendar.restore", obj("scope" to scope, "target" to item.getString("id"),
                                "revision" to item.getString("revision")), "恢复「$name」？", "同时恢复 $count 条日程。$info") {
                                sheet.dismiss()
                            }
                        }
                    }
                    if (offset > 0) box.addView(button("上一页") { sheet.dismiss(); calendars(scope, offset - 20) })
                    if (result.optBoolean("more")) box.addView(button("下一页") { sheet.dismiss(); calendars(scope, offset + 20) })
                }
            }
        }
    }

    fun events(book: Book, eventId: String? = null, pages: List<Long> = emptyList(), restored: () -> Unit = {}) {
        val history = eventId != null
        val args = obj("calendarId" to book.id, "eventId" to eventId, "before" to pages.lastOrNull())
        request(if (history) "event.history" else "event.trash", args) { result ->
            with(app) {
                detailSheet(if (history) "历史版本" else "已删除日程") { box, sheet ->
                    box.addView(text(book.name + " · 近 30 天", 14, muted))
                    val items = result.array("items").objects()
                    if (items.isEmpty()) box.addView(text("没有可恢复的记录", 15, muted))
                    for (item in items) {
                        val record = item.getJSONObject("record")
                        val event = record.getJSONObject("event")
                        val title = event.getString("title")
                        val ver = record.getLong("version")
                        val date = time(item.getLong("at"))
                        val subtitle = (if (history) "版本 $ver · $date 存档" else "$date 删除") + "\n" + period(event)
                        val tint = runCatching { Color.parseColor(event.optString("color")) }.getOrNull()
                            ?: Color.parseColor(book.color)
                        card(box, title, subtitle, tint) {
                            detailSheet(title) { preview, dialog ->
                                val actor = if (book.origin.isEmpty()) "本机" else item.getString("actor")
                                preview.addView(text("版本 $ver · $actor · $date", 13, muted))
                                preview.addView(medium(period(event), 16))
                                for (key in listOf("location", "url", "notes")) {
                                    event.optString(key).takeIf(String::isNotBlank)?.let { preview.addView(text(it)) }
                                }
                                event.array("checklist").objects().forEach {
                                    preview.addView(text((if (it.optBoolean("done")) "✓ " else "○ ") + it.getString("text")))
                                }
                                val id = record.getString("id")
                                fun closeAll() { dialog.dismiss(); sheet.dismiss(); restored() }
                                if (!history) preview.addView(button("查看历史版本") { events(book, id) { closeAll() } })
                                preview.addView(sheetPrimaryButton("恢复此版本") {
                                    val target = obj("calendarId" to book.id, "eventId" to id,
                                        "baseVersion" to item.getLong("baseVersion"), "revision" to item.getLong("seq"))
                                    val detail = if (event.has("repeat")) "将恢复整个重复系列，包含单次例外。" else ""
                                    restore("event.restore", target, "恢复「$title」？",
                                        "将在「${book.name}」中生成一个新版本。$detail") { closeAll() }
                                })
                            }
                        }
                    }
                    if (pages.isNotEmpty()) box.addView(button("上一页") {
                        sheet.dismiss(); events(book, eventId, pages.dropLast(1), restored)
                    })
                    if (result.optBoolean("more") && items.isNotEmpty()) box.addView(button("下一页") {
                        sheet.dismiss(); events(book, eventId, pages + items.last().getLong("seq"), restored)
                    })
                }
            }
        }
    }

    private fun period(event: JSONObject): String {
        val span = event.getJSONObject("span")
        val start = span.getString("start")
        val end = span.getString("end")
        return if (span.getString("kind") == "date") {
            val last = LocalDate.parse(end).minusDays(1).toString()
            if (last == start) "$start · 全天" else "$start 至 $last · 全天"
        } else start.take(16).replace('T', ' ') + " 至 " + end.take(16).replace('T', ' ') + " " + span.optString("zone")
    }
}
