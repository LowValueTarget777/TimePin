package org.timepin.app

import android.net.Uri
import android.widget.CheckBox
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/** Hash the original bytes, before sampling, rotation or JPEG recompression. */
internal fun scanSource(app: android.content.Context, uri: Uri): String {
    val digest = MessageDigest.getInstance("SHA-256")
    requireNotNull(app.contentResolver.openInputStream(uri)).use { stream ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val bytes = stream.read(buffer)
            if (bytes < 0) break
            digest.update(buffer, 0, bytes)
        }
    }
    return "scan-" + digest.digest().joinToString("") { "%02x".format(it) }
}

private val restTitle = Regex("休息|休|年假|调休|休假|公休|休息日|OFF", RegexOption.IGNORE_CASE)
private val workTitle = Regex("""(?<!\d)([01]?\d|2[0-3])[:：]([0-5]\d)\s*[-~～–—至]\s*([01]?\d|2[0-3])[:：]([0-5]\d)(?!\d)""")

private fun rosterEvent(raw: JSONObject, zone: ZoneId): JSONObject {
    val event = raw.copyJson()
    val span = Span.read(event.getJSONObject("span"))
    val date = span.first
    val title = event.getString("title").trim()
    val times = workTitle.find(title)?.groupValues
    val shift = when {
        span.kind == "timed" -> {
            val start = span.start.substring(11, 16)
            val end = span.end.substring(11, 16)
            val finish = if (end < start) date.plusDays(1) else date
            require(span.last == finish && start != end) { "班表修订只支持不到 24 小时的单次班次，请核对 $date" }
            obj("kind" to "work", "start" to start, "end" to end, "zone" to span.zone, "breakMinutes" to 0)
        }
        !span.isShiftDay() -> error("班表修订需要每天一条，请拆分 $date 的多日安排")
        restTitle.matches(title) -> obj("kind" to "rest")
        times != null -> obj("kind" to "work", "start" to (times[1].padStart(2, '0') + ":" + times[2]),
            "end" to (times[3].padStart(2, '0') + ":" + times[4]), "zone" to zone.id, "breakMinutes" to 0)
        else -> null
    }
    event.put("span", Span("date", date.toString(), date.plusDays(1).toString()).json())
    event.put("shift", shift).put("shiftVersion", 1)
    if (shift?.getString("kind") == "rest") event.put("reminderMinutes", JSONArray())
    return normalize(event)
}

/** Ordinary image keys are stable across deselection and manual date corrections.
 * A roster deliberately addresses the corrected day so a different image can amend it. */
internal fun scanBatch(source: String, originals: List<JSONObject>, edited: List<JSONObject?>, roster: Boolean,
                       zone: ZoneId = ZoneId.systemDefault(), rosterId: String = "default"): JSONObject {
    require(originals.size == edited.size)
    if (roster) require(rosterId.matches(Regex("[a-zA-Z0-9]{1,64}"))) { "班表编号请用 1 至 64 位字母或数字" }
    val occurrences = mutableMapOf<String, Int>()
    val dates = mutableSetOf<String>()
    val rows = JSONArray()
    for ((index, original) in originals.withIndex()) {
        val day = original.getJSONObject("span").getString("start").take(10)
        val ordinal = occurrences.getOrDefault(day, 0) + 1
        occurrences[day] = ordinal
        val entry = edited[index] ?: continue
        val event = if (roster) rosterEvent(entry, zone) else normalize(entry)
        val key = if (roster) event.getJSONObject("span").getString("start") else "$day-$ordinal"
        require(dates.add(key)) { "$key 有多个班次，修订模式每天只能选一条" }
        rows.put(obj("externalId" to key, "event" to event))
    }
    require(rows.length() > 0) { "请至少选择一条日程" }
    return obj("source" to if (roster) "roster-$rosterId" else source, "rows" to rows)
}

internal data class ShiftChange(val row: JSONObject, val outcome: String, val previous: JSONObject?) {
    val writable get() = outcome == "created" || outcome == "updated"
}

