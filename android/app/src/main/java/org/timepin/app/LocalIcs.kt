package org.timepin.app

import java.time.Duration
import android.util.Base64
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Offline iCalendar subset. Never fetch linked resources or execute alarms. */
internal object LocalIcs {
    const val maxBytes = 1024 * 1024
    private val date = DateTimeFormatter.BASIC_ISO_DATE
    private val clock = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val weekdays = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    private data class Line(val name: String, val value: String, val params: Map<String,String>)
    private fun List<Line>.one(name: String): Line? {
        val values = filter { it.name == name }
        require(values.size <= 1) { "每条日程只支持一个 $name" }
        return values.firstOrNull()
    }
    private fun List<Line>.need(name: String) = requireNotNull(one(name)) { "缺少 $name" }

    private fun parse(raw: String): List<List<Line>> {
        require(raw.toByteArray().size in 1..maxBytes) { "ICS 文件应为 1 字节至 1 MiB" }
        val lines = raw.removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n')
            .replace(Regex("\n[ \\t]"), "").lineSequence()
        val events = mutableListOf<List<Line>>()
        var active = mutableListOf<Line>()
        val path = mutableListOf<String>()
        var finished = false
        for (text in lines) {
            if (text.isBlank()) continue
            val split = text.indexOf(':')
            require(!finished && split > 0) { "ICS 内容格式错误" }
            val header = text.substring(0, split).split(';')
            val name = header.first().uppercase()
            val value = text.substring(split + 1)
            when (name) {
                "BEGIN" -> {
                    val group = value.uppercase()
                    require(path.size < 12 && (path.isNotEmpty() || group == "VCALENDAR")) { "缺少 VCALENDAR" }
                    if (group == "VEVENT") {
                        require(path.size == 1)
                        active = mutableListOf()
                    }
                    path.add(group)
                }
                "END" -> {
                    require(path.isNotEmpty() && path.removeAt(path.lastIndex) == value.uppercase()) { "ICS 区段未闭合" }
                    if (value.equals("VEVENT", true)) events.add(active)
                    finished = path.isEmpty()
                }
                else -> {
                    require(path.isNotEmpty()) { "缺少 VCALENDAR" }
                    if (path.last() != "VEVENT") continue
                    require(name !in setOf("RDATE", "EXRULE")) { "暂不支持 $name，已取消导入" }
                    val params = header.drop(1).associate { it.substringBefore('=').uppercase() to it.substringAfter('=').trim('"') }
                    require("RANGE" !in params) { "暂不支持修改本次及之后的系列规则" }
                    active.add(Line(name, value, params))
                }
            }
        }
        require(finished && events.isNotEmpty()) { "未找到完整的日历日程" }
        return events
    }

    private fun unescape(value: String): String = buildString {
        var slash = false
        for (c in value) {
            if (slash) { append(if (c == 'n' || c == 'N') '\n' else c); slash = false }
            else if (c == '\\') slash = true else append(c)
        }
        if (slash) append('\\')
    }

    private fun Line.allDay() = params["VALUE"] == "DATE" || value.length == 8
    private fun Line.instant(fallback: ZoneId): ZonedDateTime {
        val zone = if (value.endsWith("Z")) ZoneId.of("UTC") else params["TZID"]?.let(ZoneId::of) ?: fallback
        val local = LocalDateTime.parse(value.removeSuffix("Z"), clock)
        require(zone.rules.getValidOffsets(local).isNotEmpty()) { "当地不存在这个时刻 · $local" }
        return local.atZone(zone)
    }

    private fun span(lines: List<Line>, fallback: ZoneId): Span {
        val start = lines.need("DTSTART")
        val end = lines.one("DTEND")
        val duration = lines.one("DURATION")?.value?.let(Duration::parse)
        require(end == null || duration == null) { "DTEND 和 DURATION 不能同时设置" }
        require(end == null || start.allDay() == end.allDay()) { "开始和结束的时刻类型须一致" }
        if (start.allDay()) {
            val first = LocalDate.parse(start.value, date)
            require(duration == null || duration == Duration.ofDays(duration.toDays())) { "全天时长需要整天" }
            val last = end?.let { LocalDate.parse(it.value, date) } ?: first.plusDays(duration?.toDays() ?: 1L)
            return Span("date", first.toString(), last.toString())
        }
        val first = start.instant(fallback)
        val last = end?.instant(first.zone)?.withZoneSameInstant(first.zone)
            ?: first.plus(requireNotNull(duration) { "定时事件须提供结束时刻或持续时间" })
        return Span("timed", stamp(first), stamp(last), first.zone.id)
    }

