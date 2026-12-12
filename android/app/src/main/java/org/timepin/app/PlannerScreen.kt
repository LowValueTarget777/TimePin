package org.timepin.app

import android.content.Intent
import android.graphics.Color
import android.view.Gravity
import android.widget.CheckBox
import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal class PlannerScreen(val app: MainActivity) {
    fun open() = with(app) {
        detailSheet("日历工具") { box, dlg ->
            fun item(title: String, icon: Int, open: () -> Unit) {
                box.addView(settingRow(title, icon, green) { dlg.dismiss(); open() })
            }
            item("搜索日程",R.drawable.ic_list) { search() }
            item("最近动态",R.drawable.ic_sync) { feed() }
            item("协作中心", R.drawable.ic_people) { TeamScreen(this@PlannerScreen).choose() }
            item("自动化中心", R.drawable.ic_clock) { AutomationScreen(this@PlannerScreen).choose() }
            item("回收站",R.drawable.ic_trash) { RecoveryScreen(app).open() }
            item("未定日期的备忘",R.drawable.ic_calendar) { chooseBook("备忘所属日历", false) { materials(it,"memo") } }
            item("日历标签",R.drawable.ic_sliders) { chooseBook("管理日历标签", false) { materials(it,"label") } }
            item("日时间轴",R.drawable.ic_clock) { timeline(day,1) }
            item("三日时间轴",R.drawable.ic_clock) { timeline(day,3) }
            item("七日时间轴",R.drawable.ic_clock) { timeline(day,7) }
            item("排班与工时",R.drawable.ic_calendar) { chooseBook("选择排班日历", false) { RosterScreen(this@PlannerScreen, it).open() } }
            item("日历文件与订阅",R.drawable.ic_list) { chooseBook("选择日历", false) { CalendarFiles(this@PlannerScreen).open(it) } }
            item("从图片识别日程",R.drawable.ic_photo) { chooseBook("导入到日历") { scan(it) } }
            item("分享空闲日期",R.drawable.ic_people) { dates(emptySet(),day,"选择空闲日期",366,"分享图片") { CalendarMedia.shareDates(app,it) } }
        }
    }

    fun <T> checked(account: Account?, network: Boolean, task: () -> T, done: (T)->Unit) {
        app.work(if (network) Store.net else Store.io, {
            check(Account.read(app) == account) { "账号已切换" }; task()
        }) { if (Account.read(app) == account) done(it) }
    }

    fun call(b: Book, op: String, args: JSONObject = obj(), write: Boolean = false, done: (JSONObject)->Unit) {
        val account = Account.read(app)
        if (write && !args.has("operationId")) args.put("operationId",uid())
        fun send() {
            checked(account,true,{ runCatching { plannerRequest(app,b,account,op,args) } }) { result ->
                result.onSuccess {
                    if (write && !op.startsWith("automation.") && !teamCommand(op)) { app.autoSync(); app.reload() }
                    if (op == "swap.respond" && args.optString("decision") == "accept") app.reload()
                    done(it)
                }.onFailure { e ->
                    if (e is java.io.IOException) app.calendarDialog().setTitle("暂时无法连接")
                        .setMessage("恢复连接后可重试本次操作。").setNegativeButton("关闭",null)
                        .setPositiveButton("重试") { _,_ -> send() }.show()
                    else app.message(when ((e as? HttpFailure)?.status) {
                        401 -> "登录已过期"; 403 -> "此日历当前权限不允许此操作"; 404 -> "找不到项目或服务器版本过旧"
                        409 -> "项目已变化，请重新打开"; else -> e.message ?: "操作失败"
                    })
                }
            }
        }
        send()
    }

    fun dates(initial: Set<LocalDate>, start: LocalDate, title: String, limit: Int, action: String, done: (Set<LocalDate>)->Unit) = with(app) {
        val selected = initial.toSortedSet()
        var month = YearMonth.from(start)
        val box = padded()
        fun draw() {
            box.removeAllViews()
            val head = row()
            head.addView(button("‹") { month = month.minusMonths(1); draw() })
            head.addView(medium("${month.year}年${month.monthValue}月",18).apply { gravity=Gravity.CENTER },weighted())
            head.addView(button("›") { month = month.plusMonths(1); draw() })
            box.addView(head)
            val opts = MonthOptions.read(app)
            val days = row()
            opts.weekdays.forEach { days.addView(text(it.toString(),13,muted).apply { gravity=Gravity.CENTER },weighted()) }
            box.addView(days)
            val lead = opts.lead(month.atDay(1))
            for (week in 0 until ((lead+month.lengthOfMonth()+6)/7)) {
                val line = row()
                repeat(7) { col ->
                    val n = week*7+col-lead+1
                    val d = if (n in 1..month.lengthOfMonth()) month.atDay(n) else null
                    val view = text(d?.dayOfMonth?.toString().orEmpty(),15).apply {
                        gravity=Gravity.CENTER
                        if (d != null) {
                            contentDescription=d.toString(); isSelected=d in selected
                            if (isSelected) { background=shape(green,12); setTextColor(onColor(green)) }
                            setOnClickListener {
                                if (!selected.remove(d)) {
                                    if (selected.size >= limit) { message("最多选择 $limit 天"); return@setOnClickListener }
                                    selected.add(d)
                                }
                                draw()
                            }
                        }
                    }
                    line.addView(view, LinearLayout.LayoutParams(0,dp(40),1f))
                }
                box.addView(line)
            }
            box.addView(text("已选 ${selected.size} 天",13,muted))
        }
        draw()
        form(title,box,action) { dlg ->
            require(selected.isNotEmpty()) { "请至少选择一天" }
            dlg.dismiss(); done(selected.toSet())
        }
        Unit
    }

    fun history(date: LocalDate) = search(copyDate=date)

    private fun search(copyDate: LocalDate?=null) = with(app) {
        val account = Account.read(app)
        val initialBooks = books.toList()
        detailSheet(if(copyDate == null) "搜索日程" else "从历史日程复制到 $copyDate") { box, dlg ->
            val keyword=field("标题、地点、备注或网址")
            val participant=field("参与人编号（可留空）")
            val inputBooks=initialBooks.map { b -> b to CheckBox(app).apply { text=b.name; setTextColor(ink); isChecked=true } }
            inputBooks.forEach { box.addView(it.second) }
            box.addView(keyword); box.addView(participant)
            if(account!=null) box.addView(button("仅我参与") { participant.setText(account.user) })
            if (account != null) box.addView(button("按成员筛选") {
                TeamScreen(this@PlannerScreen).choose { book ->
                    pickMember(book) { id, _ -> participant.setText(id) }
                }
            })
            var labelId=""
            val choose=button("筛选标签") {}; box.addView(choose)
            choose.setOnClickListener { chooseBook("标签所属日历",false) { b -> pickLabel(b) { label ->
                labelId=label?.optString("id").orEmpty(); choose.text=label?.optString("name") ?: "筛选标签"
            } } }
            val results=column()
            var revision=0
            fun load(cursor: Long) {
                val n=++revision
                if (cursor==Long.MAX_VALUE) results.removeAllViews()
                val scope=inputBooks.filter { it.second.isChecked }.map { it.first }
                val q=keyword.text.toString().trim()
                val who=participant.text.toString().trim()
                checked(account,false,{ db.searchPlanner(scope,q,who,labelId,cursor,41) }) { matches ->
                    if (!dlg.isShowing || n != revision) return@checked
                    val shown=matches.take(40)
                    for (hit in shown) {
                        val event=hit.record.getJSONObject("event")
                        results.addView(settingRow(event.getString("title"),R.drawable.ic_calendar,green,
                            event.getJSONObject("span").getString("start").take(10)) {
                            dlg.dismiss()
                            if (copyDate==null) editEvent(hit.book.id,hit.record.getString("id"))
                            else confirmCopy(hit.book,hit.record,setOf(copyDate))
                        })
                    }
                    if (shown.isEmpty() && cursor==Long.MAX_VALUE) results.addView(text("没有找到日程",14,muted))
                    if (matches.size>40) {
                        val more=button("查看更多"){}
                        more.setOnClickListener { results.removeView(more); load(shown.last().cursor) }
                        results.addView(more)
                    }
                }
            }
            box.addView(button("搜索") { load(Long.MAX_VALUE) }); box.addView(results)
            load(Long.MAX_VALUE)
        }
    }

    fun confirmCopy(book: Book, record: JSONObject, days: Set<LocalDate>) = with(app) {
        val key=uid(); val account=Account.read(app)
        calendarDialog().setTitle("复制日程").setMessage("将「${record.getJSONObject("event").getString("title")}」复制到 ${days.size} 个日期？")
            .setNegativeButton("取消",null).setPositiveButton("复制") { _,_ ->
                checked(account,false,{ db.copyToDates(book,record,days,key,account) }) {
                    Widgets.refresh(app,setOf(book.id)); reload(); autoSync(); message("已复制到 ${days.size} 个日期")
                }
            }.show()
        Unit
    }

    fun drop(slot: Slot, target: LocalDate) = with(app) {
        val b=books.find { it.id==slot.cal } ?: return@with
        val account=Account.read(app)
        checked(account,false,{ JSONObject(db.rows().entry(b.id,slot.id)?.takeIf { it.live }?.json ?: error("事件已删除")) }) { record ->
            val e=record.getJSONObject("event")
            if (e.has("repeat")) { message("拖动适用于单次事件"); return@checked }
            if (b.role=="reader") { message("当前日历为只读"); return@checked }
            calendarDialog().setTitle(target.toString()).setItems(arrayOf("移动到这一天","复制到这一天")) { _,i ->
                if(i==1) confirmCopy(b,record,setOf(target))
                else runCatching {
                    execute(b,obj("v" to 1,"op" to "event.replace","calendarId" to b.id,"eventId" to slot.id,
                        "operationId" to uid(),"baseVersion" to slot.version,"event" to spanAt(e,target))) { reload(); autoSync() }
                }.onFailure { message(it.message ?: "改期失败") }
            }.show()
        }
    }

    fun pickLabel(b:Book, chosen:(JSONObject?)->Unit) {
        app.detailSheet("选择标签") { box, dialog ->
            box.addView(app.button("无标签") { dialog.dismiss(); chosen(null) })
            fun page(before: Long = 0) {
                call(b,"label.list",obj("before" to before.takeIf { it>0 })) { result ->
                    if(!dialog.isShowing) return@call
                    for(label in result.array("items").objects()) {
                        box.addView(app.button(label.getString("name")) { dialog.dismiss(); chosen(label) })
                    }
                    if(result.optBoolean("more")) {
                        val next=app.button("更多标签") {}
                        box.addView(next)
                        next.setOnClickListener { box.removeView(next); page(result.getLong("nextBefore")) }
                    }
                }
            }
            page()
        }
    }

    fun readOnly(b:Book,record:JSONObject) = with(app) {
        val e=record.getJSONObject("event")
        detailSheet(e.getString("title")) { box,_ ->
            val span=Span.read(e.getJSONObject("span"))
            box.addView(text("${span.start} — ${span.end}",14,muted))
            listOf("location","url","notes").forEach { key -> e.optString(key).takeIf(String::isNotBlank)?.let { box.addView(text(it)) } }
            e.array("checklist").objects().forEach { box.addView(text((if(it.optBoolean("done")) "✓ " else "○ ")+it.getString("text"))) }
            if(e.optBoolean("countdown")) box.addView(text(plannerDayCount(span),14,green))
            box.addView(button("讨论与参与") { eventActions(b,record) })
        }
    }

    fun eventActions(b:Book,record:JSONObject) = with(app) {
        val e=record.getJSONObject("event")
        val account=Account.read(app)
        detailSheet(e.getString("title")) { box,dlg ->
            if (e.optBoolean("countdown")) box.addView(text(plannerDayCount(Span.read(e.getJSONObject("span"))),16,green))
            val url=e.optString("url")
            if (url.isNotEmpty() && android.net.Uri.parse(url).scheme in setOf("http","https")) box.addView(button("打开事件网址") {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(url))) }.onFailure { message("设备没有可用浏览器") }
            })
            val location=e.optString("location")
            if (location.isNotBlank()) box.addView(button("在地图中查看 · $location") {
                val geo=android.net.Uri.parse("geo:0,0?q="+android.net.Uri.encode(location))
                runCatching { startActivity(Intent(Intent.ACTION_VIEW,geo)) }.onFailure { message("设备没有可用地图") }
            })
            if (!e.has("repeat") && b.role!="reader") box.addView(settingRow("复制到多个日期",R.drawable.ic_calendar,green) {
                dlg.dismiss(); dates(emptySet(),day,"选择复制日期",30,"下一步") { confirmCopy(b,record,it) }
            })
            if(account!=null && b.origin==account.origin && b.user==account.user) {
                val joined=account.user in e.array("participants").strings()
                if (b.publication.isEmpty()) {
                    val team = TeamScreen(this@PlannerScreen)
                    box.addView(settingRow("已读确认", R.drawable.ic_list, green) { team.readers(b, record) })
                    if (joined && b.role != "reader" && !e.has("repeat") && e.optJSONObject("shift")?.optString("kind") == "work")
                        box.addView(settingRow("申请换班", R.drawable.ic_sync, green) { team.request(b, record) })
                }
                box.addView(settingRow(if(joined)"退出此日程" else "参加此日程",R.drawable.ic_people,green) {
                    call(b,"event.attend",obj("eventId" to record.getString("id"),"baseVersion" to record.getLong("version"),"joined" to !joined),true) {
                        dlg.dismiss(); message(if(joined)"已退出" else "已参加")
                    }
                })
                box.addView(settingRow("讨论、照片与附件",R.drawable.ic_photo,green) { dlg.dismiss(); thread(b,record.getString("id")) })
                if(joined) checked(account,false,{ db.schedulingConflicts(b,record,books,account.user,day) }) { clashes ->
                    if(dlg.isShowing && clashes.isNotEmpty()) box.addView(text("时间冲突 · "+clashes.joinToString("、") { it.title },14,muted))
                }
            } else box.addView(text("同步到服务器后可邀请成员参与和讨论。",14,muted))
        }
    }

    fun onResult(code:Int,status:Int,data:Intent?) = mediaResult(code,status,data)
}

internal fun plannerDayCount(span:Span):String {
    val delta=java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(),span.first)
    return when { delta==0L -> "就在今天"; delta>0 -> "还有 ${delta} 天"; else -> "已过去 ${-delta} 天" }
}
