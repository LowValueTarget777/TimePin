package org.timepin.app

import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

private val triggers = linkedMapOf(
    "change" to "日程变化 · 同批次合并",
    "tomorrow" to "明日日程",
    "rest" to "明天是休息日",
    "streak" to "连续工作至少 6 天",
    "weekly" to "每周日汇总近 7 天工时",
)

private fun destinations(snapshot: JSONObject): Map<String, String> = buildMap {
    put("inbox", "站内记录")
    for (item in snapshot.array("destinations").objects()) {
        val id = item.getString("id")
        if (id != "inbox") put(id, "Webhook · " + item.getString("name"))
    }
}

private fun triggerLabel(rule: JSONObject): String {
    val key = rule.getString("trigger")
    val label = triggers[key] ?: error("暂不支持这类自动化")
    return if (key == "change") label else "$label · ${rule.getString("time")} ${rule.getString("timeZone")}"
}

private fun timestamp(seconds: Long): String = Instant.ofEpochSecond(seconds)
    .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

internal fun automationConfirmation(book: Book, op: String, args: JSONObject, snapshot: JSONObject): String {
    val id = args.getString("id")
    val old = snapshot.getJSONArray("items").objects().find { it.getString("id") == id }
    require(args.getLong("baseVersion") == (old?.getLong("version") ?: 0L)) { "规则已变化，请刷新" }
    if (op == "automation.delete") {
        require(old != null) { "规则已删除" }
        return "删除「${book.name}」中的规则「${old.getString("name")}」？"
    }
    val destination = args.getString("destination")
    val name = destinations(snapshot)[destination] ?: error("通知目标已停用，请重新选择")
    val scope = if (args.getBoolean("participantOnly")) "仅我参与" else "日历内全部日程"
    val keyword = args.getString("keyword").takeIf { it.isNotBlank() }?.let { " · 标题含「$it」" }.orEmpty()
    val status = if (args.getBoolean("enabled")) "启用" else "暂停"
    val notice = if (destination == "inbox") "" else "\n启用后日程摘要将发送到该外部服务。"
    return "在「${book.name}」$status「${args.getString("name")}」？\n" +
        triggerLabel(args) + "\n$scope$keyword\n通知目标 · $name$notice"
}

/** The server runs the rules. No background jobs or delivery credentials live here. */
internal class AutomationScreen(private val planner: PlannerScreen) {
    private val app = planner.app

    fun choose() = with(app) {
        val account = Account.read(app)
        val options = books.filter { account != null && it.origin == account.origin && it.user == account.user &&
            it.role != "none" && it.publication.isEmpty() }
        when (options.size) {
            0 -> message("请先登录服务器并完成日历同步")
            1 -> open(options.first())
            else -> calendarDialog().setTitle("选择日历").setItems(options.map { it.name }.toTypedArray()) { _, i ->
                open(options[i])
            }.show()
        }
        Unit
    }

    fun open(book: Book) {
        planner.call(book, "automation.list") { snapshot ->
            val items = snapshot.getJSONArray("items").objects()
            val targets = destinations(snapshot)
            with(app) {
                detailSheet("自动化中心") { box, dlg ->
                    box.addView(medium(book.name, 16))
                    box.addView(text("规则仅属于你的账号，由服务器执行。手机离线时仍会运行。", 13, muted))
                    box.addView(settingRow("执行记录", R.drawable.ic_list, green) { log(book) })
                    if (items.size < 20) {
                        box.addView(settingRow("新建规则", R.drawable.ic_sliders, green) {
                            edit(book, snapshot, null) { dlg.dismiss(); open(book) }
                        })
                    } else box.addView(text("本日历的 20 条规则已满。", 13, muted))
                    if (items.isEmpty()) box.addView(text("暂无规则。试试订阅改班通知或明日日程。", 14, muted))
                    for (rule in items) {
                        val active = rule.getBoolean("enabled")
                        val tint = if (active) green else muted
                        val card = column().apply {
                            background = shape(blend(panel, tint, .07f), 14)
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                        }
                        val title = rule.getString("name")
                        card.addView(medium(title + if (active) " · 已启用" else " · 已暂停", 15, tint))
                        card.addView(text(triggerLabel(rule), 14))
                        val target = targets[rule.getString("destination")] ?: "目标已停用"
                        card.addView(text(target, 13, muted))
                        val next = rule.optLong("nextAt")
                        if (active && next > 0) card.addView(text("下次执行 · " + timestamp(next) + "（本机时间）", 13, muted))
                        press(card, "编辑规则 $title", 14) { edit(book, snapshot, rule) { dlg.dismiss(); open(book) } }
                        box.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                    }
                }
            }
        }
    }

