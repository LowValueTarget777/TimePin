package org.timepin.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import android.view.accessibility.AccessibilityNodeInfo as Node
import androidx.room.Room
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

class PlannerFeaturesTest : InstrumentationTestCase() {
    private val ctx get()=instrumentation.targetContext
    private val zone=ZoneId.of("Asia/Shanghai")
    private val monday=LocalDate.of(2026,12,7)
    private fun allDay(day:LocalDate)=Span("date",day.toString(),day.plusDays(1).toString())

    fun testWorkspaceSchema() {
        val split = DeviceCommands(ctx).schemas.getJSONObject("event.split")
        val args = obj("calendarId" to "qa", "operationId" to uid(), "eventId" to "shift",
            "baseVersion" to 1, "on" to monday.toString())
        Contract.check(split, args.copyJson().put("cancel", true))
        val event = obj("title" to "新班次", "span" to allDay(monday).json())
        Contract.check(split, args.copyJson().put("event", event))
        assertTrue(runCatching { Contract.check(split, args) }.isFailure)
        assertTrue(runCatching { Contract.check(split, args.copyJson().put("event", event).put("cancel", true)) }.isFailure)
        assertTrue(runCatching { Contract.check(split, args.copyJson().put("cancel", "true")) }.isFailure)
        assertTrue(runCatching { Contract.check(split, args.copyJson().put("cancel", true).put("baseVersion", -1)) }.isFailure)
    }

    fun testStandalonePlannerAndCopy() {
        val db=Room.inMemoryDatabaseBuilder(ctx,Store::class.java).build()
        try {
            val b=Book("local-qa","我的班表","#226644")
            db.rows().save(b)
            fun api(op:String,args:JSONObject=obj())=plannerRequest(ctx,b,null,op,args,db)
            val label=api("label.save",obj("id" to "night","baseVersion" to 0,"name" to "夜班","color" to "#445566","operationId" to uid()))
            assertEquals("夜班",label.getString("name"))
            val memo=api("memo.save",obj("baseVersion" to 0,"title" to "交班","notes" to "钥匙","operationId" to uid()))
            val record=api("memo.schedule",obj("id" to memo.getString("id"),"baseVersion" to 1,"span" to allDay(monday).json(),"operationId" to uid())).getJSONObject("record")
            assertEquals(0,api("memo.list").getJSONArray("items").length())
            val event=record.getJSONObject("event").copyJson().put("labelId","night").put("pinned",true)
                .put("checklist",JSONArray().put(obj("text" to "钥匙","done" to true)))
                .put("reminderMinutes",JSONArray().put(15).put(60))
            val current=requireOk(Commands(db).run(b,obj("v" to 1,"calendarId" to b.id,"op" to "event.replace",
                "operationId" to uid(),"eventId" to record.getString("id"),"baseVersion" to 1,"event" to event))).getJSONObject("record")
            val dates=setOf(monday.plusDays(2),monday.plusDays(8))
            val key=uid()
            val first=db.copyToDates(b,current,dates,key,null)
            val again=db.copyToDates(b,current,dates,key,null)
            assertEquals(canonical(first),canonical(again))
            val hits=db.searchPlanner(listOf(b),"钥匙","","night",Long.MAX_VALUE)
            assertEquals(3,hits.size)
            assertTrue(hits.all { it.record.getJSONObject("event").getJSONArray("checklist").getJSONObject(0).getBoolean("done") })
            assertTrue(runCatching { api("label.delete",obj("id" to "night","baseVersion" to 1,"operationId" to uid())) }.isFailure)
            assertTrue(db.rows().queue(b.id).isEmpty())
            val stale=Commands(db).run(b,obj("v" to 1,"calendarId" to b.id,"op" to "event.replace","operationId" to uid(),"eventId" to record.getString("id"),
                "baseVersion" to 1,"event" to event))
            assertEquals("conflict",stale.getString("code"))
        } finally { db.close() }
    }

