package org.timepin.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo as Node
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

class PlannerScanUiTest : InstrumentationTestCase() {
    private val ctx get()=instrumentation.targetContext
    private fun node(label:String, editable:Boolean=false):Node {
        fun find(n:Node?):Node? {
            if(n==null) return null
            if((!editable || n.isEditable) && (n.contentDescription?.toString()==label || n.text?.toString()==label)) return n
            for(i in 0 until n.childCount) find(n.getChild(i))?.let {return it}
            return null
        }
        repeat(100) {
            find(instrumentation.uiAutomation.rootInActiveWindow)?.let { return it }
            Thread.sleep(70)
        }
        error("没有找到 $label")
    }
    private fun tap(label:String) {
        var n:Node?=node(label)
        while(n!=null && !n.isClickable) n=n.parent
        check(n?.performAction(Node.ACTION_CLICK)==true)
    }
    private fun fill(label:String,value:String) {
        val args=Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value) }
        check(node(label,true).performAction(Node.ACTION_SET_TEXT,args))
    }

    fun testPickCorrectDateSelectAndImport() {
        check(ctx.packageName.endsWith(".qa") && Account.read(ctx)==null)
        val db=Store.get(ctx)
        val id=uid()
        val b=Book("mobile-"+uid(),"截图识别验收","#278B77")
        val prefs=ctx.getSharedPreferences("display",0)
        val oldMode=prefs.getBoolean("personal",true)
        val prior=Vault(ctx).get("model")
        val source=CalendarMedia.cameraUri(ctx,id)
        val bitmap=CalendarMedia.availabilityImage(setOf(LocalDate.of(2026,12,1)))
        ctx.contentResolver.openOutputStream(source)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG,90,it) }
        bitmap.recycle()
        val socket=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        val failure=AtomicReference<Throwable?>()
        val worker=thread(isDaemon=true) {
            runCatching { socket.accept().use { client ->
                client.soTimeout=10000
                val input=client.getInputStream()
                val head=java.io.ByteArrayOutputStream()
                while(head.size()<12000) {
                    val n=input.read(); check(n!=-1); head.write(n)
                    if(n==10 && head.toString("US-ASCII").endsWith("\r\n\r\n")) break
                }
                val size=Regex("Content-Length: (\\d+)",RegexOption.IGNORE_CASE).find(head.toString("US-ASCII"))!!.groupValues[1].toInt()
                val body=ByteArray(size); java.io.DataInputStream(input).readFully(body)
                val payload=JSONObject(String(body,Charsets.UTF_8))
                val parts=payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                check(parts.objects().any { it.optJSONObject("image_url")?.optString("url")?.startsWith("data:image/jpeg;base64,")==true })
                val events=listOf("录入早班","忽略晚班").map { obj("title" to it,"span" to Span("date","2026-12-01","2026-12-02").json()) }
                val message=obj("content" to obj("events" to JSONArray(events)).toString())
                val bytes=obj("choices" to JSONArray().put(obj("finish_reason" to "stop","message" to message))).toString().toByteArray()
                val headers="HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                client.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
            } }.onFailure { failure.set(it) }
        }
        val monitor=object:Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent:Intent):Instrumentation.ActivityResult? =
                if(intent.action==Intent.ACTION_OPEN_DOCUMENT) Instrumentation.ActivityResult(Activity.RESULT_OK,Intent().setData(source))
                else null
        }
        var app:MainActivity?=null
        try {
            db.rows().save(b)
            Vault(ctx).set("model",obj("url" to "http://127.0.0.1:${socket.localPort}","name" to "qa-vision"))
            prefs.edit().putBoolean("personal",true).commit()
            instrumentation.addMonitor(monitor)
            val intent=Intent(ctx,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            val activity=instrumentation.startActivitySync(intent) as MainActivity
            app=activity
            instrumentation.runOnMainSync { activity.planner.scan(b) }
            tap("选择图片")
            tap("修改「录入早班」的日期和时间")
            fill("开始日期","2026-12-09");fill("结束日期","2026-12-09");tap("应用")
            tap("选择「忽略晚班」");tap("预览勾选日程")
            node("核对导入变更")
            assertTrue(db.rows().live(b.id).isEmpty())
            tap("确认导入")
            repeat(100) { if(db.rows().live(b.id).isEmpty()) Thread.sleep(50) }
            val event=JSONObject(db.rows().live(b.id).single().json).getJSONObject("event")
            assertEquals("录入早班",event.getString("title"))
            assertEquals("2026-12-09",event.getJSONObject("span").getString("start"))
            assertEquals("2026-12-10",event.getJSONObject("span").getString("end"))
            failure.get()?.let { throw it }
        } finally {
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { app?.finish() }
            socket.close(); worker.join(2000)
            Vault(ctx).set("model",prior); prefs.edit().putBoolean("personal",oldMode).commit()
            DeviceCommands(ctx).run("calendar.delete",obj("calendarId" to b.id,"operationId" to uid()))
            CalendarMedia.clearCamera(ctx,id)
        }
    }
}