    private fun edit(book: Book, snapshot: JSONObject, prior: JSONObject?, saved: () -> Unit) = with(app) {
        val box = padded()
        val id = prior?.getString("id") ?: uid()
        val base = prior?.getLong("version") ?: 0L
        val name = field("规则名称", prior?.getString("name").orEmpty()).apply { contentDescription = "规则名称" }
        box.addView(name)
        fun check(label: String, value: Boolean) = CheckBox(app).apply {
            text = label
            setTextColor(ink)
            isChecked = value
            box.addView(this)
        }
        fun select(label: String, options: Map<String, String>, selected: String) = calendarSpinner().apply {
            box.addView(text(label, 13, muted))
            contentDescription = label
            adapter = ArrayAdapter(app, android.R.layout.simple_spinner_dropdown_item, options.values.toList())
            setSelection(options.keys.indexOf(selected).coerceAtLeast(0))
            box.addView(this)
        }
        val enabled = check("启用规则", prior?.getBoolean("enabled") ?: true)
        val trigger = select("触发条件", triggers, prior?.getString("trigger") ?: "change")
        val time = button(prior?.getString("time") ?: "20:00") {}
        time.contentDescription = "执行时间"
        time.setOnClickListener {
            val initial = LocalTime.parse(time.text)
            calendarTimeDialog(app, { _, h, m -> time.text = "%02d:%02d".format(Locale.ROOT, h, m) },
                initial.hour, initial.minute, true).show()
        }
        val timeLabel = text("执行时间", 13, muted)
        box.addView(timeLabel)
        box.addView(time)
        val zones = (listOf(ZoneId.systemDefault().id, "Asia/Shanghai", "UTC") + ZoneId.getAvailableZoneIds().sorted())
            .associateWith { it }
        val zone = select("执行时区", zones, prior?.getString("timeZone") ?: ZoneId.systemDefault().id)
        val zoneLabel = box.getChildAt(box.indexOfChild(zone) - 1)
        fun refreshTime() {
            val display = if (triggers.keys.elementAt(trigger.selectedItemPosition) == "change") View.GONE else View.VISIBLE
            for (v in listOf(timeLabel, time, zoneLabel, zone)) v.visibility = display
        }
        trigger.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) {}
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) = refreshTime()
        }
        refreshTime()
        val keyword = field("标题关键词（可选）", prior?.optString("keyword").orEmpty()).apply { contentDescription = "标题关键词" }
        box.addView(keyword)
        val only = check("只看我参与的日程", prior?.optBoolean("participantOnly") ?: false)
        val targets = destinations(snapshot)
        val previousTarget = prior?.getString("destination") ?: "inbox"
        val destination = select("通知目标", targets, previousTarget)
        if (previousTarget !in targets) box.addView(text("原目标已停用，请重新选择。", 13, muted))
        if (targets.size > 1) box.addView(text("选择 Webhook 后，服务器会向外部服务发送日程摘要。", 13, muted))
        val remove = button("删除规则") {}
        if (prior != null) box.addView(remove)
        val editor = form(if (prior == null) "新建规则" else "编辑规则", box, "保存规则") { dlg ->
            val title = name.text.toString().trim()
            require(title.isNotEmpty()) { "请填写规则名称" }
            val args = obj("id" to id, "baseVersion" to base, "name" to title, "enabled" to enabled.isChecked,
                "trigger" to triggers.keys.elementAt(trigger.selectedItemPosition), "time" to time.text.toString(),
                "timeZone" to zone.selectedItem.toString(), "keyword" to keyword.text.toString().trim(),
                "participantOnly" to only.isChecked, "destination" to targets.keys.elementAt(destination.selectedItemPosition))
            fun save() = planner.call(book, "automation.save", args, true) { dlg.dismiss(); saved() }
            if (args.getString("destination") == "inbox") save()
            else calendarDialog().setMessage(automationConfirmation(book, "automation.save", args, snapshot))
                .setNegativeButton("取消", null).setPositiveButton("确认保存") { _, _ -> save() }.show()
        }
        remove.setOnClickListener {
            val args = obj("id" to id, "baseVersion" to base)
            calendarDialog().setMessage(automationConfirmation(book, "automation.delete", args, snapshot))
                .setNegativeButton("取消", null).setPositiveButton("确认删除") { _, _ ->
                    planner.call(book, "automation.delete", args, true) { editor.dismiss(); saved() }
                }.show()
        }
    }

    private fun log(book: Book) = with(app) {
        detailSheet("执行记录") { box, dialog ->
            fun load(before: Long?) {
                planner.call(book, "automation.log", obj("before" to before)) { page ->
                    if (!dialog.isShowing) return@call
                    val items = page.getJSONArray("items").objects()
                    if (before == null && items.isEmpty()) box.addView(text("暂无执行记录", 14, muted))
                    for (entry in items) {
                        val state = when (entry.getString("status")) {
                            "pending" -> "等待发送"
                            "sent" -> "已送达"
                            "failed" -> "发送失败"
                            else -> "已停止"
                        }
                        box.addView(medium(entry.getString("name") + " · " + state, 15))
                        box.addView(text(entry.getString("summary"), 14))
                        box.addView(text(timestamp(entry.getLong("at")) + " · 尝试 " + entry.getInt("attempts") + " 次", 13, muted)
                            .apply { setPadding(0, dp(5), 0, dp(16)) })
                    }
                    if (page.optBoolean("more")) {
                        val more = button("更早记录") {}
                        more.setOnClickListener { box.removeView(more); load(page.getLong("nextBefore")) }
                        box.addView(more)
                    }
                }
            }
            load(null)
        }
    }
}
