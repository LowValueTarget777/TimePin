package org.timepin.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Standalone calendars keep unscheduled notes and their label palette in Room.
 * On first connection, deterministic IDs and operation receipts survive a lost response. */
internal fun publishPlannerMaterials(context: Context, db: Store, account: Account, book: Book) {
    for (kind in listOf("label","memo")) {
        for (row in db.rows().plannerMaterials(book.id, kind)) {
            check(Account.read(context) == account)
            val doc = JSONObject(row.json)
            val command = obj("op" to "$kind.save", "calendarId" to book.serverId, "id" to row.id,
                "baseVersion" to 0, "operationId" to hash("material",book.serverId,kind,row.id,row.json))
            for (key in if (kind == "label") listOf("name","color") else listOf("title","notes"))
                command.put(key, doc.opt(key))
            account.api("workspace",command)
            db.rows().removeMaterial(book.id,kind,row.id)
        }
    }
}

internal fun plannerRequest(app: Context, book: Book, account: Account?, op: String, args: JSONObject, db: Store = Store.get(app)): JSONObject {
    val current = db.rows().book(book.id) ?: error("日历已删除")
    require(current.origin == book.origin && current.user == book.user && current.role != "none") { "日历权限已变化" }
    if (current.origin.isNotEmpty()) check(account != null && Account.read(app) == account && current.origin == account.origin &&
        current.user == account.user) { "账号已切换，请重新打开" }
    if (op=="event.split") return db.splitSeries(current,args,account)
    if (op == "event.search") {
        val hits=db.searchPlanner(listOf(current),args.optString("text"),args.optString("participantId"),args.optString("labelId"),
            args.optLong("before",Long.MAX_VALUE),51)
        return obj("items" to JSONArray(hits.take(50).map { it.record }),"more" to (hits.size>50),"nextBefore" to hits.take(50).lastOrNull()?.cursor)
    }
    if (op == "event.copy") {
        val reference=obj("id" to args.getString("eventId"), "version" to args.getLong("baseVersion"))
        return db.copyToDates(current,reference,args.getJSONArray("dates").strings().map(java.time.LocalDate::parse),args.getString("operationId"),account)
    }
    if (current.origin.isNotEmpty()) {
        check(account != null && Account.read(app) == account && current.origin == account.origin &&
            current.user == account.user) { "账号已切换，请重新打开" }
        check(current.publication.isEmpty()) { "请等待本机日历首次同步完成" }
        return account.api("workspace", args.copyJson().put("op",op).put("calendarId",current.serverId))
    }
    return db.atomic {
        val kind = op.substringBefore('.')
        require(kind in setOf("label","memo")) { "成员协作需要先连接日历服务器" }
        val now = db.rows().book(book.id)
        require(now!=null && now.origin.isEmpty() && now.user==current.user && now.role!="none") { "日历归属已变化" }
        val records = db.rows().plannerMaterials(book.id,kind).map { JSONObject(it.json) }
        val id = args.optString("id").ifEmpty { uid() }
        val old = records.find { it.getString("id") == id }
        when (op.substringAfter('.')) {
            "list" -> obj("items" to JSONArray(records))
            else -> {
                val actor="planner-material:"+book.user
                val operationId=args.getString("operationId")
                val fingerprint=hash(op,canonical(args))
                db.rows().receipt(book.id,actor,operationId)?.let {
                    require(it.fingerprint==fingerprint) { "操作编号已用于其他请求" }
                    return@atomic JSONObject(it.reply)
                }
                check(current.role != "reader" && (old?.optLong("version") ?: 0L) == args.getLong("baseVersion")) { "项目已变化，请刷新" }
                when (op) {
                    "memo.schedule" -> {
                        check(old != null)
                        val event = obj("title" to old.getString("title"),"notes" to old.optString("notes").ifBlank { null },
                            "span" to args.getJSONObject("span"))
                        val result = requireOk(Commands(db).run(book,obj("op" to "event.create","v" to 1,
                            "calendarId" to book.id,"operationId" to args.getString("operationId"),"eventId" to uid(),"event" to event)))
                        db.rows().removeMaterial(book.id,kind,id)
                        result
                    }
                    "memo.delete","label.delete" -> {
                        check(old != null)
                        if (kind=="label") check(db.searchPlanner(listOf(book),"","",id,Long.MAX_VALUE,1).isEmpty()) { "请先移除日程上的这个标签" }
                        db.rows().removeMaterial(book.id,kind,id)
                        obj()
                    }
                    "memo.save","label.save" -> {
                        val next = obj("id" to id,"version" to (args.getLong("baseVersion") + 1),"creatorId" to book.user)
                        if (kind == "label") {
                            val name = args.getString("name")
                            require(name.isNotBlank() && name.codePointCount(0,name.length) <= 80 && colorPattern.matches(args.getString("color")))
                            next.put("name",name).put("color",args.getString("color").uppercase())
                        } else {
                            val title = args.getString("title")
                            val notes = args.optString("notes")
                            require(title.isNotBlank() && title.codePointCount(0,title.length) <= 512 && notes.codePointCount(0,notes.length) <= 8192)
                            next.put("title",title).put("notes",notes)
                        }
                        db.rows().save(PlannerMaterial(book.id,kind,id,next.toString()))
                        next
                    }
                    else -> error("未知操作")
                }.also { db.rows().save(Receipt(book.id,actor,operationId,fingerprint,"[]",it.toString())) }
            }
        }
    }
}