    private fun rule(base: Span, value: String): JSONObject {
        val parts = value.uppercase().split(';')
        val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=') }
        require(fields.size == parts.size && fields.keys.all { it in setOf("FREQ", "INTERVAL", "UNTIL", "BYDAY", "COUNT", "WKST") }) {
            "暂不支持此重复规则 · $value"
        }
        val freq = fields["FREQ"]?.lowercase()
        require(freq in listOf("daily", "weekly", "monthly", "yearly")) { "不支持此重复频率" }
        val step = fields["INTERVAL"]?.toInt() ?: 1
        require(step in 1..999)
        val out = obj("frequency" to freq, "interval" to step)
        fields["BYDAY"]?.let { by ->
            val day = weekdays[base.first.dayOfWeek.value - 1]
            if (freq == "monthly") {
                require(by.endsWith(day) && by.dropLast(2) in listOf("1","2","3","4","5","-1")) { "只支持每月第几个星期几" }
                out.put("weekOrdinal", by.dropLast(2).toInt())
            } else require(freq == "weekly" && by == day) { "只支持每周同一个星期几" }
        }
        fields["UNTIL"]?.let { text ->
            val day = if (text.length == 8) LocalDate.parse(text, date) else {
                require(base.kind == "timed") { "全天重复日程需要日期形式的截止日" }
                val z = ZoneId.of(base.zone)
                val limit = Line("UNTIL", text, emptyMap()).instant(z).withZoneSameInstant(z)
                if (limit.toLocalTime() < OffsetDateTime.parse(base.start).toLocalTime()) limit.toLocalDate().minusDays(1)
                else limit.toLocalDate()
            }
            require(day >= base.first) { "重复截止日期早于首次日程" }
            out.put("until", day.toString())
        }
        fields["COUNT"]?.let {
            val count = it.toInt()
            require("UNTIL" !in fields && count in 1..10000) { "COUNT 须为 1 至 10000 且不能同时设置 UNTIL" }
            val series = Series(base.first, out)
            var seen = 0
            var i = 0L
            while (seen < count) {
                val day = series.slot(i++)
                require(i <= 150000 && day.year <= 9999) { "重复次数超出可表达范围" }
                if (series.valid(day) && base.on(day) != null && ++seen == count) out.put("until", day.toString())
            }
        }
        return out
    }

    fun preview(raw: String, timeZone: String): JSONObject {
        val fallback = ZoneId.of(timeZone)
        val groups = parse(raw).groupBy { unescape(it.need("UID").value).also { uid -> require(uid.isNotBlank()) { "UID 不能为空" } } }
        require(groups.size <= 5000) { "一次最多导入 5000 条事件" }
        val rows = groups.map { (uid, entries) ->
            val lines = entries.singleOrNull { it.one("RECURRENCE-ID") == null } ?: error("UID 重复或缺少系列主日程")
            require(lines.one("STATUS")?.value != "CANCELLED") { "无法将已取消的主日程导入为普通事件" }
            val base = span(lines, fallback)
            val event = obj("title" to unescape(lines.one("SUMMARY")?.value.orEmpty()).ifEmpty { "未命名日程" }, "span" to base.json())
            for ((key, code) in listOf("location" to "LOCATION", "notes" to "DESCRIPTION", "url" to "URL")) {
                lines.one(code)?.let { event.put(key, unescape(it.value)) }
            }
            (lines.one("X-TIMEPIN-COLOR") ?: lines.one("COLOR"))?.value?.takeIf(colorPattern::matches)?.let { event.put("color", it) }
            lines.one("X-TIMEPIN-DETAILS")?.let {
                val extra = JSONObject(String(Base64.decode(it.value, Base64.DEFAULT), Charsets.UTF_8))
                for (key in extensionKeys) if (extra.has(key)) event.put(key, extra.get(key))
            }
            lines.one("RRULE")?.let { event.put("repeat", rule(base, it.value)) }
            val zone = if (base.kind == "date") fallback else ZoneId.of(base.zone)
            fun on(line: Line): String {
                require(line.allDay() == (base.kind == "date")) { "例外与原日程日期类型不同" }
                if (line.allDay()) return LocalDate.parse(line.value, date).toString()
                val instant = line.instant(zone).withZoneSameInstant(zone)
                require(instant.toLocalTime() == OffsetDateTime.parse(base.start).toLocalTime()) { "例外时刻与原系列不匹配" }
                return instant.toLocalDate().toString()
            }
            val exceptions = JSONArray()
            for (ex in lines.filter { it.name == "EXDATE" }) for (day in ex.value.split(',')) {
                exceptions.put(obj("on" to on(ex.copy(value = day)), "cancel" to true))
            }
            for (ex in entries) {
                val ref = ex.one("RECURRENCE-ID") ?: continue
                require(ex.none { it.name == "RRULE" || it.name == "EXDATE" }) { "不支持嵌套的例外规则" }
                val row = obj("on" to on(ref))
                if (ex.one("STATUS")?.value == "CANCELLED") row.put("cancel", true)
                else {
                    require(ex.one("SUMMARY")?.value?.let(::unescape) in listOf(null, event.getString("title"))) { "单次例外只支持改期或取消" }
                    row.put("move", span(ex, zone).json())
                }
                exceptions.put(row)
            }
            if (exceptions.length() > 0) event.put("exceptions", exceptions)
            obj("externalId" to "uid-" + hash(uid).take(32), "event" to normalize(event))
        }
        return obj("batch" to obj("source" to "ics", "rows" to JSONArray(rows)))
    }

