package org.timepin.app

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.widget.CheckBox
import android.graphics.BitmapFactory
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

private const val PICK_SCAN=5841
private const val TAKE_SCAN=5842
private const val PICK_ATTACHMENT=5843
private const val SAVE_ATTACHMENT=5844

internal fun MainActivity.target(book:Book) = Bundle().apply {
    putString("book",book.id); putString("origin",book.origin); putString("user",book.user)
    val account=Account.read(this@target)
    putString("session",account?.let { hash(it.origin,it.user,it.cookie) })
}

internal fun MainActivity.pick(intent:Intent,code:Int,target:Bundle) {
    plannerTarget=target
    try { startActivityForResult(intent,code) } catch(e:android.content.ActivityNotFoundException) {
        plannerTarget=null
        target.getString("camera")?.let { CalendarMedia.clearCamera(this,it) }
        message("设备没有可打开此操作的应用")
    }
}

internal fun PlannerScreen.scan(book:Book) = with(app) {
    calendarDialog().setTitle("图片识别来源")
        .setMessage("将所选图片发送给日历助手当前使用的模型。识别后可逐条核对并选择导入。")
        .setNegativeButton("取消",null).setNeutralButton("选择图片") { _,_ ->
            val args=target(book).apply { putString("day",day.toString()); putBoolean("personal",prefs.getBoolean("personal",true)) }
            pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),PICK_SCAN,args)
        }.setPositiveButton("拍照") { _,_ ->
            val id=uid(); val uri=CalendarMedia.cameraUri(app,id)
            val args=target(book).apply { putString("camera",id); putString("uri",uri.toString())
                putString("day",day.toString()); putBoolean("personal",prefs.getBoolean("personal",true)) }
            val camera=Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT,uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            camera.clipData=ClipData.newRawUri("日程图片",uri)
            pick(camera,TAKE_SCAN,args)
        }.show()
    Unit
}

internal fun PlannerScreen.pickAttachment(b:Book,event:String,comment:String,done:()->Unit) = with(app) {
    val args=target(b).apply { putString("event",event); putString("comment",comment.take(4000)) }
    pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),PICK_ATTACHMENT,args)
    done()
}

internal fun PlannerScreen.saveAttachment(b:Book,event:String,post:JSONObject) = with(app) {
    val args=target(b).apply { putString("event",event); putString("post",post.getString("id")) }
    val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        .setType(post.optString("mime","application/octet-stream")).putExtra(Intent.EXTRA_TITLE,post.getString("name"))
    pick(intent,SAVE_ATTACHMENT,args)
}

internal fun PlannerScreen.previewPhoto(b:Book,event:String,post:JSONObject) = with(app) {
    val account=Account.read(app)
    checked(account,true,{
        val attachment=plannerRequest(app,b,account,"attachment.get",obj("eventId" to event,"id" to post.getString("id")))
        val bytes=Base64.decode(attachment.getString("data"),Base64.DEFAULT)
        require(bytes.size<=4*1024*1024)
        val info=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,info)
        require(info.outWidth>0 && info.outHeight>0) { "该格式无法预览，可以保存后打开" }
        var sample=1
        while(maxOf(info.outWidth,info.outHeight)/sample>2048) sample*=2
        requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample })) { "图片解码失败" }
    }) { image ->
        detailSheet(post.getString("name")) { box,dlg ->
            val frame=android.widget.FrameLayout(app)
            val view=ImageView(app).apply { setImageBitmap(image); scaleType=ImageView.ScaleType.FIT_CENTER; contentDescription=post.optString("text").ifBlank { "共享照片" } }
            frame.addView(view,-1,-1)
            var lastX=0f; var lastY=0f
            val zoom=ScaleGestureDetector(app,object:ScaleGestureDetector.SimpleOnScaleGestureListener(){
                override fun onScale(detector:ScaleGestureDetector):Boolean {
                    val scale=(view.scaleX*detector.scaleFactor).coerceIn(1f,5f)
                    view.scaleX=scale; view.scaleY=scale
                    if (scale<=1f) { view.translationX=0f; view.translationY=0f }
                    return true
                }
            })
            frame.setOnTouchListener { v,touch ->
                v.parent.requestDisallowInterceptTouchEvent(true)
                zoom.onTouchEvent(touch)
                if(touch.actionMasked==MotionEvent.ACTION_MOVE && touch.pointerCount==1 && view.scaleX>1f) {
                    val maxX=view.width*(view.scaleX-1)/2; val maxY=view.height*(view.scaleY-1)/2
                    view.translationX=(view.translationX+touch.x-lastX).coerceIn(-maxX,maxX)
                    view.translationY=(view.translationY+touch.y-lastY).coerceIn(-maxY,maxY)
                }
                lastX=touch.x; lastY=touch.y
                if(touch.actionMasked==MotionEvent.ACTION_UP) v.performClick()
                true
            }
            box.addView(frame,-1,minOf(resources.displayMetrics.heightPixels/2,dp(540)))
            dlg.setOnDismissListener { view.setImageDrawable(null) }
        }
    }
}

