package org.timepin.app

import java.net.URI
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal fun preservePlannerDetails(incoming: JSONObject, prior: JSONObject?): JSONObject {
    if (prior == null) return incoming
    val rule = incoming.optJSONObject("repeat")
    val oldRule = prior.optJSONObject("repeat")
    val inheritOrdinal = rule?.optString("frequency") == "monthly" && !rule.has("weekOrdinal") &&
        oldRule?.optString("frequency") == "monthly" && oldRule.has("weekOrdinal")
    val inheritDetails = !incoming.has("detailsVersion") && eventDetailKeys.none(incoming::has)
    val inheritShift = (prior.has("shift") || prior.has("shiftVersion")) && !incoming.has("shift") && !incoming.has("shiftVersion") &&
        Span.read(incoming.getJSONObject("span")).isShiftDay()
    if (!inheritOrdinal && !inheritDetails && !inheritShift) return incoming
    return incoming.copyJson().also { next ->
        if (inheritShift) next.put("shift", prior.optJSONObject("shift")).put("shiftVersion", prior.opt("shiftVersion"))
        if (inheritOrdinal) next.getJSONObject("repeat").put("weekOrdinal", oldRule!!.getInt("weekOrdinal"))
        if (inheritDetails) {
            next.put("detailsVersion", prior.opt("detailsVersion"))
            eventDetailKeys.forEach { key -> next.put(key, prior.opt(key)) }
        }
    }
}

internal fun checkPlannerFields(event: JSONObject) {
    val url = event.optString("url")
    if (url.isNotEmpty()) {
        val uri = runCatching { URI(url) }.getOrNull()
        require(uri?.scheme?.lowercase() in setOf("http", "https") && !uri?.host.isNullOrEmpty()) { "链接须为完整的 HTTP 或 HTTPS 网址" }
    }
    event.optJSONArray("reminderMinutes")?.let { times ->
        val entries = (0 until times.length()).map { times.getInt(it) }
        require(entries.size <= 8 && entries.all { it in 0..40320 } && entries.distinct().size == entries.size) { "最多 8 个不重复的提醒，每个为 0 到 40320 分钟" }
    }
    require(event.array("checklist").objects().all { it.getString("text").isNotBlank() }) { "清单项目需要文字" }
}

internal data class PlannerHit(val book: Book, val record: JSONObject, val cursor: Long)

/** The cursor reads one record at a time, including on Android releases without JSON1. */
internal fun Store.searchPlanner(
    books: List<Book>, query: String, participant: String, labelId: String, before: Long, limit: Int = 40
): List<PlannerHit> {
    if (books.isEmpty()) return emptyList()
    val byId = books.associateBy { it.id }
    val placeholders = books.joinToString(",") { "?" }
    val result = mutableListOf<PlannerHit>()
    openHelper.readableDatabase.query(
        "SELECT rowid,cal,json FROM events WHERE live=1 AND cal IN ($placeholders) AND rowid<? ORDER BY rowid DESC",
        (byId.keys.toList() + before.toString()).toTypedArray(),
    ).use { c ->
        while (result.size < limit && c.moveToNext()) {
            val record = JSONObject(c.getString(2))
            val event = record.getJSONObject("event")
            val matchesText = query.isEmpty() || listOf("title","notes","location","url").any {
                event.optString(it).contains(query, ignoreCase = true)
            }
            if (matchesText && (labelId.isEmpty() || event.optString("labelId") == labelId) &&
                (participant.isEmpty() || participant in event.array("participants").strings()))
                result.add(PlannerHit(byId.getValue(c.getString(1)), record, c.getLong(0)))
        }
    }
    return result
}

internal fun spanAt(event: JSONObject, day: LocalDate): JSONObject {
    val span = Span.read(event.getJSONObject("span")).on(day) ?: error("当天的当地时间不存在")
    return event.copyJson().apply {
        put("span", span.json())
        remove("repeat")
        remove("exceptions")
    }
}

internal fun Store.copyToDates(book: Book, record: JSONObject, dates: Collection<LocalDate>, key: String, account: Account?): JSONObject = atomic {
    require(dates.isNotEmpty() && dates.size <= 30 && dates.toSet().size == dates.size) { "请选择 1 到 30 个不同日期" }
    val owner=rows().book(book.id) ?: error("日历已删除")
    require(owner.origin==book.origin && owner.user==book.user && owner.role in setOf("manager","editor","contributor"))
    if(owner.origin.isNotEmpty()) require(account!=null && account.origin==owner.origin && account.user==owner.user)
    val actor="planner-copy:"+owner.user
    val fingerprint=hash(record.getString("id"),record.getLong("version").toString(),dates.sorted().joinToString(","))
    rows().receipt(book.id,actor,key)?.let {
        require(it.fingerprint==fingerprint) { "操作编号已用于其他请求" }
        return@atomic JSONObject(it.reply)
    }
    val current = rows().entry(book.id, record.getString("id"))?.takeIf { it.live } ?: error("事件已删除")
    val currentRecord=JSONObject(current.json)
    check(currentRecord.getLong("version") == record.getLong("version")) { "事件已变化，请重新打开" }
    val event = currentRecord.getJSONObject("event")
    require(!event.has("repeat")) { "请选择单次事件复制" }
    val added = JSONArray()
    for (date in dates.sorted()) {
        val id = hash(book.serverId,owner.user,key, date.toString()).take(40)
        val reply = requireOk(Commands(this).run(owner,
            obj("v" to 1, "op" to "event.create", "operationId" to id, "calendarId" to book.id,
                "eventId" to "copy-$id", "event" to spanAt(event, date)),owner.user,owner.role,false))
        added.put(reply.getJSONObject("record"))
    }
    if(owner.origin.isNotEmpty()) {
        val command=obj("op" to "event.copy","calendarId" to book.id,"operationId" to key,"eventId" to record.getString("id"),
            "baseVersion" to record.getLong("version"),"dates" to JSONArray(dates.sorted().map(LocalDate::toString)))
        val seq=rows().enqueue(Pending(book.id,command.toString()))
        for(created in added.objects()) rows().attach(PendingRef(seq,book.id,created.getString("id")))
    }
    obj("items" to added).also { rows().save(Receipt(book.id,actor,key,fingerprint,"[]",it.toString())) }
}

internal fun Store.schedulingConflicts(book: Book, record: JSONObject, available: List<Book>, member: String, date: LocalDate): List<Slot> {
    val event = record.getJSONObject("event")
    if (member !in event.array("participants").strings()) return emptyList()
    val zone = ZoneId.systemDefault()
    val from = date.minusDays(1)
    val start = agenda(listOf(book), from, date.plusDays(2), zone).filter { it.id == record.getString("id") }
        .firstOrNull { val days = it.span.daysIn(zone); date in days.first..days.second }?.span ?: return emptyList()
    fun instant(value: String, span: Span) = if (span.kind == "date") LocalDate.parse(value).atStartOfDay(zone).toInstant()
        else java.time.OffsetDateTime.parse(value).toInstant()
    val (low,high) = start.daysIn(zone)
    return agenda(available, low, minOf(high.plusDays(1), low.plusDays(366)), zone, member).filter {
        !(it.cal == book.id && it.id == record.getString("id")) &&
            instant(start.start, start) < instant(it.span.end, it.span) && instant(it.span.start, it.span) < instant(start.end, start)
    }
}
