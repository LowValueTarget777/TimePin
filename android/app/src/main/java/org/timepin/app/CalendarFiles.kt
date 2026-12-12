package org.timepin.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val OPEN_CALENDAR = 5845
internal const val SAVE_CALENDAR = 5846

internal class CalendarFiles(private val planner: PlannerScreen) {
    private val app = planner.app
    private val zones by lazy {
        (listOf(ZoneId.systemDefault().id, "Asia/Shanghai", "UTC") + ZoneId.getAvailableZoneIds().sorted()).distinct()
    }

    private fun zonePicker() = app.calendarSpinner().apply {
        contentDescription = "默认时区"
        adapter = ArrayAdapter(app, android.R.layout.simple_spinner_dropdown_item, zones)
    }

    fun open(book: Book) = with(app) {
        val online = book.origin.isNotEmpty()
        val ready = book.publication.isEmpty()
        val editor = book.role != "reader"
        val page = month
        detailSheet("日历文件与订阅") { box, _ ->
            box.addView(medium(book.name, 16))
            box.addView(text(when {
                !online -> "本机日历 · 文件在手机上转换"
                !ready -> "正在首次同步，完成后可导入和导出 ICS"
                else -> "已连接 · ICS 使用服务器副本，建议先完成同步"
            }, 13, muted))
            if (ready && editor) box.addView(settingRow("导入 ICS", R.drawable.ic_calendar, green) {
                val body = padded()
                val zone = zonePicker()
                body.addView(text("请选择没有注明时区的日程所用的时区。单个文件最大 1 MiB，最多 5000 项。", 14, muted))
                body.addView(zone)
                form("导入 ICS", body, "选择文件") { dialog ->
                    dialog.dismiss()
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    pick(intent, OPEN_CALENDAR, target(book).apply { putString("timeZone", zone.selectedItem.toString()) })
                }
            })
            fun export(label: String, ext: String, mime: String) {
                box.addView(settingRow(label, R.drawable.ic_list, green) {
                    val name = if (ext == "ics") "TimePin.ics" else "TimePin-$page.$ext"
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime).putExtra(Intent.EXTRA_TITLE, name)
                    pick(intent, SAVE_CALENDAR, target(book).apply {
                        putString("format", ext)
                        putString("month", page.toString())
                    })
                })
            }
            if (ready) export("整本导出 ICS", "ics", "text/calendar")
            box.addView(text("当前月 · $page · 按本机副本导出", 13, muted))
            export("日程表 CSV", "csv", "text/csv")
            export("月历图片 PNG", "png", "image/png")
            export("打印月历 PDF", "pdf", "application/pdf")
            if (online && ready) {
                if (editor) box.addView(settingRow("管理订阅", R.drawable.ic_sync, green) { subscriptions(book) })
                box.addView(settingRow("连接 CalDAV 客户端", R.drawable.ic_server, green) {
                    detailSheet("CalDAV") { info, _ ->
                        info.addView(text("使用支持 CalDAV 的客户端，选择基本认证。服务器地址为本实例地址后加 /dav/，请使用 HTTPS。"))
                        info.addView(text("用户名填写 timepin。密码填写在网页「接口令牌」中为目标日历创建的令牌。只读用途请授予只读权限。"))
                        info.addView(text("需要断开访问时，在网页撤销这枚令牌。请勿将令牌发给他人或粘贴到对话中。", 14, muted))
                    }
                })
            } else if (!online) box.addView(text("登录并完成同步后可订阅公开日历或通过 CalDAV 访问。", 13, muted))
        }
    }

    fun handle(book: Book, uri: Uri, target: Bundle) = with(app) {
        val account = Account.read(app)
        val format = target.getString("format")
        if (format == null) {
            planner.checked(account, book.origin.isNotEmpty(), {
                val bytes = ByteArrayOutputStream()
                requireNotNull(contentResolver.openInputStream(uri)) { "无法读取文件" }.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(bytes.size() + n <= LocalIcs.maxBytes) { "ICS 文件超过 1 MiB" }
                        bytes.write(buffer, 0, n)
                    }
                }
                val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                plannerRequest(app, book, account, "ics.preview", obj("content" to raw, "timeZone" to target.getString("timeZone")))
                    .getJSONObject("batch")
            }) { batch -> previewShiftBatch(book, batch) {} }
        } else {
            val month = YearMonth.parse(target.getString("month"))
            planner.checked(account, book.origin.isNotEmpty() && format == "ics", {
                fun checkBook() {
                    require(Account.read(app) == account && db.accountBooks(app).any {
                        it.id == book.id && it.origin == book.origin && it.user == book.user && it.role != "none"
                    }) { "账号或日历已变化" }
                }
                checkBook()
                val content = if (format == "ics") plannerRequest(app, book, account, "ics.export", obj()).getString("content") else null
                val print = if (content == null) {
                    val zone = ZoneId.systemDefault()
                    val slots = db.agenda(listOf(book), month.atDay(1), month.plusMonths(1).atDay(1), zone)
                    CalendarPrint(book, month, MonthOptions.read(app), slots, zone)
                } else null
                checkBook()
                requireNotNull(contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }.use { output ->
                    when (format) {
                        "ics" -> output.write(requireNotNull(content).toByteArray())
                        "csv" -> requireNotNull(print).csv(output)
                        "png" -> requireNotNull(print).png(output)
                        "pdf" -> requireNotNull(print).pdf(output)
                        else -> error("不支持此格式")
                    }
                }
            }) { message("已导出 " + format.uppercase()) }
        }
    }

    private fun subscriptions(book: Book) {
        planner.call(book, "subscription.list") { result ->
            with(app) {
                detailSheet("管理订阅") { box, dlg ->
                    fun refresh() { dlg.dismiss(); subscriptions(book) }
                    box.addView(text("服务器约每 6 小时刷新一次。订阅源中消失的日程会保留。", 14, muted))
                    box.addView(button("添加公开日历") {
                        val fields = padded()
                        val name = field("订阅名称")
                        val url = field("公开 HTTPS 日历地址")
                        val zone = zonePicker()
                        fields.addView(name)
                        fields.addView(url)
                        fields.addView(text("默认时区", 13, muted))
                        fields.addView(zone)
                        fields.addView(text("服务器会保存并定期访问此地址，请勿粘贴密码或私人令牌。", 13, muted))
                        form("添加公开日历", fields, "订阅") { editor ->
                            val link = url.text.toString().trim()
                            val title = name.text.toString().trim()
                            require(title.isNotEmpty() && Uri.parse(link).scheme == "https") { "请填写名称和公开 HTTPS 地址" }
                            planner.call(book, "subscription.add", obj("url" to link, "name" to title,
                                "timeZone" to zone.selectedItem.toString()), true) { editor.dismiss(); refresh() }
                        }
                    })
                    fun stamp(t: Long) = if (t <= 0) "尚未执行" else Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    for (item in result.getJSONArray("items").objects()) {
                        val name = item.getString("name")
                        box.addView(medium(name, 16))
                        box.addView(text(item.getString("host") + " · " + item.getString("timeZone"), 14))
                        box.addView(text("上次 · " + stamp(item.optLong("lastAt")) + "\n下次 · " + stamp(item.optLong("nextAt")), 13, muted))
                        item.optString("error").takeIf { it.isNotBlank() }?.let { box.addView(text(it, 14)) }
                        fun args() = obj("id" to item.getString("id"), "baseVersion" to item.getLong("version"))
                        box.addView(button("请求刷新") {
                            planner.call(book, "subscription.refresh", args(), true) { message("已加入服务器刷新队列"); refresh() }
                        })
                        box.addView(button("取消订阅") {
                            calendarDialog().setMessage("取消「$name」？已导入的日程会保留。")
                                .setNegativeButton("返回", null).setPositiveButton("取消订阅") { _, _ ->
                                    planner.call(book, "subscription.delete", args(), true) { refresh() }
                                }.show()
                        })
                    }
                }
            }
        }
    }
}