internal fun PlannerScreen.mediaResult(code:Int,status:Int,data:Intent?) = with(app) {
    if(code !in PICK_SCAN..SAVE_CALENDAR) return@with
    val args=plannerTarget ?: return@with
    plannerTarget=null
    val camera=args.getString("camera")
    fun clearPhoto() {
        camera?.let { CalendarMedia.clearCamera(app,it) }
    }
    val uri=if(code==TAKE_SCAN) args.getString("uri")?.let(Uri::parse) else data?.data
    if(status!=Activity.RESULT_OK || uri?.scheme!="content") { clearPhoto(); return@with }
    val account=Account.read(app)
    if(account?.let {hash(it.origin,it.user,it.cookie)}!=args.getString("session")) { clearPhoto(); message("账号已切换"); return@with }
    val id=args.getString("book").orEmpty()
    checked(account,false,{
        db.accountBooks(app).firstOrNull { it.id==id && it.role!="none" && it.user==args.getString("user") && it.origin==args.getString("origin") }
    }) { book ->
        if(book==null) { clearPhoto(); message("该日历已不可用"); return@checked }
        val event=args.getString("event").orEmpty()
        when(code) {
            OPEN_CALENDAR, SAVE_CALENDAR -> CalendarFiles(this@mediaResult).handle(book, uri, args)
            PICK_SCAN,TAKE_SCAN -> {
                message("正在识别图片…")
                checked(account,true,{
                    val (source, image) = try { scanSource(app, uri) to CalendarMedia.readImage(app,uri) } finally { clearPhoto() }
                    try { source to CalendarMedia.scan(app,image,book.serverId,LocalDate.parse(args.getString("day")),account,args.getBoolean("personal")) }
                    finally { image.recycle() }
                }) { (source, found) -> previewScan(book,found,source) }
            }
            PICK_ATTACHMENT -> checked(account,false,{
                val resolver=contentResolver
                val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) it.getString(0) else null } ?: "附件"
                val bytes=ByteArrayOutputStream()
                requireNotNull(resolver.openInputStream(uri)).use { input ->
                    val buffer=ByteArray(16384)
                    while(true) {
                        val n=input.read(buffer); if(n<0) break
                        require(bytes.size()+n<=4*1024*1024) { "附件最大为 4 MiB" }; bytes.write(buffer,0,n)
                    }
                }
                require(bytes.size()>0) { "请选择非空文件" }
                obj("eventId" to event,"text" to args.getString("comment"),"name" to name,
                    "mime" to (resolver.getType(uri) ?: "application/octet-stream"),"data" to Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP))
            }) { post ->
                calendarDialog().setTitle("发布附件").setMessage("将「${post.getString("name")}」分享给这本日历的成员？")
                    .setNegativeButton("取消",null).setPositiveButton("发布") { _,_ ->
                        call(book,"thread.post",post,true) { thread(book,event) }
                    }.show()
            }
            SAVE_ATTACHMENT -> checked(account,true,{
                val attachment=plannerRequest(app,book,account,"attachment.get",obj("eventId" to event,"id" to args.getString("post")))
                val bytes=Base64.decode(attachment.getString("data"),Base64.DEFAULT)
                require(bytes.size<=4*1024*1024)
                requireNotNull(contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
            }) { message("附件已保存") }
        }
    }
}