    private val extensionKeys = listOf("shift", "shiftVersion", "detailsVersion", "reminderMinutes", "checklist", "countdown", "pinned")
    private fun escape(text: String) = text.replace("\\","\\\\").replace("\r\n","\n").replace('\r','\n')
        .replace("\n","\\n").replace(",", "\\,").replace(";", "\\;")

    fun export(records: List<Entry>): JSONObject {
        require(records.size <= 5000) { "整本导出最多 5000 条" }
        val out = StringBuilder()
        var bytes = 0
        fun line(value: String) {
            require(value.none { it == '\u0000' || it == '\n' || it == '\r' }) { "字段含不支持的换行" }
            var size = 0
            var index = 0
            while (index < value.length) {
                val cp = value.codePointAt(index)
                val width = when { cp < 128 -> 1; cp < 2048 -> 2; cp <= 65535 -> 3; else -> 4 }
                if (size + width > 75) { out.append("\r\n "); bytes += 3; size = 1 }
                out.appendCodePoint(cp)
                size += width
                bytes += width
                index += Character.charCount(cp)
            }
            out.append("\r\n")
            bytes += 2
            require(bytes <= 16 * maxBytes) { "导出超过 16 MiB" }
        }
        fun at(key: String, span: Span, value: String) {
            if (span.kind == "date") line("$key;VALUE=DATE:" + value.replace("-", ""))
            else {
                val parsed = OffsetDateTime.parse(value)
                val utc = span.zone == "UTC"
                line(key + (if (utc) ":" else ";TZID=${span.zone}:") + clock.format(parsed) + if (utc) "Z" else "")
            }
        }
        line("BEGIN:VCALENDAR")
        line("VERSION:2.0")
        line("PRODID:-//TimePin//Calendar 1//EN")
        line("CALSCALE:GREGORIAN")
        for (record in records) {
            val event = JSONObject(record.json).getJSONObject("event")
            val base = Span.read(event.getJSONObject("span"))
            val start = if (base.kind == "date") base.first.atStartOfDay(ZoneOffset.UTC)
                else OffsetDateTime.parse(base.start).atZoneSameInstant(ZoneId.of(base.zone))
            fun header(span: Span) {
                line("BEGIN:VEVENT")
                line("UID:" + escape(record.id) + "@timepin")
                line("DTSTAMP:" + clock.format(start.withZoneSameInstant(ZoneOffset.UTC)) + "Z")
                at("DTSTART", span, span.start)
                at("DTEND", span, span.end)
                line("SUMMARY:" + escape(event.getString("title")))
                for ((key, code) in listOf("notes" to "DESCRIPTION", "location" to "LOCATION")) {
                    if (event.has(key)) line(code + ":" + escape(event.getString(key)))
                }
                if (event.has("url")) line("URL:" + event.getString("url"))
                if (event.has("color")) line("X-TIMEPIN-COLOR:" + event.getString("color"))
            }
            header(base)
            event.optJSONObject("repeat")?.let { repeat ->
                val values = mutableListOf("FREQ=" + repeat.getString("frequency").uppercase(), "INTERVAL=" + repeat.getInt("interval"))
                val ordinal = repeat.optInt("weekOrdinal")
                if (ordinal != 0) values.add("BYDAY=" + ordinal + weekdays[base.first.dayOfWeek.value - 1])
                if (repeat.has("until")) {
                    val day = LocalDate.parse(repeat.getString("until"))
                    values.add("UNTIL=" + if (base.kind == "date") date.format(day) else clock.format(
                        day.plusDays(1).atStartOfDay(start.zone).minusSeconds(1).withZoneSameInstant(ZoneOffset.UTC)) + "Z")
                }
                line("RRULE:" + values.joinToString(";"))
            }
            val extra = obj()
            for (key in extensionKeys) if (event.has(key)) extra.put(key, event.get(key))
            if (extra.length() > 0) line("X-TIMEPIN-DETAILS:" + Base64.encodeToString(extra.toString().toByteArray(), Base64.NO_WRAP))
            val exceptions = event.array("exceptions").objects()
            fun original(ex: JSONObject) = requireNotNull(base.on(LocalDate.parse(ex.getString("on"))))
            for (ex in exceptions.filter { it.optBoolean("cancel") }) {
                val initial = original(ex)
                at("EXDATE", initial, initial.start)
            }
            line("END:VEVENT")
            for (ex in exceptions.filter { it.has("move") }) {
                val initial = original(ex)
                header(Span.read(ex.getJSONObject("move")))
                at("RECURRENCE-ID", initial, initial.start)
                line("END:VEVENT")
            }
        }
        line("END:VCALENDAR")
        return obj("content" to out.toString(), "count" to records.size)
    }
}
