package org.timepin.app

import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import java.time.LocalTime
import org.json.JSONObject

/** A scheduled shift is a snapshot. Edits here never change the source template. */
internal class ShiftFields(private val app: MainActivity, form: LinearLayout, private val original: JSONObject) {
    private val box = app.column()
    private val work = original.getString("kind") == "work"
    private val keep = CheckBox(app).apply {
        text = if (work) "保留工作班次" else "保留休息日标记"
        isChecked = true
        setTextColor(app.ink)
    }
    private val start = app.button(original.optString("start")) {}
    private val end = app.button(original.optString("end")) {}
    private val pause = app.field("休息分钟", original.optInt("breakMinutes").toString())

    init {
        form.addView(box)
        box.addView(keep)
        if (work) with(app) {
            val fields = column()
            box.addView(fields)
            fields.addView(text("上下班时间 · " + original.getString("zone"), 13, muted))
            val row = row()
            for (button in listOf(start, end)) {
                button.contentDescription = if (button === start) "上班时间" else "下班时间"
                button.setOnClickListener {
                    val time = LocalTime.parse(button.text.toString())
                    calendarTimeDialog(app, { _, h, m -> button.text = LocalTime.of(h, m).toString() },
                        time.hour, time.minute, true).show()
                }
                row.addView(button, weighted())
            }
            fields.addView(row)
            fields.addView(text("休息分钟，下班早于上班表示跨夜", 13, muted))
            pause.inputType = android.text.InputType.TYPE_CLASS_NUMBER
            fields.addView(pause)
            keep.setOnCheckedChangeListener { _, checked -> fields.visibility = if (checked) View.VISIBLE else View.GONE }
        }
        box.addView(app.text("改为定时或多日全天时将移除班次。", 12, app.muted))
    }

    fun show(allDay: Boolean) {
        box.visibility = if (allDay) View.VISIBLE else View.GONE
    }

    fun applyTo(event: JSONObject, span: Span) {
        if (!keep.isChecked || !span.isShiftDay()) {
            event.remove("shift")
            event.put("shiftVersion", 1)
        } else if (work) {
            val shift = original.copyJson()
                .put("start", start.text.toString())
                .put("end", end.text.toString())
                .put("breakMinutes", pause.text.toString().toIntOrNull() ?: error("请填写休息分钟"))
            checkShift(shift)
            event.put("shift", shift)
        }
    }
}
