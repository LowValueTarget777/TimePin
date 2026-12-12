package org.timepin.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

private const val RETENTION = 30L * 86400
private fun nowSeconds() = System.currentTimeMillis() / 1000

/** Always called inside the same Room transaction as the event write. */
internal fun Store.recordHistory(book: Book, prior: Entry?, actor: String, deleting: Boolean) {
    if (book.origin.isNotEmpty() || prior == null) return
    if (prior.live) {
        rows().archive(EventSnapshot(book.id, prior.id, actor, prior.json, nowSeconds(), deleting))
    } else if (!deleting) {
        rows().untrash(book.id, prior.id)
    }
}

/** Expiry is also enforced by every list and restore query, even before housekeeping. */
internal fun Store.pruneRecovery(now: Long) = with(rows()) {
    val cutoff = now - RETENTION
    expireHistory(cutoff)
    for (id in expiredBooks(cutoff)) {
        check(book(id) == null)
        clearEvents(id)
        clearHistory(id)
        clearMaterials(id)
        clearBatches(id)
        clearObservations(id)
        // Keep the deletion marker so automatic system import cannot recreate this book.
        removeArchivedReceipts(id)
        removeArchive(id)
    }
}

private fun <T> page(rows: List<T>, item: (T) -> JSONObject) =
    obj("items" to JSONArray(rows.take(20).map(item)), "more" to (rows.size > 20))

internal fun Store.localEventRecovery(book: Book, op: String, args: JSONObject) = atomic {
    val sql = rows()
    val current = sql.book(book.id)
    require(current != null && current.origin.isEmpty() && current.user == book.user &&
        current.role in setOf("manager", "editor", "contributor")) { "日历归属或权限已变化" }
    val cutoff = nowSeconds() - RETENTION
    val id = args.optString("eventId")
    val before = args.optLong("before", Long.MAX_VALUE)
    if (op == "event.trash" || op == "event.history") {
        val snapshots = if (op == "event.history") {
            val record = sql.entry(book.id, id) ?: error("日程已移除")
            require(current.role != "contributor" || JSONObject(record.json).getString("creatorId") == current.user)
            sql.history(book.id, id, before, cutoff)
        } else sql.deletedEvents(book.id, before, cutoff)
        return@atomic page(snapshots) {
            val record = JSONObject(it.json)
            require(current.role != "contributor" || record.getString("creatorId") == current.user) { "无权查看此版本" }
            val live = sql.entry(book.id, it.id) ?: error("日程已移除")
            obj("seq" to it.seq, "actor" to it.actor, "at" to it.at, "record" to record,
                "baseVersion" to JSONObject(live.json).getLong("version"))
        }.put("nextBefore", snapshots.getOrNull(minOf(snapshots.size, 20) - 1)?.seq ?: 0)
    }
    require(op == "event.restore")
    val actor = "restore:" + book.user
    val key = args.getString("operationId")
    val fingerprint = hash(op, canonical(args))
    val prior = sql.entry(book.id, id) ?: error("日程已移除")
    val active = JSONObject(prior.json)
    require(current.role != "contributor" || active.getString("creatorId") == current.user) { "无权恢复此日程" }
    sql.receipt(book.id, actor, key)?.let {
        require(it.fingerprint == fingerprint) { "操作编号已用于其他请求" }
        return@atomic JSONObject(it.reply)
    }
    val version = active.getLong("version")
    require(version == args.getLong("baseVersion")) { "日程已变化，请重新查看" }
    val snapshot = sql.snapshot(book.id, id, args.getLong("revision"), cutoff) ?: error("版本已过期或不存在")
    val old = JSONObject(snapshot.json)
    require(old.getString("creatorId") == active.getString("creatorId"))
    recordHistory(current, prior, book.user, false)
    active.put("event", old.getJSONObject("event")).put("version", version + 1).put("deleted", false)
    // A restore is a manual edit. Keep the source watermark so reimport requires confirmation.
    saveRecord(book.id, active, prior.source.coerceAtLeast(0))
    val result = obj("ok" to true, "record" to active)
    sql.save(Receipt(book.id, actor, key, fingerprint, "[]", result.toString()))
    result
}

internal fun Store.localCalendarRecovery(op: String, args: JSONObject) = atomic {
    val sql = rows()
    val cutoff = nowSeconds() - RETENTION
    if (op == "calendar.trash") {
        return@atomic page(sql.deletedBooks(cutoff, args.optInt("offset"))) {
            obj("id" to it.id, "name" to it.name, "color" to it.color, "deletedAt" to it.deletedAt,
                "revision" to it.revision, "events" to it.events)
        }
    }
    require(op == "calendar.restore")
    val id = args.getString("target")
    val key = args.getString("operationId")
    val actor = "restore:local"
    val fingerprint = hash(op, canonical(args))
    sql.receipt(id, actor, key)?.let {
        require(it.fingerprint == fingerprint) { "操作编号已用于其他请求" }
        return@atomic JSONObject(it.reply)
    }
    val archived = sql.archived(id)
    require(archived != null && archived.deletedAt > cutoff && archived.revision == args.getString("revision") &&
        sql.book(id) == null) { "日历已变化或超出恢复期限" }
    sql.save(Book(id, archived.name, archived.color, archived.visible, user = archived.user))
    sql.removeArchive(id)
    val result = obj("ok" to true, "id" to id)
    sql.save(Receipt(id, actor, key, fingerprint, "[]", result.toString()))
    result
}

internal fun calendarRecovery(c: Context, db: Store, op: String, args: JSONObject): JSONObject {
    val account = Account.read(c)
    val restoring = op == "calendar.restore"
    val result = if (args.getString("scope") == "local") {
        db.localCalendarRecovery(op, args).also {
            if (restoring) {
                Widgets.refresh(c, setOf(args.getString("target")))
                if (account != null) Sync.retryWhenOnline(c)
            }
        }
    } else {
        requireNotNull(account) { "请先登录实例" }
        val command = args.copyJson().put("op", op).apply { remove("scope") }
        account.api("manage", command).also {
            if (restoring) Sync(c, db, account).all()
        }
    }
    check(Account.read(c) == account) { "账号已切换，请重新打开" }
    if (restoring) Reminders.reschedule(c)
    return result
}
