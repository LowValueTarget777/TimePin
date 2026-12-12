package org.timepin.app

import android.view.View
import java.time.LocalDate
import org.json.JSONObject

private fun eventLabel(event: JSONObject): String {
    val span = event.getJSONObject("span")
    val start = span.getString("start")
    val end = span.getString("end")
    val time = if (span.getString("kind") == "date") {
        val last = LocalDate.parse(end).minusDays(1).toString()
        if (start == last) "$start 全天" else "$start 至 $last 全天"
    } else start.replace('T',' ') + " 至 " + end.replace('T',' ') + " " + span.optString("zone")
    return "「" + event.getString("title") + "」\n" + time
}

/** Read the selected source only. This preview does not enter the model's conversation history. */
internal fun eventReview(db: Store, book: Book, cmd: JSONObject, session: Account? = null): String {
    val op = cmd.optString("op")
    if (op !in setOf("event.create", "event.replace", "event.delete")) return ""
    val id = cmd.getString("eventId")
    val next = cmd.optJSONObject("event")
    if (op == "event.create") return "新增日程\n" + eventLabel(requireNotNull(next))
    val record = if (session != null) {
        require(cmd.getString("calendarId") == book.serverId)
        requireOk(session.api("commands", obj("v" to 1, "op" to "event.get", "calendarId" to book.serverId,
            "eventId" to id))).getJSONObject("record")
    } else {
        require(cmd.getString("calendarId") == book.id)
        JSONObject(db.rows().entry(book.id, id)?.json ?: error("找不到日程，请先查询"))
    }
    require(record.getLong("version") == cmd.getLong("baseVersion") && !record.optBoolean("deleted")) {
        "日程已变化，请先重新查询"
    }
    val old = record.getJSONObject("event")
    if (op == "event.delete") return "将删除日程\n" + eventLabel(old)
    requireNotNull(next)
    return buildString {
        append("修改前\n").append(eventLabel(old)).append("\n\n修改后\n").append(eventLabel(next))
        val fields = mapOf("location" to "地点", "notes" to "备注", "color" to "颜色", "url" to "链接",
            "participants" to "参与人", "reminderMinutes" to "提醒", "shift" to "班次",
            "repeat" to "重复", "exceptions" to "例外", "checklist" to "清单")
        for ((field, label) in fields) {
            val before = old.opt(field)
            val after = next.opt(field)
            if (canonical(before) != canonical(after)) {
                append("\n").append(label).append("　").append(before ?: "无").append(" → ").append(after ?: "无")
            }
        }
    }
}

internal fun MainActivity.reviewAssistantTurn(turn: Turn, target: Book?, key: String, session: Account?) {
    val box = padded()
    box.addView(text(turn.text, 16, ink))
    val proposal = turn.proposal
    if (proposal != null) {
        if (turn.preview.isNotEmpty()) box.addView(text(turn.preview, 15, ink).apply { setPadding(0, dp(16), 0, dp(6)) })
        val details = text(proposal.toString(2), 13, muted)
        if (turn.preview.isNotEmpty()) {
            details.visibility = View.GONE
            box.addView(button("查看操作参数") {}.apply {
                setOnClickListener {
                    val show = details.visibility == View.GONE
                    details.visibility = if (show) View.VISIBLE else View.GONE
                    text = if (show) "收起操作参数" else "查看操作参数"
                }
            })
        }
        box.addView(details)
    }
    form("核对日历操作", box, "确认执行") { dialog ->
        require(key == historyKey && session == Account.read(this) && !modelBusy) { "账号或范围已改变，请重新发送" }
        dialog.getButton(-1).isEnabled = false
        dialog.getButton(-2).isEnabled = false
        dialog.setCancelable(false)
        work(Store.net, {
            runCatching {
                require(session == Account.read(this)) { "账号已切换" }
                if (turn.action != null) ActionAssistant(this, db).confirm(turn)
                else Assistant(this, db).confirm(requireNotNull(target), turn)
            }
        }) { result ->
            if (key != historyKey || session != Account.read(this)) {
                dialog.dismiss()
                reload()
                return@work
            }
            result.onFailure {
                message(it.message ?: "操作失败")
                dialog.getButton(-1).isEnabled = true
                dialog.getButton(-2).isEnabled = true
                dialog.setCancelable(true)
            }.onSuccess {
                dialog.dismiss()
                conversation += it + "\n"
                refreshChatBooks = true
                val op = proposal?.optString("op")
                if (proposal != null && target != null && op in setOf("event.create", "event.replace", "event.delete")) {
                    val id = proposal.getString("eventId")
                    if (op != "event.create" && books.any { b -> b.id == target.id })
                        chatRecovery = target to id
                    history.optJSONObject(history.length() - 1)?.put("content",
                        "本人已确认并执行 $op，calendarId=" + proposal.getString("calendarId") +
                            "，eventId=$id。再次操作时先查最新版本。")
                }
                reload()
                if (turn.action == null) autoSync()
            }
        }
    }
}
