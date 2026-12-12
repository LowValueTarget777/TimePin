package org.timepin.app

import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

internal fun shiftLabel(shift: JSONObject, zone: ZoneId = ZoneId.systemDefault()): String {
    if (shift.getString("kind") == "rest") return "休息"
    val from = shift.getString("start")
    val to = shift.getString("end")
    val suffix = if (shift.getString("zone") == zone.id) "" else " " + shift.getString("zone")
    return from + " – " + (if (to < from) "次日 " else "") + to + suffix
}

internal fun cycleRoster(start: LocalDate, last: LocalDate, pattern: List<JSONObject>): Map<LocalDate, JSONObject> {
    require(pattern.isNotEmpty()) { "请先选择循环顺序" }
    val days = ChronoUnit.DAYS.between(start, last) + 1
    require(days in 1L..366L) { "排班范围应为 1 至 366 天" }
    return (0 until days.toInt()).associate { start.plusDays(it.toLong()) to pattern[it % pattern.size] }
}

internal fun rosterBatch(source: String, days: Map<LocalDate, JSONObject>): JSONObject {
    require(source.matches(Regex("[a-zA-Z0-9]{1,64}"))) { "班表编号请用 1 至 64 位字母或数字" }
    require(days.size in 1..366) { "请选择 1 至 366 天" }
    val rows = days.toSortedMap().map { (date, template) ->
        val event = obj("title" to template.getString("name"), "color" to template.getString("color"),
            "shift" to template.getJSONObject("shift").copyJson(), "shiftVersion" to 1,
            "reminderMinutes" to template.getJSONArray("reminderMinutes"),
            "span" to Span("date", date.toString(), date.plusDays(1).toString()).json())
        obj("event" to event, "externalId" to date.toString())
    }
    return obj("source" to "roster-$source", "rows" to JSONArray(rows))
}
