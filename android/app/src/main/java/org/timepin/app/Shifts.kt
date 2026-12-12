package org.timepin.app

import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

internal fun Span.isShiftDay() = kind == "date" && first.plusDays(1) == last

private val clock = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
private val shiftZones by lazy { ZoneId.getAvailableZoneIds() + "UTC" }

internal fun checkShift(shift: JSONObject) {
    if (shift.getString("kind") == "rest") {
        require(shift.length() == 1) { "休息日不能填写工作时段" }
        return
    }
    require(shift.getString("kind") == "work" &&
        shift.keys().asSequence().all { it in setOf("kind", "start", "end", "zone", "breakMinutes") })
    val start = shift.getString("start")
    val end = shift.getString("end")
    require(clock.matches(start) && clock.matches(end) && start != end) { "请输入有效且不同的上下班时间" }
    val zone = shift.getString("zone")
    require(zone in shiftZones) { "请选择有效时区" }
    val pause = shift.get("breakMinutes")
    val minutes = (ChronoUnit.MINUTES.between(LocalTime.parse(start), LocalTime.parse(end)) + 1440) % 1440
    require(pause is Number && pause.toDouble() == pause.toInt().toDouble() && pause.toLong() in 0L until minutes) {
        "休息时间必须短于整个班次"
    }
}

internal fun shiftStart(day: LocalDate, shift: JSONObject): ZonedDateTime =
    day.atTime(LocalTime.parse(shift.getString("start"))).atZone(ZoneId.of(shift.getString("zone")))

internal fun shiftEnd(day: LocalDate, shift: JSONObject): ZonedDateTime {
    val end = shift.getString("end")
    val date = if (end < shift.getString("start")) day.plusDays(1) else day
    return date.atTime(LocalTime.parse(end)).atZone(ZoneId.of(shift.getString("zone")))
}

private fun workMinutes(day: LocalDate, shift: JSONObject): Long {
    val a = shiftStart(day, shift)
    val z = shiftEnd(day, shift)
    val minutes = Duration.between(a, z).toMinutes() - shift.getInt("breakMinutes")
    return minutes.coerceAtLeast(0)
}

/** Use the same window and expanded occurrences as the month, including moved exceptions.
 * Count an overnight shift on its start day. DST affects elapsed time, not the day assignment. */
internal fun Store.shiftStats(book: Book, args: JSONObject): JSONObject = atomic {
    val current = rows().book(book.id)
    require(current != null && current.origin == book.origin && current.user == book.user && current.role != "none")
    val start = LocalDate.parse(args.getString("start"))
    val end = LocalDate.parse(args.getString("end"))
    val from = LocalDate.parse(args.optString("from", start.toString()))
    require(from >= start && from < end) { "起算日期必须位于统计区间内" }
    val standard = args.optInt("standardMinutes", 480)
    require(standard in 1..1440)
    val holidays = args.array("holidayDates").strings().map(LocalDate::parse).toSet()
    shiftTotals(listOf(current), start, end, from, ZoneId.systemDefault(), standard, holidays)
}

internal fun Store.shiftTotals(books: List<Book>, start: LocalDate, end: LocalDate, from: LocalDate,
    zone: ZoneId, standard: Int = 480, holidays: Set<LocalDate> = emptySet()): JSONObject {
    val work = mutableMapOf<LocalDate, Long>()
    val rest = mutableSetOf<LocalDate>()
    var nights = 0
    visitAgenda(books, start, end, zone, accept = { it.has("shift") }) { slot ->
        val shift = slot.shift ?: return@visitAgenda
        val date = slot.span.first
        if (shift.getString("kind") == "rest") {
            rest.add(date)
        } else {
            if (shift.getString("end") < shift.getString("start")) nights++
            work[date] = work.getOrDefault(date, 0L) + workMinutes(date, shift)
        }
    }
    rest.removeAll(work.keys)
    val next = rest.filter { it >= from }.minOrNull()
    return obj("workMinutes" to work.values.sum(), "workDays" to work.size, "restDays" to rest.size,
        "overtimeMinutes" to work.values.sumOf { (it - standard).coerceAtLeast(0) },
        "holidayMinutes" to work.filterKeys { it in holidays }.values.sum(),
        "nightShifts" to nights, "daysUntilRest" to (next?.let { ChronoUnit.DAYS.between(from, it) } ?: -1))
}

internal fun Store.localShiftCommand(book: Book, op: String, args: JSONObject): JSONObject = atomic {
    val sql = rows()
    val current = sql.book(book.id)
    require(current != null && current.origin.isEmpty() && current.user == book.user && current.role != "none") {
        "日历归属或权限已变化"
    }
    val templates = sql.plannerMaterials(book.id, "shift").map { JSONObject(it.json) }
    if (op == "shift.list") {
        val before = args.optLong("before", Long.MAX_VALUE)
        val rows = templates.filter { !it.optBoolean("deleted") && it.getLong("seq") < before }.sortedByDescending { it.getLong("seq") }
        val items = rows.take(50)
        return@atomic obj("items" to JSONArray(items), "more" to (rows.size > items.size),
            "nextBefore" to (items.lastOrNull()?.getLong("seq") ?: 0))
    }
    require(op in setOf("shift.save", "shift.delete"))
    require(current.role in setOf("manager", "editor")) { "需要编辑或管理权限" }
    val id = args.getString("id")
    require(idPattern.matches(id))
    val key = args.getString("operationId")
    val actor = "planner-material:" + book.user
    val fingerprint = hash(op, canonical(args))
    sql.receipt(book.id, actor, key)?.let {
        require(it.fingerprint == fingerprint) { "操作编号已用于其他请求" }
        return@atomic JSONObject(it.reply)
    }
    val old = templates.find { it.getString("id") == id }
    require(old?.optBoolean("deleted") != true) { "班次模板已删除，请使用新编号" }
    val base = args.getLong("baseVersion")
    require((old?.getLong("version") ?: 0L) == base) { "班次模板已变化，请重新打开" }
    val reply = if (op == "shift.delete") {
        require(old != null) { "班次模板不存在" }
        sql.save(PlannerMaterial(book.id, "shift", id, obj("id" to id, "deleted" to true, "seq" to old.getLong("seq")).toString()))
        obj("ok" to true)
    } else {
        val name = args.getString("name").trim()
        val color = args.getString("color").uppercase()
        require(name.isNotEmpty() && name.codePointCount(0, name.length) <= 80 && colorPattern.matches(color)) { "请检查名称和颜色" }
        val shift = args.getJSONObject("shift")
        checkShift(shift)
        val reminders = args.getJSONArray("reminderMinutes")
        checkPlannerFields(obj("reminderMinutes" to reminders))
        require(shift.getString("kind") != "rest" || reminders.length() == 0) { "休息日不设置上班提醒" }
        val seq = old?.getLong("seq") ?: maxOf(Store.reserveAdditions(1), (templates.maxOfOrNull { it.getLong("seq") } ?: 0L) + 1)
        obj("id" to id, "name" to name, "color" to color, "shift" to shift, "reminderMinutes" to reminders,
            "version" to (base + 1), "seq" to seq).also { sql.save(PlannerMaterial(book.id, "shift", id, it.toString())) }
    }
    sql.save(Receipt(book.id, actor, key, fingerprint, "[]", reply.toString()))
    reply
}
