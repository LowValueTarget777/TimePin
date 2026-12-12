package org.timepin.app

import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal fun teamCommand(op: String) = op.startsWith("poll.") || op.startsWith("swap.") ||
    op.startsWith("availability.") || op in setOf("collab.members", "event.readers", "event.ack")

internal fun teamConfirmation(book: Book, op: String, args: JSONObject, selection: List<Book>, remote: Boolean): String {
    val label = "「${book.name}」"
    return when (op) {
        "availability.share" -> {
            val sources = args.getJSONArray("calendarIds").strings().map { id ->
                val source = selection.singleOrNull { (if (remote) it.serverId else it.id) == id &&
                    it.origin == book.origin && it.user == book.user && it.publication.isEmpty() }
                requireNotNull(source) { "忙闲来源超出选中的日历" }.name
            }
            if (sources.isEmpty()) "停止向$label 的成员共享忙闲？"
            else "将$label 的忙闲来源替换为「${sources.joinToString("、")}」？成员只能查询共同空闲时段。"
        }
        "poll.create" -> "在$label 发起日期投票「${args.getString("title")}」？"
        "poll.vote" -> "更新你在$label 的投票？"
        "poll.close" -> "结束$label 的投票？结束后无法再投票。"
        "event.ack" -> "向$label 的成员标明你已读此版本的日程？"
        "swap.request" -> "在$label 申请换班？对方同意后只交换双方参与人。"
        "swap.respond" -> when (args.getString("decision")) {
            "accept" -> "同意$label 的换班申请并交换双方参与人？"
            "decline" -> "拒绝$label 的换班申请？"
            else -> "取消$label 的换班申请？"
        }
        else -> "请核对$label 的协作操作"
    }
}

private fun JSONObject.members() = getJSONArray("items").objects().associate { it.getString("id") to it.getString("name") }

internal fun PlannerScreen.pickMember(book: Book, done: (String, String) -> Unit) {
    call(book, "collab.members") { result ->
        val people = result.members().entries.toList()
        app.calendarDialog().setTitle("选择成员").setItems(people.map { it.value }.toTypedArray()) { _, i ->
            done(people[i].key, people[i].value)
        }.show()
    }
}

internal fun PlannerScreen.pickParticipants(book: Book, selected: Set<String>, done: (Set<String>) -> Unit) {
    call(book, "collab.members") { result ->
        val people = result.members().toMutableMap()
        // Preserve earlier participants who are no longer members unless explicitly removed.
        for (id in selected) people.putIfAbsent(id, "原参与人 · $id")
        app.checklist("选择参与人", "参与人可按自己的安排筛选这条日程。", people, selected, 512, "应用", done)
    }
}

private fun MainActivity.checklist(title: String, help: String, options: Map<String, String>,
    selected: Set<String>, limit: Int, action: String, done: (Set<String>) -> Unit) {
    val box = padded()
    box.addView(text(help, 14, muted))
    val fields = options.mapValues { (id, label) ->
        CheckBox(this).apply {
            text = label
            isChecked = id in selected
            setTextColor(ink)
            box.addView(this)
        }
    }
    form(title, box, action) { dlg ->
        val chosen = fields.filterValues { it.isChecked }.keys
        require(chosen.size <= limit) { "最多选择 $limit 项" }
        dlg.dismiss()
        done(chosen)
    }
}

internal class TeamScreen(private val planner: PlannerScreen) {
    private val app = planner.app

    private fun calendars(): List<Book> {
        val a = Account.read(app) ?: return emptyList()
        return app.books.filter { it.role != "none" && it.user == a.user && it.origin == a.origin && it.publication.isEmpty() }
    }

    fun choose(done: (Book) -> Unit = ::open) {
        val books = calendars()
        when (books.size) {
            0 -> app.message("请先登录服务器并完成日历同步")
            1 -> done(books.first())
            else -> app.calendarDialog().setTitle("选择协作日历").setItems(books.map { it.name }.toTypedArray()) { _, i ->
                done(books[i])
            }.show()
        }
    }