internal fun Store.previewShifts(book: Book, batch: JSONObject, operationId: String, account: Account?): List<ShiftChange> = atomic {
    val input = batch.getJSONArray("rows")
    require(input.objects().all { it.optString("externalId").isNotBlank() && !it.has("acceptCurrent") })
    val preview = requireOk(Commands(this).run(book, obj("v" to 1, "op" to "import.preview", "operationId" to operationId,
        "calendarId" to book.id, "batch" to batch), account))
    preview.getJSONArray("rows").objects().map { outcome ->
        val row = input.getJSONObject(outcome.getInt("index")).copyJson()
        row.put("baseVersion", outcome.getLong("baseVersion"))
        val status = outcome.getString("outcome")
        val previous = if (status != "updated" && status != "conflict") null else
            rows().entry(book.id, outcome.getString("eventId"))?.takeIf { it.live }?.let { JSONObject(it.json).getJSONObject("event") }
        ShiftChange(row, status, previous)
    }
}

private fun displayChange(event: JSONObject): String {
    val span = Span.read(event.getJSONObject("span"))
    val time = when {
        event.optJSONObject("shift")?.optString("kind") == "work" -> event.getJSONObject("shift").let {
            it.getString("start") + "–" + it.getString("end") + " · 休息 " + it.getInt("breakMinutes") + " 分钟"
        }
        span.kind == "timed" -> span.start.substring(11, 16) + "–" + span.end.take(16).replace('T', ' ')
        span.isShiftDay() -> "全天"
        else -> "至 " + span.last.minusDays(1)
    }
    return event.getString("title") + " · " + time
}

internal fun MainActivity.previewShiftBatch(book: Book, batch: JSONObject, done: () -> Unit) {
    val session = Account.read(this)
    val key = uid()
    planner.checked(session, false, { db.previewShifts(book, batch, key, session) }) { results ->
        val box = padded()
        val writable = results.count { it.writable }
        box.addView(text("共 ${results.size} 条，$writable 条可导入。未列出的日期保持不变，已手动修改的日程不会被覆盖。", 14, muted))
        val selected = BooleanArray(results.size) { results[it].writable }
        val controls = row()
        val page = column()
        val size = 40
        val count = text("", 13, muted)
        fun countSelected() { count.text = "共勾选 ${selected.count { it }} 条 · 确认时提交所有页已选日程" }
        if (results.size > size) {
            box.addView(count)
            box.addView(controls)
            countSelected()
            box.addView(button("切换全选") {
                val choose = !selected.any { it }
                for (index in selected.indices) selected[index] = choose && results[index].writable
                countSelected()
                for (i in 0 until page.childCount) {
                    val field = page.getChildAt(i) as? CheckBox ?: continue
                    field.isChecked = selected[field.tag as Int]
                }
            })
        }
        box.addView(page)
        fun render(offset: Int) {
            controls.removeAllViews()
            page.removeAllViews()
            val end = minOf(results.size, offset + size)
            if (offset > 0) controls.addView(button("上一页") { render(offset - size) })
            if (results.size > size) controls.addView(text("${offset+1} – $end", 14))
            if (end < results.size) controls.addView(button("下一页") { render(end) })
            for (index in offset until end) {
                val change = results[index]
                val event = change.row.getJSONObject("event")
                val action = when (change.outcome) {
                    "created" -> "新增"
                    "updated" -> "更新"
                    "unchanged" -> "未变化"
                    "conflict" -> "保留已有修改"
                    else -> "无写入权限"
                }
                val date = event.getJSONObject("span").getString("start").take(10)
                page.addView(CheckBox(this).apply {
                    setTextColor(if (change.writable) ink else muted)
                    text = "$action · $date\n" + displayChange(event)
                    tag = index
                    isChecked = selected[index]
                    isEnabled = change.writable
                    setOnCheckedChangeListener { _, checked -> selected[index] = checked; countSelected() }
                })
                change.previous?.let { page.addView(text("原日程 · " + displayChange(it), 13, muted)) }
            }
        }
        render(0)
        form("核对导入变更", box, "确认导入") { dlg ->
            require(Account.read(this) == session) { "账号已切换，请重新预览" }
            val rows = results.filterIndexed { index, change -> change.writable && selected[index] }.map { it.row }
            if (rows.isEmpty()) {
                dlg.dismiss()
                done()
                message("没有日程需要导入")
                return@form
            }
            val chosenBatch = obj("source" to batch.getString("source"), "rows" to JSONArray(rows))
            val command = obj("v" to 1, "op" to "import.commit", "calendarId" to book.id,
                "operationId" to key, "batch" to chosenBatch)
            execute(book, command) { receipt ->
                val count = receipt.array("rows").objects().count { it.optString("outcome") in setOf("created","updated") }
                dlg.dismiss()
                done()
                reload()
                autoSync()
                message("已导入 $count 条，跳过 ${results.size - count} 条")
            }
        }
    }
}
