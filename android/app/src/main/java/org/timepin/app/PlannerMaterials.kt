package org.timepin.app

import android.app.Dialog
import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

internal fun PlannerScreen.materials(book:Book,kind:String) = with(app) {
    val memo=kind=="memo"
    val title=if(memo)"未定日期的备忘" else "日历标签"
    detailSheet("${book.name} · $title") { box,dlg ->
        val list=column()
        fun reloadList() {
            list.removeAllViews()
            fun page(before:Long=0) {
                call(book,"$kind.list",obj("before" to before.takeIf { it>0 })) { body ->
                    if (!dlg.isShowing) return@call
                    val items=body.array("items").objects()
                    if(items.isEmpty() && before==0L) list.addView(text("暂无"+if(memo)"备忘" else "标签",14,muted))
                    for(row in items) {
                        val name=row.getString(if(memo)"title" else "name")
                        val color=if(memo)green else android.graphics.Color.parseColor(row.getString("color"))
                        list.addView(settingRow(name,if(memo)R.drawable.ic_list else R.drawable.ic_sliders,color) {
                            editMaterial(book,kind,row,::reloadList)
                        })
                    }
                    if(body.optBoolean("more")) {
                        val more=button("查看更多") {}
                        more.setOnClickListener { list.removeView(more); page(body.getLong("nextBefore")) }
                        list.addView(more)
                    }
                }
            }
            page()
        }
        if(book.role in setOf("manager","editor") || memo && book.role=="contributor") box.addView(button(if(memo)"新建备忘" else "新建标签") {
            editMaterial(book,kind,null,::reloadList)
        })
        box.addView(list)
        reloadList()
    }
}

private fun PlannerScreen.editMaterial(b:Book,kind:String,old:JSONObject?,refresh:()->Unit) = with(app) {
    val memo=kind=="memo"
    val nameKey=if(memo)"title" else "name"
    val secondKey=if(memo)"notes" else "color"
    val name=old?.optString(nameKey).orEmpty()
    val allowed=b.role in listOf("editor","manager") || memo && b.role=="contributor" && (old==null || b.user==old.optString("creatorId"))
    if (!allowed) {
        calendarDialog().setTitle(name).setMessage(old?.optString(secondKey)).setPositiveButton("关闭",null).show()
        return@with
    }
    val box=padded()
    val title=field(if(memo)"备忘标题" else "标签名称",name)
    val extra=field(if(memo)"备忘内容" else "标签颜色 #RRGGBB",old?.optString(secondKey) ?: if(memo)"" else b.color)
    box.addView(title); box.addView(extra)
    val id=old?.getString("id") ?: uid()
    val version=old?.optLong("version") ?: 0
    val modal=form(if(memo)"备忘" else "日历标签",box,"保存") { dlg ->
        val value=title.text.toString().trim()
        require(value.isNotBlank()) { "请填写名称" }
        val second=extra.text.toString().trim()
        if(!memo) require(colorPattern.matches(second)) { "请输入六位颜色值" }
        call(b,"$kind.save",obj("id" to id,"baseVersion" to version,nameKey to value,secondKey to second),true) {
            dlg.dismiss(); refresh()
        }
    }
    if(old!=null) {
        if(memo) box.addView(button("定为日程") {
            calendarDateDialog(app,{ _,y,m,n ->
                val d=LocalDate.of(y,m+1,n)
                call(b,"memo.schedule",obj("id" to id,"baseVersion" to version,
                    "span" to Span("date",d.toString(),d.plusDays(1).toString()).json()),true) {
                    Widgets.refresh(app,setOf(b.id)); modal.dismiss(); refresh(); message("已安排在 $d")
                }
            },day.year,day.monthValue-1,day.dayOfMonth).show()
        })
        box.addView(button("删除") {
            calendarDialog().setTitle("删除「$name」？").setNegativeButton("保留",null)
                .setPositiveButton("删除") { _,_ ->
                    call(b,"$kind.delete",obj("id" to id,"baseVersion" to version),true) { modal.dismiss(); refresh() }
                }.show()
        })
    }
}