    fun testRoom4Upgrade() {
        val name="planner-migration-"+uid()
        val b=Book("mobile-"+uid(),"已连接的日历","#558866",origin="http://127.0.0.1",user="qa")
        fun open()=Room.databaseBuilder(ctx,Store::class.java,name).addMigrations(Store.plannerMigration,Store.recoveryMigration).build()
        try {
            val original=open()
            try {
                val db=original
                db.rows().save(b)
                requireOk(Commands(db).run(b,obj("v" to 1,"op" to "event.create","calendarId" to b.id,"eventId" to "shift",
                    "operationId" to uid(),"event" to obj("title" to "原班次","span" to allDay(monday).json()))))
            } finally { original.close() }
            android.database.sqlite.SQLiteDatabase.openDatabase(ctx.getDatabasePath(name).path,null,0).use {
                it.execSQL("DROP TABLE planner_materials")
                it.execSQL("DROP TABLE book_trash")
                it.execSQL("DROP TABLE event_history")
                it.version=4
            }
            val upgraded=open()
            try {
                val db=upgraded
                assertEquals(6,db.openHelper.readableDatabase.version)
                assertEquals(b,db.rows().book(b.id)); assertEquals("shift",db.rows().live(b.id).single().id)
                assertEquals(1,db.rows().queue(b.id).size)
                assertTrue(db.rows().plannerMaterials(b.id,"memo").isEmpty())
            } finally { upgraded.close() }
        } finally { ctx.deleteDatabase(name) }
    }

    fun testTimelineAndOverlap() {
        val db=Room.inMemoryDatabaseBuilder(ctx,Store::class.java).build()
        try {
            val b=Book("local-qa","日程","#226644")
            db.rows().save(b)
            fun add(id:String,day:LocalDate,start:String,end:String,member:String):JSONObject {
                val a=day.atTime(java.time.LocalTime.parse(start)).atZone(zone)
                var z=day.atTime(java.time.LocalTime.parse(end)).atZone(zone)
                if(!z.isAfter(a)) z=z.plusDays(1)
                return requireOk(Commands(db).run(b,obj("op" to "event.create","v" to 1,"calendarId" to b.id,"eventId" to id,
                    "operationId" to uid(),"event" to obj("title" to id,"span" to Span("timed",stamp(a),stamp(z),zone.id).json(),
                        "participants" to JSONArray().put(member))))).getJSONObject("record")
            }
            val shift=add("shift",monday,"09:00","12:00","me")
            add("overlap",monday,"10:00","12:00","me")
            add("touching",monday,"12:00","15:00","me")
            add("other",monday,"09:00","10:00","colleague")
            add("overnight",monday.minusDays(1),"23:00","03:00","me")
            val slots=db.agenda(listOf(b),monday,monday.plusDays(1),zone)
            val columns=timedColumns(slots,monday,zone)
            assertEquals(0,columns.single { it.slot.id=="overnight" }.start)
            assertEquals(2,columns.single { it.slot.id=="shift" }.columns)
            assertEquals(1,columns.single { it.slot.id=="touching" }.columns)
            val spans=db.schedulingConflicts(b,shift,listOf(b),"me",monday)
            assertEquals(listOf("overlap"),spans.map { it.id })
        } finally { db.close() }
    }

