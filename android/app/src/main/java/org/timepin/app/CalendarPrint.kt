package org.timepin.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.TextPaint
import android.text.TextUtils
import java.io.OutputStream
import java.time.YearMonth
import java.time.ZoneId

/** A single occurrence list drives the CSV, printable PDF and PNG, including moves. */
internal class CalendarPrint(
    private val book: Book, private val month: YearMonth, private val options: MonthOptions,
    private val slots: List<Slot>, private val zone: ZoneId,
) {
    private val width = 1684
    private val height = 1190

    fun csv(output: OutputStream) {
        fun quote(raw: String): String {
            // Prevent exported user strings being interpreted as spreadsheet formulas.
            val safe = if (raw.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$raw" else raw
            return "\"" + safe.replace("\"", "\"\"") + "\""
        }
        val writer = output.bufferedWriter()
        writer.write("\uFEFF日历,标题,开始,结束（不含）,时区,全天,上班,下班,休息分钟,颜色\r\n")
        for (slot in slots) {
            val shift = slot.shift
            val row = listOf(book.name, slot.title, slot.span.start, slot.span.end, shift?.optString("zone") ?: slot.span.zone,
                if (slot.span.kind == "date") "是" else "否", shift?.optString("start").orEmpty(),
                shift?.optString("end").orEmpty(), shift?.optString("breakMinutes").orEmpty(), slot.color)
            writer.write(row.joinToString(",", transform = ::quote) + "\r\n")
        }
        writer.flush()
    }

    fun png(output: OutputStream) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            draw(Canvas(bitmap))
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "图片编码失败" }
        } finally { bitmap.recycle() }
    }

    fun pdf(output: OutputStream) {
        val doc = PdfDocument()
        try {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(width / 2, height / 2, 1).create())
            try {
                page.canvas.scale(.5f, .5f)
                draw(page.canvas)
            } finally { doc.finishPage(page) }
            doc.writeTo(output)
        } finally { doc.close() }
    }

    private fun draw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        val ink = Color.rgb(29, 56, 65)
        val muted = Color.rgb(69, 98, 110)
        fun label(s: String, x: Float, y: Float, size: Float, color: Int, max: Float, bold: Boolean = false) {
            paint.color = color
            paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            paint.textSize = size
            val line = TextUtils.ellipsize(s.replace('\n', ' '), paint, max, TextUtils.TruncateAt.END)
            canvas.drawText(line.toString(), x, y, paint)
        }
        label("${month.year} 年 ${month.monthValue} 月", 44f, 79f, 50f, ink, 420f, true)
        label(book.name, 475f, 77f, 32f, muted, 920f)
        label("TimePin", 1497f, 77f, 31f, muted, 160f, true)
        val lead = options.lead(month.atDay(1))
        val rows = (lead + month.lengthOfMonth() + 6) / 7
        val w = 228f
        val h = 974f / rows
        for ((i, weekday) in options.weekdays.withIndex()) label("周$weekday", 55f + i*w, 143f, 23f, muted, 100f)
        val ranges = slots.map { it to it.span.daysIn(zone) }
        for (n in 1..month.lengthOfMonth()) {
            val day = month.atDay(n)
            val cell = n - 1 + lead
            val x = 44f + (cell % 7) * w
            val y = 162f + (cell / 7) * h
            paint.color = Color.rgb(241, 246, 248)
            canvas.drawRoundRect(x, y, x+w-5, y+h-5, 12f, 12f, paint)
            label(n.toString(), x+12, y+34, 26f, ink, 62f, true)
            val events = ranges.filter { (_, span) -> day >= span.first && day <= span.second }.map { it.first }
            val capacity = ((h - 51) / 28).toInt()
            val visible = if (events.size > capacity) capacity - 1 else capacity
            for ((i, e) in events.take(visible).withIndex()) {
                val top = y + 43 + 28*i
                paint.color = e.colorArgb
                canvas.drawRoundRect(x+7, top, x+w-12, top+25, 5f, 5f, paint)
                label(e.title, x+13, top+19, 19f, onColor(e.colorArgb), w-32)
            }
            if (events.size > visible) label("+${events.size-visible} 项", x+12, y+64+28*visible, 18f, muted, w-26)
        }
        label("时区 · ${zone.id}     ${slots.size} 项日程", 44f, 1171f, 18f, muted, 1250f)
    }
}