    fun open(book: Book) {
        planner.call(book, "collab.members") { result ->
            with(app) {
                detailSheet("协作中心") { box, dlg ->
                    val names = result.members()
                    val sources = result.array("calendarIds").strings().toSet()
                    box.addView(medium(book.name + " · ${names.size} 位成员", 16))
                    box.addView(settingRow("共享忙闲", R.drawable.ic_people, green,
                        if (sources.isEmpty()) "未开启" else "${sources.size} 本") {
                        checklist("共享忙闲", "允许「${book.name}」成员查询共同空闲时段。不会显示你的日程内容。取消全部勾选即可关闭。",
                            calendars().associate { it.id to it.name }, sources, 20, "保存共享") { ids ->
                            planner.call(book, "availability.share", obj("calendarIds" to JSONArray(ids),
                                "baseVersion" to result.getLong("version")), true) { dlg.dismiss(); open(book) }
                        }
                    })
                    box.addView(settingRow("共同空闲", R.drawable.ic_clock, green) { available(book) })
                    box.addView(settingRow("日期投票", R.drawable.ic_calendar, green) { polls(book, names) })
                    box.addView(settingRow("换班申请", R.drawable.ic_sync, green) { swaps(book, names) })
                    box.addView(text("在工作班次的「讨论、参与和复制」中可申请换班。已读确认也在日程内。", 13, muted))
                }
            }
        }
    }

    private fun MainActivity.dateButton(initial: LocalDate): TextView {
        val pick = button(initial.toString()) {}
        pick.setOnClickListener {
            val d = LocalDate.parse(pick.text)
            calendarDateDialog(this, { _, y, m, n -> pick.text = LocalDate.of(y, m+1, n).toString() },
                d.year, d.monthValue - 1, d.dayOfMonth).show()
        }
        return pick
    }

    private fun available(book: Book) {
        planner.call(book, "collab.members") { result ->
            with(app) {
                val people = result.getJSONArray("items").objects().filter { it.optBoolean("sharing") }
                if (people.isEmpty()) return@call message("还没有成员共享忙闲，请先开启共享")
                val box = padded()
                val date = dateButton(day)
                box.addView(date)
                val zones = (listOf(ZoneId.systemDefault().id, "Asia/Shanghai", "UTC") + ZoneId.getAvailableZoneIds().sorted()).distinct()
                val zone = calendarSpinner().apply {
                    contentDescription = "查询时区"
                    adapter = ArrayAdapter(app, android.R.layout.simple_spinner_dropdown_item, zones)
                }
                box.addView(zone)
                box.addView(text("已共享忙闲的成员 · 最多选择 20 人", 13, muted))
                val fields = people.mapIndexed { index, person ->
                    person.getString("id") to CheckBox(app).apply {
                        text = person.getString("name")
                        isChecked = index < 20
                        setTextColor(ink)
                        box.addView(this)
                    }
                }
                form("共同空闲", box, "查询空闲") { _ ->
                    val ids = fields.filter { it.second.isChecked }.map { it.first }
                    require(ids.size in 1..20) { "请选择 1 至 20 位成员" }
                    val timeZone = zone.selectedItem.toString()
                    val dateText = date.text.toString()
                    planner.call(book, "availability.query", obj("memberIds" to JSONArray(ids), "timeZone" to timeZone, "date" to dateText)) { response ->
                        val slots = response.getJSONArray("slots").objects()
                        detailSheet("共同空闲时段") { out, _ ->
                            out.addView(text("$dateText · $timeZone · ${ids.size} 人", 14, muted))
                            if (slots.isEmpty()) out.addView(text("当天没有共同空闲的半小时段"))
                            for (slot in slots) out.addView(medium(slot.getString("start") + " – " + slot.getString("end"), 17, green))
                        }
                    }
                }
            }
        }
    }