    fun testPlannerScreens() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx)==null)
        val db=Store.get(ctx)
        val fixture=Book("mobile-"+uid(),"重复日程界面验收","#346589")
        db.rows().save(fixture)
        val source=obj("title" to "月度交班","span" to allDay(monday).json(),"repeat" to obj("frequency" to "monthly","interval" to 1,"weekOrdinal" to 1),
            "exceptions" to JSONArray().put(obj("on" to "2027-01-04","cancel" to true)))
        requireOk(Commands(db).run(fixture,obj("op" to "event.create","v" to 1,"operationId" to uid(),
            "calendarId" to fixture.id,"eventId" to "handover","event" to source)))
        val monitor=instrumentation.addMonitor(MainActivity::class.java.name,null,false)
        val shell=instrumentation.uiAutomation.executeShellCommand("am start -W -f 0x10008000 -n "+ctx.packageName+"/org.timepin.app.MainActivity")
        ParcelFileDescriptor.AutoCloseInputStream(shell).use { it.readBytes() }
        val app=try { instrumentation.waitForMonitorWithTimeout(monitor,8000) as MainActivity }
            finally { instrumentation.removeMonitor(monitor) }
        fun node(label:String):Node {
            fun find(n:Node?):Node? {
                if(n==null) return null
                if(n.text?.toString()==label || n.contentDescription?.toString()==label) return n
                for(i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
                return null
            }
            repeat(100) {
                find(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
                Thread.sleep(80)
            }
            error("未显示 $label")
        }
        fun tap(label:String) {
            var n:Node?=node(label)
            while(n!=null && !n.isClickable) n=n.parent
            check(n?.performAction(Node.ACTION_CLICK)==true) { "不能点击 $label" }
        }
        try {
            tap("日历工具"); tap("三日时间轴"); tap("单日"); tap("七日")
            node("七日时间轴")
            val timeline = node("七日时间轴日期区域")
            assertTrue("窄屏七日时间轴可翻到本周后半段", timeline.performAction(Node.ACTION_SCROLL_FORWARD))
            tap("关闭")
            tap("日历工具"); tap("搜索日程"); node("搜索"); tap("关闭")
            tap("日历工具"); tap("分享空闲日期"); node("已选 0 天")
            tap(LocalDate.now().toString()); node("已选 1 天"); tap("取消")
            val clear="清除已有的 1 个单次改期或取消"
            fun edit() {
                instrumentation.runOnMainSync { app.editEvent(fixture.id,"handover") }
                node("编辑日程")
                fun scroll(n:Node?):Boolean {
                    if(n==null) return false
                    if(n.isScrollable && n.performAction(Node.ACTION_SCROLL_FORWARD)) return true
                    return (0 until n.childCount).any { scroll(n.getChild(it)) }
                }
                repeat(3) {
                    val root=instrumentation.uiAutomation.rootInActiveWindow
                    if (root?.findAccessibilityNodeInfosByText(clear)?.any { it.text.toString()==clear }==true) return
                    scroll(root)
                    Thread.sleep(120)
                }
            }
            fun record()=JSONObject(db.rows().entry(fixture.id,"handover")!!.json)
            edit()
            assertFalse(node(clear).isChecked)
            tap("保存")
            node("日历工具")
            assertEquals(1,record().getJSONObject("event").getJSONArray("exceptions").length())
            edit()
            tap(clear)
            assertTrue(node(clear).isChecked)
            tap("保存")
            node("日历工具")
            assertEquals(0,record().getJSONObject("event").array("exceptions").length())
        } finally {
            instrumentation.runOnMainSync { app.finish() }
            DeviceCommands(ctx).run("calendar.delete",obj("calendarId" to fixture.id,"operationId" to uid()))
        }
    }

    fun testConnectedWorkspace() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx)==null)
        val base=(instrumentation as InstrumentationTestRunner).arguments.getString("serverUrl") ?: error("需要隔离实例")
        check(base.startsWith("http://127.0.0.1:"))
        val db=Room.inMemoryDatabaseBuilder(ctx,Store::class.java).build()
        val b=Book("mobile-"+uid(),"离线班表","#205649")
        db.rows().save(b)
        val localLabel=plannerRequest(ctx,b,null,"label.save",obj("id" to uid(),"baseVersion" to 0,
            "name" to "值班","color" to "#346589","operationId" to uid()),db)
        val owner=Account.register(ctx,base,"Planner"+uid().take(8),"qa-planner-password","")
        try {
            Sync(ctx,db,owner).all()
            val current=db.rows().book(b.id)!!
            fun api(op:String,args:JSONObject=obj())=plannerRequest(ctx,current,owner,op,args,db)
            val labels=api("label.list").getJSONArray("items").objects()
            assertEquals("值班",labels.single {it.getString("id")==localLabel.getString("id")}.getString("name"))
            val memo=api("memo.save",obj("baseVersion" to 0,"title" to "交接讨论","notes" to "会场","operationId" to uid()))
            val rec=api("memo.schedule",obj("id" to memo.getString("id"),"baseVersion" to memo.getInt("version"),
                "span" to allDay(monday).json(),"operationId" to uid())).getJSONObject("record")
            val event=rec.getString("id")
            val joined=api("event.attend",obj("eventId" to event,"baseVersion" to 1,"joined" to true,"operationId" to uid()))
            assertTrue(owner.user in joined.getJSONObject("record").getJSONObject("event").array("participants").strings())
            val post=api("thread.post",obj("eventId" to event,"operationId" to uid(),"text" to "规程","name" to "handover.txt","mime" to "text/plain","data" to "YWJj"))
            assertEquals("YWJj",api("attachment.get",obj("eventId" to event,"id" to post.getString("id"))).getString("data"))
            assertEquals("规程",api("thread.list",obj("eventId" to event)).getJSONArray("items").getJSONObject(0).getString("text"))
            assertTrue(api("activity.list").getJSONArray("items").length()>=3)
            Sync(ctx,db,owner).syncBook(b.id)
            assertEquals("交接讨论",api("event.search",obj("text" to "会场")).getJSONArray("items").getJSONObject(0).getJSONObject("event").getString("title"))
            val copies=api("event.copy",obj("eventId" to event,"operationId" to uid(),
                "baseVersion" to joined.getJSONObject("record").getLong("version"),
                "dates" to JSONArray(listOf(monday.plusDays(3).toString(),monday.plusDays(6).toString())))).getJSONArray("items")
            assertEquals(1,db.rows().queue(b.id).size)
            Sync(ctx,db,owner).syncBook(b.id)
            assertTrue(db.rows().queue(b.id).isEmpty())
            for (copy in copies.objects()) {
                val saved=owner.api("commands",obj("v" to 1,"op" to "event.get","calendarId" to b.id,"eventId" to copy.getString("id")))
                assertEquals("交接讨论",saved.getJSONObject("record").getJSONObject("event").getString("title"))
            }

            val series=obj("title" to "早班","span" to allDay(monday).json(),"repeat" to obj("frequency" to "weekly","interval" to 1))
            requireOk(Commands(db).run(current,obj("op" to "event.create","v" to 1,"calendarId" to b.id,"operationId" to uid(),
                "eventId" to "rotation","event" to series),owner))
            Sync(ctx,db,owner).syncBook(b.id)
            val cut=monday.plusWeeks(2)
            val updated=occurrenceDraft(series,cut).put("title","晚班")
            val cmd=obj("eventId" to "rotation","baseVersion" to 1,"on" to cut.toString(),"operationId" to uid(),"event" to updated)
            val split=api("event.split",cmd); val following=split.getJSONObject("following").getString("id")
            assertEquals(following,api("event.split",cmd).getJSONObject("following").getString("id"))
            assertEquals(1,db.rows().queue(b.id).size)
            val initial=owner.api("commands",obj("v" to 1,"op" to "event.get","calendarId" to b.id,"eventId" to "rotation"))
            assertFalse(initial.getJSONObject("record").getJSONObject("event").getJSONObject("repeat").has("until"))
            Sync(ctx,db,owner).syncBook(b.id)
            assertTrue(db.rows().queue(b.id).isEmpty())
            val remote=owner.api("commands",obj("v" to 1,"op" to "event.get","calendarId" to b.id,"eventId" to following))
            assertEquals("晚班",remote.getJSONObject("record").getJSONObject("event").getString("title"))
        } finally { Sync.logout(ctx,db,owner); db.close() }
    }
}
