package org.timepin.app

import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject

internal val eventDetailKeys = listOf("location","url","notes","labelId","checklist","countdown","pinned","reminderMinutes")

internal class PlannerEventFields(private val app: MainActivity, private val book: Book, original: JSONObject?, private val labelColor:(String)->Unit) {
    private val keys = eventDetailKeys
    private var value = obj().apply { keys.forEach { key -> original?.opt(key)?.let { put(key, it) } } }
    private var modified = false

    fun applyTo(event: JSONObject) {
        for (key in keys) event.put(key, value.opt(key))
        if (modified) event.put("detailsVersion",1)
    }

    fun open() = with(app) {
        val box = padded()
        fun edit(title: String, key: String, multi: Boolean = false) = field(title, value.optString(key)).apply {
            box.addView(text(title, 13, muted))
            if (multi) { setSingleLine(false); minLines = 2 }
            box.addView(this)
        }
        val location = edit("地点", "location")
        val url = edit("网址", "url")
        val notes = edit("备注", "notes", true)
        var labelId = value.optString("labelId")
        var tint:String?=null
        val label = button(if (labelId.isBlank()) "选择标签" else "更换标签") {}
        box.addView(label)
        label.setOnClickListener {
            app.planner.pickLabel(book) { selected ->
                labelId = selected?.getString("id").orEmpty()
                tint = selected?.getString("color")
                label.text = selected?.getString("name") ?: "选择标签"
            }
        }
        fun toggle(label: String, checked: Boolean) = CheckBox(app).apply {
            text = label; setTextColor(ink); isChecked = checked; box.addView(this)
        }
        val pin = toggle("在月历中置顶", value.optBoolean("pinned"))
        val count = toggle("显示距离事件的天数", value.optBoolean("countdown"))
        box.addView(text("待办清单", 14, muted))
        val checks = column()
        box.addView(checks)
        val items = mutableListOf<Pair<CheckBox,android.widget.EditText>>()
        fun addItem(title: String = "", done: Boolean = false) {
            val row = row()
            val checked = CheckBox(app).apply { isChecked = done; contentDescription = "标为已完成" }
            val input = field("待办事项", title)
            val pair = checked to input
            items.add(pair)
            row.addView(checked); row.addView(input, LinearLayout.LayoutParams(0,-2,1f))
            row.addView(button("移除") { items.remove(pair); checks.removeView(row) })
            checks.addView(row)
        }
        value.array("checklist").objects().forEach { addItem(it.getString("text"),it.optBoolean("done")) }
        box.addView(button("添加待办") { if (items.size < 64) addItem() else message("清单最多 64 项") })
        val inherit = toggle("使用日历默认提醒", !value.has("reminderMinutes"))
        val times = value.optJSONArray("reminderMinutes")
        val minutes = field("提前分钟，多个用逗号分隔，留空关闭", times?.let { a -> (0 until a.length()).joinToString(", "){ a.getInt(it).toString() } }.orEmpty())
        box.addView(minutes)
        fun showTimes() { minutes.visibility = if (inherit.isChecked) View.GONE else View.VISIBLE }
        showTimes(); inherit.setOnCheckedChangeListener { _, _ -> showTimes() }
        form("事件详细设置", box, "应用") { dlg ->
            val list = items.map {
                val name = it.second.text.toString().trim()
                require(name.isNotEmpty() && name.codePointCount(0,name.length) <= 256) { "清单每项请填写 1 至 256 字" }
                obj("text" to name, "done" to it.first.isChecked)
            }
            val newValue = obj(
                "location" to location.text.toString().trim().ifEmpty { null },
                "url" to url.text.toString().trim().ifEmpty { null },
                "notes" to notes.text.toString().trim().ifEmpty { null },
                "labelId" to labelId.ifBlank { null },
                "countdown" to true.takeIf { count.isChecked }, "pinned" to true.takeIf { pin.isChecked },
                "checklist" to JSONArray(list).takeIf { list.isNotEmpty() },
            )
            if (!inherit.isChecked) {
                val sorted = minutes.text.toString().trim().split(Regex("[,，\\s]+")).filter(String::isNotEmpty)
                    .map { it.toIntOrNull() ?: error("提醒须使用整数分钟") }.sorted()
                newValue.put("reminderMinutes",JSONArray(sorted))
            }
            checkPlannerFields(newValue)
            value = newValue
            modified = true
            tint?.let(labelColor)
            dlg.dismiss()
        }
        Unit
    }
}
