package org.timepin.app

import android.graphics.Color
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal class RosterScreen(private val planner: PlannerScreen, private val calendar: Book) {
    private val app = planner.app
    private val manage = calendar.role in setOf("manager", "editor")

    fun open() {
        val templates = mutableListOf<JSONObject>()
        fun page(before: Long?) {
            planner.call(calendar, "shift.list", obj("before" to before)) { result ->
                templates.addAll(result.getJSONArray("items").objects())
                if (result.optBoolean("more")) {
                    val cursor = result.getLong("nextBefore")
                    if (before != null && cursor >= before) app.message("班次列表发生变化，请重新打开")
                    else page(cursor)
                } else menu(templates)
            }
        }
        page(null)
    }

    private fun menu(templates: List<JSONObject>) = with(app) {
        detailSheet("排班与工时") { box, dlg ->
            box.addView(text(calendar.name, 14, muted))
            if (calendar.role != "reader" && templates.isNotEmpty()) {
                box.addView(settingRow("快速排班", R.drawable.ic_calendar, green) { dlg.dismiss(); schedule(templates) })
                box.addView(settingRow("循环排班", R.drawable.ic_sync, green) { dlg.dismiss(); schedule(templates, true) })
            }
            box.addView(settingRow("工时统计", R.drawable.ic_clock, green) { stats() })
            box.addView(medium("班次模板", 16).apply { setPadding(0, dp(16), 0, dp(6)) })
            if (templates.isEmpty()) box.addView(text(if (manage) "先建一个工作班次或休息日，再排班。" else "请联系日历管理员添加班次。", 14, muted))
            if (manage) box.addView(button("新建班次") { template(null) { dlg.dismiss(); open() } })
            templates.forEach { item ->
                val title = item.getString("name") + "\n" + shiftLabel(item.getJSONObject("shift"))
                box.addView(settingRow(title, R.drawable.ic_clock, Color.parseColor(item.getString("color")), showNext = manage) {
                    if (manage) template(item) { dlg.dismiss(); open() }
                })
            }
        }
    }

    private fun template(old: JSONObject?, saved: () -> Unit) = with(app) {
        val id = old?.getString("id") ?: uid()
        val version = old?.getLong("version") ?: 0
        val shift = old?.getJSONObject("shift")
        val box = padded()
        val name = field("班次名称", old?.getString("name").orEmpty()).apply { contentDescription = "班次名称" }
        box.addView(name)
        val rest = CheckBox(app).apply {
            text = "休息日 · 不计工时，不发提醒"
            setTextColor(ink)
            isChecked = shift?.optString("kind") == "rest"
        }
        box.addView(rest)
        val times = column()
        box.addView(times)
        fun visibility() { times.visibility = if (rest.isChecked) View.GONE else View.VISIBLE }
        rest.setOnCheckedChangeListener { _, _ -> visibility() }
        visibility()
        val clocks = row()
        fun clock(label: String, value: String): TextView {
            val time = button(value) {}
            time.contentDescription = label
            time.setOnClickListener {
                val t = LocalTime.parse(time.text)
                calendarTimeDialog(app, { _, h, m -> time.text = "%02d:%02d".format(Locale.ROOT,h,m) },
                    t.hour, t.minute, true).show()
            }
            clocks.addView(time, LinearLayout.LayoutParams(0, dp(44), 1f))
            return time
        }
        times.addView(text("上下班时间 · 结束早于开始时按跨夜计算", 13, muted))
        val start = clock("上班时间", shift?.optString("start", "09:00") ?: "09:00")
        clocks.addView(text("至", 14, muted))
        val end = clock("下班时间", shift?.optString("end", "18:00") ?: "18:00")
        times.addView(clocks)
        val zones = (listOfNotNull(shift?.optString("zone")?.ifEmpty { null }, ZoneId.systemDefault().id,
            "Asia/Shanghai", "UTC") + ZoneId.getAvailableZoneIds().sorted()).distinct()
        val zone = calendarSpinner().apply {
            contentDescription = "班次时区"
            adapter = ArrayAdapter(app, android.R.layout.simple_spinner_dropdown_item, zones)
        }
        times.addView(text("班次时区", 13, muted))
        times.addView(zone)
        times.addView(text("休息时长（分钟）", 13, muted))
        val pause = field("休息时长", (shift?.optInt("breakMinutes") ?: 0).toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            contentDescription = "休息时长"
        }
        times.addView(pause)
        val prior = old?.optJSONArray("reminderMinutes")
        val minutes = prior?.let { a -> (0 until a.length()).joinToString(",") { a.getInt(it).toString() } } ?: "30"
        val remind = field("留空关闭提醒", minutes).apply { contentDescription = "提前提醒" }
        times.addView(text("提前提醒（分钟）· 多次用逗号分隔，0 表示准时", 13, muted))
        times.addView(remind)
        if (!Reminders.enabled(app)) times.addView(text("需在设置中开启日程通知才能收到提醒。", 13, muted))
        box.addView(text("班次颜色", 13, muted))
        val color = field("#RRGGBB", old?.getString("color") ?: "#278B77").apply { contentDescription = "班次颜色" }
        val colors = row()
        for (hex in listOf("#278B77", "#357CB3", "#8262A7", "#C66A42", "#AD515C", "#486494")) {
            colors.addView(button("") { color.setText(hex) }.apply {
                contentDescription = "使用颜色 $hex"
                background = shape(Color.parseColor(hex), 8)
            }, LinearLayout.LayoutParams(0, dp(32), 1f).apply { setMargins(dp(2),dp(4),dp(2),dp(4)) })
        }
        box.addView(colors)
        box.addView(color)
        val remove = button("删除模板") {}
        if (old != null) box.addView(remove)
        val editor = form(if (old == null) "新建班次" else "修改班次", box, "保存模板") { dlg ->
            val title = name.text.toString().trim()
            val tint = color.text.toString().trim().uppercase()
            require(title.isNotBlank()) { "请填写班次名称" }
            require(colorPattern.matches(tint)) { "颜色格式应为 #RRGGBB" }
            val spec = if (rest.isChecked) obj("kind" to "rest") else obj("kind" to "work",
                "start" to start.text.toString(), "end" to end.text.toString(), "zone" to zone.selectedItem.toString(),
                "breakMinutes" to (pause.text.toString().toIntOrNull() ?: error("请填写休息分钟数")))
            val alerts = if (rest.isChecked || remind.text.isBlank()) emptyList() else
                remind.text.toString().split(',', '，').map { it.trim().toIntOrNull() ?: error("请填写提醒分钟数") }.sorted()
            val args = obj("id" to id, "baseVersion" to version, "name" to title, "shift" to spec,
                "color" to tint, "reminderMinutes" to JSONArray(alerts))
            planner.call(calendar, "shift.save", args, true) { dlg.dismiss(); saved() }
        }
        remove.setOnClickListener {
            calendarDialog().setMessage("删除此模板？已排好的日程会保留。").setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    planner.call(calendar, "shift.delete", obj("id" to id, "baseVersion" to version), true) {
                        editor.dismiss(); saved()
                    }
                }.show()
        }
    }

    private fun dateField(box: LinearLayout, label: String, value: LocalDate): TextView = with(app) {
        box.addView(text(label, 13, muted))
        val pick = button(value.toString()) {}
        pick.contentDescription = label
        pick.setOnClickListener {
            val date = LocalDate.parse(pick.text)
            calendarDateDialog(app, { _, y, m, d -> pick.text = LocalDate.of(y, m+1, d).toString() },
                date.year, date.monthValue-1, date.dayOfMonth).show()
        }
        box.addView(pick)
        pick
    }

    private fun cycle(templates: List<JSONObject>, done: (Map<LocalDate, JSONObject>) -> Unit) = with(app) {
        val pattern = mutableListOf<JSONObject>()
        val box = padded()
        val start = dateField(box, "开始日期", day)
        val last = dateField(box, "结束日期（含）", YearMonth.from(day).atEndOfMonth())
        val summary = medium("", 16)
        fun draw() {
            summary.text = if (pattern.isEmpty()) "依次点选班次，可重复点选" else pattern.joinToString(" → ") { it.getString("name") }
        }
        draw()
        box.addView(summary)
        box.addView(button("撤回上一步") { if (pattern.isNotEmpty()) pattern.removeAt(pattern.lastIndex); draw() })
        for (item in templates) {
            box.addView(button(item.getString("name") + " · " + shiftLabel(item.getJSONObject("shift"))) {
                if (pattern.size < 366) { pattern.add(item); draw() }
            }.apply { contentDescription = "加入循环 " + item.getString("name") })
        }
        form("循环排班", box, "填入月历") { dlg ->
            val assignment = cycleRoster(LocalDate.parse(start.text), LocalDate.parse(last.text), pattern)
            dlg.dismiss()
            done(assignment)
        }
        Unit
    }

    private fun schedule(templates: List<JSONObject>, cycleFirst: Boolean = false) = with(app) {
        val assignments = sortedMapOf<LocalDate, JSONObject>()
        var month = YearMonth.from(day)
        val box = padded()
        val pick = button("") {}
        val grid = column()
        val count = text("", 13, muted)
        val source = field("班表编号", "default").apply { contentDescription = "班表编号" }
        var template = templates.first()
        fun use(item: JSONObject) {
            template = item
            val tint = Color.parseColor(item.getString("color"))
            pick.background = shape(tint)
            pick.setTextColor(onColor(tint))
            pick.text = item.getString("name") + " · " + shiftLabel(item.getJSONObject("shift")) + "  ▾"
        }
        use(template)
        pick.contentDescription = "切换班次"
        pick.setOnClickListener {
            val labels = templates.map { it.getString("name") + " · " + shiftLabel(it.getJSONObject("shift")) }
            calendarDialog().setTitle("切换班次").setItems(labels.toTypedArray()) { _, i -> use(templates[i]) }.show()
        }
        box.addView(pick)
        box.addView(text("点日期排班，再点同一班次取消。未选择的日期保持原样。", 13, muted))
        box.addView(grid)
        box.addView(count)
        val opts = MonthOptions.read(app)
        fun draw() {
            count.text = "已选 ${assignments.size} 天 · ${calendar.name}"
            grid.removeAllViews()
            val head = row()
            head.addView(button("‹") { month = month.minusMonths(1); draw() })
            head.addView(medium("${month.year} 年 ${month.monthValue} 月", 16).apply { gravity = Gravity.CENTER }, weighted())
            head.addView(button("›") { month = month.plusMonths(1); draw() })
            grid.addView(head)
            val week = row()
            opts.weekdays.forEach { week.addView(text(it.toString(), 13, muted).apply { gravity = Gravity.CENTER }, weighted()) }
            grid.addView(week)
            val lead = opts.lead(month.atDay(1))
            repeat((lead + month.lengthOfMonth() + 6) / 7) { weekIndex ->
                val line = row()
                repeat(7) { column ->
                    val n = weekIndex * 7 + column - lead + 1
                    val cell = text("", 12).apply { gravity = Gravity.CENTER }
                    if (n in 1..month.lengthOfMonth()) {
                        val date = month.atDay(n)
                        val item = assignments[date]
                        val title = item?.getString("name").orEmpty()
                        cell.text = "$n\n" + title
                        cell.maxLines = 2
                        cell.ellipsize = TextUtils.TruncateAt.END
                        cell.contentDescription = date.toString() + if (item == null) " 未排" else " $title"
                        if (item != null) {
                            val tint = Color.parseColor(item.getString("color"))
                            cell.background = shape(tint, 8)
                            cell.setTextColor(onColor(tint))
                        } else cell.background = shape(blend(panel, green, .07f), 8)
                        cell.setOnClickListener {
                            if (item === template) assignments.remove(date)
                            else if (item == null && assignments.size == 366) message("一次最多排 366 天")
                            else assignments[date] = template
                            draw()
                        }
                    }
                    line.addView(cell, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(1),dp(1),dp(1),dp(1)) })
                }
                grid.addView(line)
            }
        }
        fun fillCycle() = cycle(templates) { days ->
            if ((days.keys + assignments.keys).size > 366) message("一次最多排 366 天")
            else {
                assignments.putAll(days)
                month = YearMonth.from(days.keys.first())
                draw()
            }
        }
        draw()
        box.addView(button("按循环填入") { fillCycle() })
        box.addView(text("班表编号 · 同一本日历里使用相同编号可修订旧班次。", 13, muted))
        box.addView(source)
        form("快速排班", box, "预览排班") { dlg ->
            previewShiftBatch(calendar, rosterBatch(source.text.toString().trim(), assignments)) { dlg.dismiss() }
        }
        if (cycleFirst) fillCycle()
    }

    private fun stats() = with(app) {
        val box = padded()
        val month = YearMonth.from(day)
        val start = dateField(box, "统计开始", month.atDay(1))
        val last = dateField(box, "统计结束（含）", month.atEndOfMonth())
        box.addView(text("每日标准工时（分钟）", 13, muted))
        val standard = field("标准工时", "480").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        box.addView(standard)
        box.addView(text("仅统计标有班次的日程。夜班按上班日期归属，扣除休息时间。节假日沿用显示设置。", 13, muted))
        form("工时统计", box, "查看统计") { dlg ->
            val first = LocalDate.parse(start.text)
            val until = LocalDate.parse(last.text).plusDays(1)
            val days = ChronoUnit.DAYS.between(first, until)
            require(days in 1L..366L) { "统计范围应为 1 至 366 天" }
            val minutes = standard.text.toString().toIntOrNull()
            require(minutes != null && minutes in 1..1440) { "标准工时应为 1 至 1440 分钟" }
            val holidays = DateNotes.holidays(app, MonthOptions.read(app).region(app))
            val dates = (0L until days).map { first.plusDays(it).toString() }.filter {
                holidays.has(it) && !holidays.getString(it).contains("上班")
            }
            val from = LocalDate.now().takeIf { !it.isBefore(first) && it < until } ?: first
            val args = obj("start" to first.toString(), "end" to until.toString(), "from" to from.toString(),
                "standardMinutes" to minutes, "holidayDates" to JSONArray(dates))
            planner.call(calendar, "shift.stats", args) { result ->
                dlg.dismiss()
                detailSheet("工时统计") { out, _ ->
                    fun time(key: String) = result.getLong(key).let { "${it / 60} 小时 ${it % 60} 分" }
                    out.addView(text("${calendar.name} · $first 至 ${until.minusDays(1)}", 14, muted))
                    out.addView(medium(time("workMinutes"), 24, green))
                    out.addView(text("出勤 ${result.getInt("workDays")} 天 · 夜班 ${result.getInt("nightShifts")} 次 · 休息 ${result.getInt("restDays")} 天"))
                    out.addView(text("加班  " + time("overtimeMinutes")))
                    out.addView(text("节假日  " + time("holidayMinutes")))
                    val wait = result.getInt("daysUntilRest")
                    out.addView(text(when (wait) {
                        -1 -> "从 $from 到统计结束未安排休息日"
                        0 -> "$from 休息"
                        else -> "从 $from 起，$wait 天后休息"
                    }, 14, muted))
                }
            }
        }
        Unit
    }
}
