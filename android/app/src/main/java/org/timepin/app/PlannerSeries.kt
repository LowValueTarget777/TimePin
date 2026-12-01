package org.timepin.app

import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

internal fun occurrenceDraft(series:JSONObject, date:LocalDate):JSONObject {
    val moved=series.array("exceptions").objects().find { it.getString("on")==date.toString() }
    require(moved?.optBoolean("cancel")!=true) { "此次日程已取消" }
    val span=moved?.optJSONObject("move") ?: Span.read(series.getJSONObject("span")).on(date)?.json()
    return series.copyJson().apply { remove("exceptions"); put("span",requireNotNull(span)) }
}

internal fun PlannerScreen.singleOccurrence(b:Book,record:JSONObject,date:LocalDate) = with(app) {
    val event=record.getJSONObject("event")
    val occurrence=Span.read(occurrenceDraft(event,date).getJSONObject("span"))
    val box=padded()
    val start=field("开始",occurrence.start); val end=field("结束",occurrence.end)
    box.addView(text(if(occurrence.kind=="date") "全天日期，结束为次日" else "时区 ${occurrence.zone} · 时间含 UTC 偏移",14,muted))
    box.addView(start); box.addView(end)
    fun change(move:Span?,done:()->Unit) {
        val exceptions=event.array("exceptions").objects().filter { it.getString("on")!=date.toString() }
        val exception=if(move==null)obj("on" to date.toString(),"cancel" to true) else obj("on" to date.toString(),"move" to move.json())
        val next=event.copyJson().put("exceptions",JSONArray(exceptions+exception))
        execute(b,obj("op" to "event.replace","v" to 1,"calendarId" to b.id,"operationId" to uid(),
            "eventId" to record.getString("id"),"baseVersion" to record.getLong("version"),"event" to next)) {
            autoSync(); reload(); done()
        }
    }
    val modal=form("仅修改 $date",box,"保存改期") { dlg ->
        val moved=Span.read(Span(occurrence.kind,start.text.toString().trim(),end.text.toString().trim(),occurrence.zone).json())
        change(moved) { dlg.dismiss() }
    }
    box.addView(button("取消这次日程") {
        calendarDialog().setTitle("取消 $date 这次日程？").setNegativeButton("保留",null)
            .setPositiveButton("取消此次") { _,_ -> change(null) { modal.dismiss() } }.show()
    })
}

internal fun PlannerScreen.split(book:Book,record:JSONObject,on:String,event:JSONObject?,done:()->Unit) {
    call(book,"event.split",obj("eventId" to record.getString("id"),"baseVersion" to record.getLong("version"),
        "on" to on,"event" to event,"cancel" to true.takeIf { event==null }),true) {
        Widgets.refresh(app,setOf(book.id))
        done()
    }
}

internal fun Store.splitSeries(book:Book, args:JSONObject, account:Account?):JSONObject = atomic {
    val rows=rows()
    val b=rows.book(book.id) ?: error("日历不存在")
    check(b.user==book.user && b.origin==book.origin && b.role !in setOf("none","reader"))
    if (b.origin.isNotEmpty()) check(account!=null && b.origin==account.origin && b.user==account.user)
    val op=args.getString("operationId")
    val id=args.getString("eventId")
    val input=rows.entry(b.id,id) ?: error("事件已删除")
    val record=JSONObject(input.json)
    require(b.role!="contributor" || record.getString("creatorId")==b.user) { "只能编辑本人创建的事件" }
    val actor="planner-split:"+b.user
    val fingerprint=hash(canonical(args))
    rows.receipt(b.id,actor,op)?.let {
        require(it.fingerprint==fingerprint) { "操作编号已复用" }
        return@atomic JSONObject(it.reply)
    }
    require(input.live) { "事件已删除" }
    val base=args.getLong("baseVersion")
    check(base==record.getLong("version")) { "日程已变化，请刷新" }
    val original=record.getJSONObject("event")
    val span=Span.read(original.getJSONObject("span"))
    val on=LocalDate.parse(args.getString("on"))
    val rule=Series(span.first,original.getJSONObject("repeat"))
    require(on>=span.first && rule.slot(rule.index(on))==on && rule.valid(on) && span.on(on)!=null) { "不是重复日程的原发生日" }
    val exceptions=original.array("exceptions").objects()
    require(exceptions.none { it.getString("on")==on.toString() && it.optBoolean("cancel") }) { "此次日程已取消" }
    val cancel=args.optBoolean("cancel")
    require(cancel xor args.has("event"))
    val newId=args.optString("followingId").ifBlank { "following-"+hash(b.serverId,b.user,op).take(40) }
    val next=args.optJSONObject("event")?.let { normalize(preservePlannerDetails(it,original)) }?.also { e ->
        val existing=e.array("exceptions").objects()
        val future=exceptions.filter { it.getString("on")>on.toString() }
        val combined=future.associateBy { it.getString("on") }.toMutableMap()
        for(ex in existing) combined[ex.getString("on")]=ex
        e.put("exceptions",JSONArray(combined.values))
    }
    fun write(command:String,target:String,event:JSONObject?):JSONObject {
        val cmd=obj("v" to 1,"op" to command,"calendarId" to b.id,"operationId" to hash(op,command,target),"eventId" to target,
            "baseVersion" to base.takeIf { command!="event.create" }, "event" to event)
        return requireOk(Commands(this).run(b,cmd,b.user,b.role,false)).getJSONObject("record")
    }
    val prior:JSONObject
    var following:JSONObject?=null
    if(on==span.first) {
        prior=write(if(cancel)"event.delete" else "event.replace",id,next)
    } else {
        val prefix=original.copyJson()
        prefix.getJSONObject("repeat").put("until",on.minusDays(1).toString())
        prefix.put("exceptions",JSONArray(exceptions.filter { it.getString("on")<on.toString() }))
        prior=write("event.replace",id,prefix)
        if(next!=null) following=write("event.create",newId,next)
    }
    val reply=obj("record" to prior,"following" to following)
    rows.save(Receipt(b.id,actor,op,fingerprint,"[]",reply.toString()))
    if(b.origin.isNotEmpty()) {
        val command=args.copyJson().put("op","event.split").put("calendarId",b.id)
        if(following!=null) command.put("followingId",newId)
        val seq=rows.enqueue(Pending(b.id,command.toString()))
        rows.attach(PendingRef(seq,b.id,id))
        if(following!=null) rows.attach(PendingRef(seq,b.id,newId))
    }
    reply
}
