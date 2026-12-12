package org.timepin.app

import android.graphics.Color
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Each instance has its own mode, book selection and backdrop. No server requests. */
class FocusWidget : CalendarWidget()

internal val focusModes = linkedMapOf(
    "shift" to "今日班次", "hours" to "本月工时", "countdown" to "倒计时", "quick" to "快速添加"
)

internal data class FocusLine(
    val prefix: String,
    val title: String,
    val detail: String,
    val day: LocalDate,
    val calendar: String? = null,
    val color: Int? = null,
    val create: Boolean = false,
    val compact: String = title,
)

internal data class FocusContent(val subtitle: String, val empty: String, val lines: List<FocusLine>)

private fun Long.durationLabel(): String {
    val hours = this / 60
    val minutes = this % 60
    return when {
        minutes == 0L -> "${hours}小时"
        hours == 0L -> "${minutes}分"
        else -> "${hours}小时${minutes}分"
    }
}

internal fun Store.focusContent(books: List<Book>, mode: String, today: LocalDate, zone: ZoneId): FocusContent {
    val date = "${today.monthValue}月${today.dayOfMonth}日"
    if (books.isEmpty()) return FocusContent(date, "请选择日历", emptyList())
    val names = books.associate { it.id to it.name }
    return when (mode) {
        "quick" -> {
            val rows = books.filter { it.role != "reader" }.map {
                FocusLine("＋", it.name, "点按新建日程", today, it.id, Color.parseColor(it.color), create = true)
            }
            FocusContent(date, "请选择可写日历", rows)
        }
        "hours" -> {
            val start = today.withDayOfMonth(1)
            val totals = shiftTotals(books, start, start.plusMonths(1), today, zone)
            val days = totals.getInt("workDays")
            val rest = totals.getInt("restDays")
            val nights = totals.getInt("nightShifts")
            val total = totals.getLong("workMinutes").durationLabel()
            val overtime = totals.getLong("overtimeMinutes").durationLabel()
            val rows = if (days + rest == 0) emptyList() else listOf(
                FocusLine("排班", total, "工作 ${days} 天 · 休息 ${rest} 天", today),
                FocusLine("加班", overtime, "按每天 8 小时计算", today),
                FocusLine("夜班", "${nights} 次", "跨夜班按开始日期统计", today),
            )
            FocusContent("${today.monthValue} 月 · 计划工时", "本月暂无排班", rows)
        }
        "countdown" -> {
            // Keep only the nearest occurrence of each series. Do not expand
            // unrelated daily schedules when looking ahead for a yearly date.
            val nearest = mutableMapOf<Pair<String, String>, Slot>()
            visitAgenda(books, today, today.plusDays(366), zone, accept = { it.optBoolean("countdown") }) { slot ->
                val key = slot.cal to slot.id
                val prior = nearest[key]
                if (prior == null || slot.span.daysIn(zone).first < prior.span.daysIn(zone).first)
                    nearest[key] = slot
            }
            val rows = nearest.values.sortedWith(compareBy<Slot> { it.span.daysIn(zone).first }.then(byAddition))
                .take(20).map { slot ->
                    val day = maxOf(today, slot.span.daysIn(zone).first)
                    val days = ChronoUnit.DAYS.between(today, day)
                    val label = when (days) { 0L -> "今天"; 1L -> "明天"; else -> "${days}天" }
                    FocusLine(label, slot.title, "$day · ${names[slot.cal]}", day, slot.cal, slot.colorArgb)
                }
            FocusContent("未来 366 天", "请在日程中开启倒计时", rows)
        }
        else -> {
            val shifts = mutableListOf<Slot>()
            visitAgenda(books, today, today.plusDays(1), zone, accept = { it.has("shift") }) { shifts.add(it) }
            val rows = shifts.sortedWith(byAddition).take(20).map { slot ->
                val shift = requireNotNull(slot.shift)
                val rest = shift.getString("kind") == "rest"
                val start = shift.optString("start")
                val end = shift.optString("end")
                val badge = when { rest -> "休息"; end < start -> "夜班"; else -> "上班" }
                val range = shiftLabel(shift, zone)
                FocusLine(badge, slot.title, "$range · ${names[slot.cal]}", today, slot.cal, slot.colorArgb,
                    compact = if (rest) slot.title else "$start–$end  ${slot.title}")
            }
            FocusContent(date, "今天暂无排班", rows)
        }
    }
}