    private fun pages(book: Book, title: String, op: String,
        header: (LinearLayout, () -> Unit) -> Unit = { _, _ -> },
        render: (LinearLayout, JSONObject, () -> Unit) -> Unit) = with(app) {
        detailSheet(title) { box, dlg ->
            val body = column()
            var generation = 0
            fun load(before: Long?) {
                val token = ++generation
                planner.call(book, op, obj("before" to before)) { result ->
                    if (!dlg.isShowing || token != generation) return@call
                    val items = result.getJSONArray("items").objects()
                    if (before == null) {
                        body.removeAllViews()
                        if (items.isEmpty()) body.addView(text("暂无记录", 14, muted))
                    }
                    for (item in items) {
                        val panelCard = column().apply {
                            background = shape(blend(panel, green, .06f), 14)
                            setPadding(dp(12), dp(10), dp(12), dp(8))
                        }
                        render(panelCard, item) { load(null) }
                        body.addView(panelCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                    }
                    if (result.optBoolean("more")) {
                        val more = button("加载更多") {}
                        more.setOnClickListener { body.removeView(more); load(result.getLong("nextBefore")) }
                        body.addView(more)
                    }
                }
            }
            header(box) { load(null) }
            box.addView(body)
            load(null)
        }
    }

    private fun polls(book: Book, people: Map<String, String>) = with(app) {
        pages(book, "日期投票", "poll.list", { box, reload ->
            box.addView(button("发起投票") {
                planner.dates(emptySet(), day, "选择 2 至 16 个日期", 16, "下一步") { dates ->
                    if (dates.size < 2) return@dates message("请至少选两个不同日期")
                    val body = padded()
                    val title = field("投票标题").apply { contentDescription = "投票标题" }
                    body.addView(title)
                    body.addView(text(dates.joinToString("、"), 14, muted))
                    form("发起投票", body, "发布投票") { dlg ->
                        val name = title.text.toString().trim()
                        require(name.isNotEmpty()) { "请填写标题" }
                        planner.call(book, "poll.create", obj("title" to name,
                            "dates" to JSONArray(dates.sorted().map { it.toString() })), true) {
                            dlg.dismiss(); reload()
                        }
                    }
                }
            })
        }) { box, poll, reload ->
            val id = poll.getString("id")
            val owner = poll.getString("creatorId")
            val closed = poll.getBoolean("closed")
            box.addView(medium(poll.getString("title"), 17))
            box.addView(text((people[owner] ?: owner) + if (closed) " · 已结束" else " · 投票中", 13, muted))
            val dates = poll.getJSONArray("dates").strings()
            val votes = poll.array("votes").objects().associate { it.getString("userId") to it.array("dates").strings().toSet() }
            for (date in dates) {
                val who = votes.filterValues { date in it }.keys
                box.addView(text("$date · ${who.size} 票  " + who.joinToString("、") { people[it] ?: it }, 14))
            }
            if (!closed) {
                box.addView(button("选择方便的日期") {
                    checklist("我的投票", "可多选。取消全部勾选可撤票。", dates.associateWith { it },
                        votes[book.user].orEmpty(), 16, "提交投票") { chosen ->
                        planner.call(book, "poll.vote", obj("id" to id, "dates" to JSONArray(chosen)), true) { reload() }
                    }
                })
                if (owner == book.user) box.addView(button("结束投票") {
                    calendarDialog().setMessage("结束「${poll.getString("title")}」后将不能再投票。")
                        .setNegativeButton("取消", null).setPositiveButton("确认结束") { _, _ ->
                            planner.call(book, "poll.close", obj("id" to id, "baseVersion" to poll.getLong("version")), true) { reload() }
                        }.show()
                })
            }
        }
    }

    private fun swaps(book: Book, people: Map<String, String>) = with(app) {
        pages(book, "换班申请", "swap.list") { box, item, reload ->
            val who = item.getString("requesterId")
            val other = item.getString("participantId")
            val pair = (people[who] ?: who) + " ⇄ " + (people[other] ?: other)
            val labels = item.optString("day") + " · " + item.optString("title") + "\n" +
                item.optString("otherDay") + " · " + item.optString("otherTitle")
            box.addView(medium(pair, 16))
            box.addView(text(labels, 14))
            val status = item.getString("status")
            if (status != "pending") box.addView(text(when (status) {
                "accepted" -> "已换班"
                "declined" -> "已拒绝"
                "canceled" -> "已取消"
                else -> "已失效"
            }, 14, muted))
            else {
                fun action(label: String, choice: String) {
                    box.addView(button(label) {
                        val note = if (choice == "accept") "\n确认后仅交换两条班次中的双方参与人。" else ""
                        calendarDialog().setTitle(label).setMessage("$pair\n$labels$note")
                            .setNegativeButton("返回", null).setPositiveButton("确认") { _, _ ->
                                planner.call(book, "swap.respond", obj("id" to item.getString("id"), "decision" to choice), true) {
                                    reload()
                                }
                            }.show()
                    })
                }
                if (who == book.user) action("取消申请", "cancel")
                if (other == book.user) {
                    action("同意换班", "accept")
                    action("拒绝换班", "decline")
                }
            }
        }
    }

    fun request(book: Book, record: JSONObject) {
        planner.call(book, "collab.members") { response ->
            val people = response.members()
            with(app) {
                val source = record.getJSONObject("event")
                val current = LocalDate.parse(source.getJSONObject("span").getString("start"))
                val except = source.array("participants").strings().toSet()
                val person = Account.read(app)
                detailSheet("申请换班") { box, dlg ->
                    val label = "$current · " + source.getString("title")
                    box.addView(medium("我的班次 · $label", 15))
                    box.addView(text("选择对方上班的日期。仅列出同一本日历中有其他参与人的非重复工作班次。", 13, muted))
                    val pick = dateButton(current)
                    box.addView(pick)
                    val choices = column()
                    box.addView(button("查找对方班次") {
                        val date = LocalDate.parse(pick.text)
                        planner.checked(person, false, {
                            db.agenda(listOf(book), date, date.plusDays(1), ZoneId.systemDefault()).filter { slot ->
                                slot.shift?.optString("kind") == "work" && book.user !in slot.participants &&
                                    slot.id != record.getString("id") && slot.participants.any { it in people && it !in except } &&
                                    db.rows().entry(book.id, slot.id)?.let { !JSONObject(it.json).getJSONObject("event").has("repeat") } == true
                            }
                        }) { matches ->
                            choices.removeAllViews()
                            if (matches.isEmpty()) choices.addView(text("没有符合条件的班次，请换一天或先同步。", 14, muted))
                            for (slot in matches) {
                                for (id in slot.participants.filter { it in people && it !in except }) {
                                    val other = "${people[id]} · $date · ${slot.title}"
                                    choices.addView(button(other) {
                                        calendarDialog().setTitle("确认申请换班")
                                            .setMessage("$label\n⇄ $other\n对方同意后仅交换参与人。")
                                            .setNegativeButton("取消", null).setPositiveButton("提交申请") { _, _ ->
                                                planner.call(book, "swap.request", obj("eventId" to record.getString("id"),
                                                    "baseVersion" to record.getLong("version"), "otherEventId" to slot.id,
                                                    "otherVersion" to slot.version, "participantId" to id), true) {
                                                    dlg.dismiss(); message("已申请，请在协作中心查看进度")
                                                }
                                            }.show()
                                    })
                                }
                            }
                        }
                    })
                    box.addView(choices)
                }
            }
        }
    }

    fun readers(book: Book, record: JSONObject) {
        val id = record.getString("id")
        planner.call(book, "event.readers", obj("eventId" to id)) { response ->
            with(app) {
                if (response.getLong("version") != record.getLong("version")) {
                    message("日程已变化，请同步后重新打开")
                    return@call
                }
                detailSheet("已读确认") { box, dlg ->
                    val members = response.getJSONArray("items").objects()
                    box.addView(medium(record.getJSONObject("event").getString("title"), 16))
                    box.addView(text("当前版本 · ${members.count { it.getBoolean("read") }} / ${members.size} 已确认", 14, muted))
                    if (members.none { it.getString("id") == book.user && it.getBoolean("read") }) {
                        box.addView(button("确认我已读") {
                            planner.call(book, "event.ack", obj("eventId" to id, "baseVersion" to record.getLong("version")), true) {
                                dlg.dismiss(); readers(book, record)
                            }
                        })
                    }
                    for (member in members) box.addView(text(member.getString("name") +
                        if (member.getBoolean("read")) " · 已读" else " · 待确认"))
                }
            }
        }
    }
}