internal fun PlannerScreen.previewScan(b:Book,found:JSONArray,source:String) = with(app) {
    if(found.length()==0) { message("没有识别到日期明确的日程"); return@with }
    val box=padded()
    val roster = CheckBox(app).apply {
        text = "班表修订模式"
        setTextColor(ink)
    }
    box.addView(roster)
    val rosterId = field("班表编号", "default").apply { visibility = android.view.View.GONE }
    box.addView(rosterId)
    roster.setOnCheckedChangeListener { _, checked ->
        rosterId.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
    }
    box.addView(text("默认核对同一张图片。修订时请使用原班表编号，按日期匹配，每天一条，缺少的日期保持原样。", 13, muted))
    val items=found.objects().map { event ->
        val draft=event.copyJson()
        val check=CheckBox(app).apply {
            text="导入这条日程"; contentDescription="选择「${event.getString("title")}」"
            setTextColor(ink); isChecked=true
        }
        val title=field("识别的标题",event.getString("title"))
        box.addView(check); box.addView(title)
        fun timeLabel()=Span.read(draft.getJSONObject("span")).let {
            if(it.kind=="date") "${it.start} 至 ${it.last.minusDays(1)} · 全天" else "${it.start} 至 ${it.end}"
        }
        val time=button(timeLabel()) {}
        time.contentDescription="修改「${event.getString("title")}」的日期和时间"
        time.setOnClickListener { editPlannerSpan(Span.read(draft.getJSONObject("span"))) { updated ->
            draft.put("span",updated.json()); time.text=timeLabel()
        } }
        box.addView(time)
        Triple(check,title,draft)
    }
    form("核对识别结果",box,"预览勾选日程") { dlg ->
        val selected = items.map {
            if (it.first.isChecked) it.third.copyJson().put("title", it.second.text.toString()) else null
        }
        val batch = scanBatch(source, found.objects(), selected, roster.isChecked, rosterId = rosterId.text.toString().trim())
        previewShiftBatch(b, batch) { dlg.dismiss() }
    }
    Unit
}

internal fun MainActivity.editPlannerSpan(original:Span,save:(Span)->Unit) {
    val box=padded()
    val all=CheckBox(this).apply { text="全天"; setTextColor(ink); isChecked=original.kind=="date" }
    box.addView(all)
    val zone=if(original.zone.isBlank()) java.time.ZoneId.systemDefault() else java.time.ZoneId.of(original.zone)
    fun dateField(label:String,value:String):android.widget.EditText {
        box.addView(text(label,13,muted))
        return field(label,value).also { it.contentDescription=label; box.addView(it) }
    }
    val first=dateField("开始日期",original.first.toString())
    val firstTime=dateField("开始时间",if(original.kind=="date") "09:00" else original.start.substring(11,16))
    val last=dateField("结束日期",(if(original.kind=="date") original.last.minusDays(1) else original.last).toString())
    val lastTime=dateField("结束时间",if(original.kind=="date") "10:00" else original.end.substring(11,16))
    val zoneText=text("时区 · "+zone.id,13,muted); box.addView(zoneText)
    fun times() {
        for(v in listOf(firstTime,lastTime,zoneText)) v.visibility=if(all.isChecked)android.view.View.GONE else android.view.View.VISIBLE
        box.getChildAt(box.indexOfChild(firstTime)-1).visibility=firstTime.visibility
        box.getChildAt(box.indexOfChild(lastTime)-1).visibility=lastTime.visibility
    }
    times(); all.setOnCheckedChangeListener { _,_ -> times() }
    form("修改日期和时间",box,"应用") { dlg ->
        val a=LocalDate.parse(first.text.toString().trim()); val z=LocalDate.parse(last.text.toString().trim())
        fun clock(day:LocalDate,value:String):String {
            val local=day.atTime(java.time.LocalTime.parse(value.trim()))
            require(zone.rules.getValidOffsets(local).isNotEmpty()) { "当地时间不存在" }
            return stamp(local.atZone(zone))
        }
        val span=if(all.isChecked) Span("date",a.toString(),z.plusDays(1).toString())
            else Span("timed",clock(a,firstTime.text.toString()),clock(z,lastTime.text.toString()),zone.id)
        save(Span.read(span.json())); dlg.dismiss()
    }
}