internal fun PlannerScreen.feed() = with(app) {
    val account=Account.read(app)
    val scope=books.filter { account!=null && it.origin==account.origin && it.user==account.user && it.role!="none" }
    if(scope.isEmpty()) { message("请先连接共享日历"); return@with }
    detailSheet("最近动态") { box,dlg ->
        val items=column(); box.addView(items)
        val cursors=scope.associateWith { 0L }.toMutableMap()
        val buffered=mutableListOf<Pair<Book,JSONObject>>()
        fun more() {
            val current=cursors.toMap()
            checked(account,true,{
                current.mapValues { (book,before) -> plannerRequest(app,book,account,"activity.list",obj("before" to before.takeIf { it>0 })) }
            }) { pages ->
                if(!dlg.isShowing) return@checked
                for((book,page) in pages) {
                    buffered.addAll(page.array("items").objects().map { book to it })
                    if(page.optBoolean("more")) cursors[book]=page.getLong("nextBefore") else cursors.remove(book)
                }
                items.removeAllViews()
                for((book,event) in buffered.sortedByDescending { it.second.optLong("seq") }) {
                    val key=event.optString("kind")
                    val at=Instant.ofEpochSecond(event.optLong("at")).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace('T',' ')
                    val info= listOf(book.name,event.optString("actorName"),at).filter { it.isNotBlank() }.joinToString(" · ")
                    val before=event.optJSONObject("before")
                    val after=event.optJSONObject("after")
                    val changed=buildString {
                        if(before!=null && after!=null) {
                            val oldTitle=before.optString("title")
                            val newTitle=after.optString("title")
                            if(oldTitle!=newTitle) append("\n$oldTitle → $newTitle")
                            for(key in listOf("start","end")) {
                                val oldTime=before.optJSONObject("span")?.optString(key)
                                val newTime=after.optJSONObject("span")?.optString(key)
                                if(oldTime!=null && newTime!=null && oldTime!=newTime)
                                    append("\n${if(key=="start") "开始" else "结束"}　$oldTime → $newTime")
                            }
                        }
                    }
                    val verb=when {key.contains("delete") -> "删除"; key.contains("create") -> "创建"; key.contains("memo")->"备忘";
                        key.contains("thread")->"讨论"; key.contains("attend")->"参与"; else -> "更新"}
                    items.addView(medium("$verb · "+event.optString("title"),15))
                    items.addView(text(info+changed,13,muted).apply {setPadding(0,0,0,dp(12))})
                }
                if(buffered.isEmpty()) items.addView(text("暂无动态",14,muted))
                if(cursors.isNotEmpty()) {
                    val next=button("更早的动态") {}; items.addView(next)
                    next.setOnClickListener { next.isEnabled=false; more() }
                }
            }
        }
        more()
    }
}

internal fun PlannerScreen.thread(book:Book,event:String) = with(app) {
    detailSheet("事件讨论") { box,dlg ->
        val message=field("写下评论")
        val list=column()
        val account=Account.read(app)
        fun load(before:Long=0) {
            if(before==0L) list.removeAllViews()
            call(book,"thread.list",obj("eventId" to event,"before" to before.takeIf { it>0 })) { result ->
                if(!dlg.isShowing) return@call
                val posts=result.array("items").objects()
                if(posts.isEmpty() && before==0L) list.addView(text("暂无讨论",14,muted))
                for(post in posts) {
                    list.addView(medium(post.optString("actorName"),14))
                    if(post.optString("text").isNotBlank()) list.addView(text(post.getString("text")))
                    if(post.optString("mime").startsWith("image/")) list.addView(button("查看照片") { previewPhoto(book,event,post) })
                    if(post.optString("name").isNotBlank()) list.addView(button("保存附件 · "+post.getString("name")) {
                        saveAttachment(book,event,post)
                    })
                    if(account?.user==post.optString("actorId") || book.role=="manager") list.addView(button("删除这条讨论") {
                        calendarDialog().setTitle("删除讨论和随附文件？").setNegativeButton("保留",null)
                            .setPositiveButton("删除") { _,_ ->
                                call(book,"thread.delete",obj("eventId" to event,"id" to post.getString("id")),true) { load() }
                            }.show()
                    })
                }
                if(result.optBoolean("more")) {
                    val next=button("更早的评论") {}; list.addView(next)
                    next.setOnClickListener { list.removeView(next); load(result.getLong("nextBefore")) }
                }
            }
        }
        box.addView(message)
        box.addView(button("@ 成员") {
            pickMember(book) { _, name ->
                message.text.insert(message.selectionStart.coerceAtLeast(0), "@$name ")
            }
        })
        box.addView(button("发送评论") {
            val text=message.text.toString().trim()
            if(text.isNotEmpty()) call(book,"thread.post",obj("eventId" to event,"text" to text),true) {
                message.setText(""); load()
            }
        })
        box.addView(button("添加照片或文件") { pickAttachment(book,event,message.text.toString()) { dlg.dismiss() } })
        box.addView(list)
        load()
    }
}
