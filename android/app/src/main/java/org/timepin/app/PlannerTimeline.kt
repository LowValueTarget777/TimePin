package org.timepin.app

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

internal data class TimelineItem(val slot:Slot,val start:Int,val end:Int,var lane:Int=0,var columns:Int=1)

internal fun timedColumns(slots:List<Slot>,day:LocalDate,zone:ZoneId):List<TimelineItem> {
    val first=day.atStartOfDay(zone).toInstant()
    val last=day.plusDays(1).atStartOfDay(zone).toInstant()
    fun minute(value:java.time.Instant):Int {
        if(value<=first) return 0
        if(value>=last) return 1440
        val local=value.atZone(zone)
        return local.hour*60+local.minute
    }
    val items=slots.filter { it.span.kind=="timed" }.mapNotNull { slot ->
        val a=OffsetDateTime.parse(slot.span.start).toInstant()
        val b=OffsetDateTime.parse(slot.span.end).toInstant()
        if(a>=last || b<=first) null else TimelineItem(slot,minute(a),maxOf(minute(a)+1,minute(b)))
    }.sortedWith(compareBy<TimelineItem> { it.start }.thenByDescending { it.end })
    val lanes=mutableListOf<Int>()
    var groupStart=0
    var groupEnd=0
    fun finish(end:Int) { for(i in groupStart until end) items[i].columns=lanes.size }
    for((i,item) in items.withIndex()) {
        if(item.start>=groupEnd) { finish(i); groupStart=i; groupEnd=0; lanes.clear() }
        item.lane=lanes.indexOfFirst { it<=item.start }.takeIf { it>=0 } ?: lanes.size
        if(item.lane==lanes.size) lanes.add(item.end) else lanes[item.lane]=item.end
        groupEnd=maxOf(groupEnd,item.end)
    }
    finish(items.size)
    return items
}

internal fun PlannerScreen.timeline(first:LocalDate,count:Int):Unit = with(app) {
    val account=Account.read(app); val selected=books.filter { it.visible }; val zone=ZoneId.systemDefault()
    checked(account,false,{ db.agenda(selected,first,first.plusDays(count.toLong()),zone) }) { events ->
        val names = mapOf(1 to "日时间轴", 3 to "三日时间轴", 7 to "七日时间轴")
        detailSheet(names.getValue(count)) { box,dlg ->
            val head=row()
            fun show(start:LocalDate,n:Int) { dlg.dismiss(); timeline(start,n) }
            head.addView(button("‹") { show(first.minusDays(count.toLong()),count) })
            head.addView(medium(first.toString(),16).apply { gravity=Gravity.CENTER },weighted())
            head.addView(button("›") { show(first.plusDays(count.toLong()),count) })
            box.addView(head)
            val modes=row()
            for ((days,label) in listOf(1 to "单日",3 to "三日",7 to "七日")) {
                modes.addView(button(label) { show(first,days) }.apply { isEnabled=days!=count },weighted())
            }
            box.addView(modes)
            val hours=dp(50)
            val body=row().apply { gravity=Gravity.TOP }
            val allDay=row().apply { gravity=Gravity.TOP }
            allDay.addView(text("全天",11,muted),dp(39),-2)
            val ruler=FrameLayout(app)
            for(h in 0..23) ruler.addView(text("%02d".format(h),11,muted),
                FrameLayout.LayoutParams(-1,dp(24)).apply { topMargin=h*hours })
            body.addView(ruler,dp(39),24*hours)
            for(i in 0 until count) {
                val date=first.plusDays(i.toLong())
                val column=column()
                column.addView(medium("${date.monthValue}/${date.dayOfMonth}",14).apply { contentDescription=date.toString() })
                for(s in events.filter { it.span.kind=="date" && date>=it.span.first && date<it.span.last }) {
                    column.addView(text(s.title,12,onColor(s.colorArgb)).apply {
                        background=solidShape(s.colorArgb,4)
                        setPadding(dp(3),dp(2),dp(3),dp(2))
                        setOnClickListener { day=date; editEvent(s.cal,s.id,s.on) }
                    })
                }
                allDay.addView(column,LinearLayout.LayoutParams(0,-2,1f))
                val frame=FrameLayout(app)
                for(h in 0..23) frame.addView(View(app).apply { setBackgroundColor(alpha(muted,45)) },
                    FrameLayout.LayoutParams(-1,1).apply { topMargin=hours*h })
                val placements=timedColumns(events,date,zone)
                val chips=placements.map { item ->
                    val s=item.slot
                    text(s.span.label(zone)+" "+s.title,12,onColor(s.colorArgb)).apply {
                        gravity=Gravity.TOP
                        setPadding(dp(3),0,dp(2),0); background=solidShape(s.colorArgb,4)
                        contentDescription=s.title+" "+s.span.label(zone)
                        setOnClickListener { day=date; editEvent(s.cal,s.id,s.on) }
                        frame.addView(this,FrameLayout.LayoutParams(1,1))
                    }
                }
                frame.addOnLayoutChangeListener { _, left,_,right,_,oldLeft,_,oldRight,_ ->
                    if(right-left!=oldRight-oldLeft) for((index,item) in placements.withIndex()) {
                        val width=(right-left)/item.columns
                        val h=((item.end-item.start)*hours/60).coerceAtLeast(dp(13))
                        chips[index].layoutParams=FrameLayout.LayoutParams((width-2).coerceAtLeast(1),h).apply {
                            leftMargin=item.lane*width; topMargin=item.start*hours/60
                        }
                    }
                }
                body.addView(frame,LinearLayout.LayoutParams(0,hours*24,1f))
            }
            if(count==7) {
                val days=column().apply { minimumWidth=dp(39+7*96) }
                days.addView(allDay); days.addView(body)
                val scroll=HorizontalScrollView(app).apply {
                    isFillViewport=true
                    contentDescription="七日时间轴日期区域"
                    addView(days,dp(39+7*96),-2)
                }
                box.addView(scroll)
            } else {
                box.addView(allDay); box.addView(body)
            }
        }
    }
}
