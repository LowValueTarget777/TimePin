package org.timepin.app

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

data class Turn(
    val text: String,
    val proposal: JSONObject? = null,
    val confirmation: String = "",
    val changed: Boolean = false,
    val target: String = "",
    val action: ActionConfirmation? = null,
    val preview: String = "",
)

class Assistant(private val ctx: Context, private val db: Store) {
    private fun hasCopy(b: Book, a: Account) =
        db.rows().book(b.id)?.let { it.origin == a.origin && it.user == a.user } == true

    private fun shared(b: Book): Account {
        val a = Account.read(ctx) ?: error("请先登录实例")
        require(b.origin == a.origin && b.user == a.user && b.publication.isEmpty()) {
            "请选择已同步的实例日历"
        }
        if (hasCopy(b, a) && db.rows().head(b.id) != null) {
            Sync(ctx, db, a).syncBook(b.id)
            require(db.rows().head(b.id) == null) { "请先处理待同步的修改" }
        }
        return a
    }

    fun chat(b: Book, text: String, history: JSONArray, personal: Boolean): Turn =
        chat(listOf(b), text, history, personal)

    fun chat(books: List<Book>, text: String, history: JSONArray, personal: Boolean,
             stream: ChatStream = ChatStream(), operationId: String = uid()): Turn {
        require(books.isNotEmpty()) { "请至少选择一本日历" }
        val first = books.first()
        val ids = books.map { it.id }
        val multi = ids.size > 1
        val session = Account.read(ctx)
        fun checkScope() {
            require(Account.read(ctx) == session) { "账号已切换，请重新发送" }
            if (personal) {
                val available = db.accountBooks(ctx).associateBy { it.id }
                require(books.all { available[it.id]?.role == it.role && it.role != "none" }) { "日历权限已改变，请重新选择" }
            }
            check(!stream.cancelled) { "已停止接收回复" }
        }
        checkScope()
        require(text.isNotBlank())
        val zone = ZoneId.systemDefault().id
        if (!personal) {
            val a = shared(first)
            require(books.all { it.origin == a.origin && it.user == a.user && it.publication.isEmpty() }) { "服务器模型仅可操作已连接日历" }
            // Pull only calendars with pending local edits before a remote operation.
            for (b in books.drop(1)) if (db.rows().head(b.id) != null) shared(b)
            val payload = obj("operationId" to operationId, "zone" to zone, "message" to text,
                "history" to history, "confirmWrites" to true)
            if (multi) payload.put("calendarIds",JSONArray(books.map { it.serverId }))
            else payload.put("calendarId",first.serverId)
            val r = try {
                a.api("ai/chat",payload,stream)
            } catch (e: HttpFailure) {
                if (e.status == 400) error("请求未被接受，请检查输入。旧服务器需升级至 0.22 或切换个人模型。")
                throw e
            }
            checkScope()
            r.optJSONObject("result")?.let(::requireOk)
            val pending = r.optString("status") == "confirmation"
            val proposal = r.optJSONObject("proposal")
            val remoteTarget = proposal?.optString("calendarId")?.takeIf { it.isNotBlank() }
                ?: proposal?.optString("target")?.takeIf { it.isNotBlank() } ?: first.serverId
            val book = books.single { it.serverId == remoteTarget }
            val target = book.id
            val prompt = if (pending && proposal != null && proposal.optString("op") in setOf("automation.save", "automation.delete")) {
                val snapshot = a.api("workspace", obj("op" to "automation.list", "calendarId" to remoteTarget))
                require(Account.read(ctx) == a) { "账号已切换，请重新查看规则" }
                automationConfirmation(book, proposal.getString("op"), proposal, snapshot)
            } else if (pending && proposal != null && teamCommand(proposal.optString("op"))) {
                teamConfirmation(book, proposal.getString("op"), proposal, books, true)
            } else if (pending && proposal != null && proposal.optString("op") in setOf("subscription.refresh","subscription.delete")) {
                val snapshot = a.api("workspace", obj("op" to "subscription.list", "calendarId" to remoteTarget))
                require(Account.read(ctx) == a) { "账号已切换，请重新查看订阅" }
                subscriptionPrompt(book, proposal.getString("op"), proposal, snapshot)
            } else r.optString("text")
            if (!pending && !multi && r.optString("op").isNotEmpty() && hasCopy(first, a)) Sync(ctx, db, a).syncBook(first.id)
            val preview = if (pending && proposal != null) eventReview(db, book, proposal, a) else ""
            return Turn(prompt, proposal, if (pending) operationId else "", !pending,target, preview = preview)
        }
        val cfg = Vault(ctx).get("model") ?: error("请在设置中填写自配模型")
        val preference = AssistantMemory.prompt(ctx, session, stream)
        checkScope()
        val messages =
            JSONArray()
                .put(
                    obj(
                        "role" to "system",
                        "content" to
                            "你是 TimePin 排班助手。当前日期 " +
                                LocalDate.now() +
                                "，时区 " +
                                zone +
                                "，日历 " +
                                JSONArray(books.map { obj("id" to it.id,"name" to it.name,"role" to it.role) }) +
                                "。event_query 省略 calendarId 即查询全部选中日历。其他操作指定目标，目标不明时先问用户" +
                                "。先查询真实事件，按用户要求调用工具。写操作会展示给用户确认。" +
                                "如果有自动提醒工具，先调用 automation_list 核对规则及目标，再用 automation_save 提案。" +
                                "默认目标为 inbox，只有用户明确指定外部目标才可选用。未确认的提案不得声称已执行。" +
                                "遇到‘它’或‘刚才那条’时结合最近的对话并核对最新版本，有歧义先询问。" + preference,
                    )
                )
        for (h in history.objects()) messages.put(h)
        messages.put(obj("role" to "user", "content" to text))
        fun expand(s: JSONObject): JSONObject {
            if (s.has("\$ref"))
                return expand(
                    Contract.defs.getJSONObject(s.getString("\$ref").substringAfterLast('/'))
                )
            val copy = JSONObject()
            for (k in s.keys()) when (val v = s.get(k)) {
                is JSONObject -> copy.put(k, expand(v))
                is JSONArray ->
                    copy.put(
                        k,
                        JSONArray(
                            (0 until v.length()).map { i ->
                                val x = v.get(i)
                                if (x is JSONObject) expand(x) else x
                            }
                        ),
                    )
                else -> copy.put(k, v)
            }
            return copy
        }
        val names =
            listOf("event.query", "event.get", "event.create", "event.replace", "event.delete")

        val tools = JSONArray()
        for (name in names) {
            if (books.all { it.role == "reader" } && name !in listOf("event.query", "event.get")) continue
            val schema = expand(Contract.defs.getJSONObject("op." + name))
            val hidden = mutableSetOf("v", "op", "operationId", "calendarId")
            if (name == "event.create") hidden.add("eventId")
            for (k in hidden) schema.getJSONObject("properties").remove(k)
            schema.put(
                "required",
                JSONArray(schema.array("required").strings().filterNot { it in hidden }),
            )
            if (multi) {
                schema.getJSONObject("properties").put("calendarId",obj("type" to "string","enum" to JSONArray(ids)))
                if (name!="event.query") schema.getJSONArray("required").put("calendarId")
            }
            schema.remove("x-timepin")
            tools.put(
                obj(
                    "type" to "function",
                    "function" to
                        obj(
                            "name" to name.replace('.', '_'),
                            "description" to (schema.remove("description") ?: name),
                            "parameters" to schema,
                        ),
                )
            )
        }
        val device = DeviceCommands(ctx)
        val includeGlobal = db.accountBooks(ctx).filter { it.role!="none" }.all {it.id in ids}
        val listedCalendars = mutableMapOf<Triple<String,String,String>,String>()
        val listedEvents = mutableMapOf<Triple<String,String,Long>,JSONObject>()
        for (name in device.schemas.keys()) {
            // File contents and subscription URLs stay in the document picker and
            // the explicit subscription form, outside the personal model context.
            if (name.startsWith("memory.") || name.startsWith("ics.") || name == "subscription.add") continue
            if (name.startsWith("widgets.") || name.startsWith("sync.") || name.startsWith("drafts.") || name.startsWith("updates.")) continue
            if (!includeGlobal && (name.startsWith("reminders.") || name.startsWith("system."))) continue
            val schema = expand(device.schemas.getJSONObject(name))
            if (name == "calendar.trash" || name == "calendar.restore") {
                if (!includeGlobal) continue
                if (session == null) schema.getJSONObject("properties").getJSONObject("scope")
                    .put("enum", JSONArray().put("local"))
                schema.getJSONObject("properties").remove("operationId")
                schema.put("required", JSONArray(schema.array("required").strings().filterNot { it == "operationId" }))
            }
            if(device.plannerTools.has(name)) {
                val candidates=books.filter { plannerAllowed(it,name) }.map { it.id }
                if(candidates.isEmpty()) continue
                schema.getJSONObject("properties").remove("operationId")
                val required=schema.array("required").strings().filterNot { it=="operationId" || !multi && it=="calendarId" }
                schema.put("required",JSONArray(required))
                schema.getJSONObject("properties").getJSONObject("calendarId").put("enum",JSONArray(candidates))
            }
            if (name=="calendar.delete") {
                val managers=books.filter {it.role=="manager"}.map {it.id}
                if(managers.isEmpty()) continue
                schema.getJSONObject("properties").remove("operationId")
                schema.getJSONObject("properties").getJSONObject("calendarId").put("enum",JSONArray(managers))
                schema.put("required",JSONArray().put("calendarId"))
            }
            tools.put(
                obj(
                    "type" to "function",
                    "function" to
                        obj(
                            "name" to name.replace('.', '_'),
                            "description" to schema.remove("description"),
                            "parameters" to schema,
                        ),
                )
            )
        }
        fun groupedQuery(call: JSONObject): String {
            val fn = call.getJSONObject("function")
            val cmd = JSONObject(fn.getString("arguments")).put("v", 1).put("op", "event.query")
            val targets = if (cmd.has("calendarId")) {
                val id = cmd.getString("calendarId")
                listOf(books.find { it.id == id } ?: error("目标不在所选日历范围"))
            } else books
            val groups = JSONArray()
            var length = 0
            for (book in targets) {
                val query = cmd.copyJson().put("calendarId", book.id)
                Contract.command(query)
                val result = requireOk(Commands(db).run(book, query))
                val group = obj("calendarId" to book.id, "name" to book.name, "result" to result)
                length += group.toString().length
                if (length > 24000) return "结果太多，请缩小日期范围"
                groups.put(group)
            }
            return groups.toString()
        }
        repeat(5) {
            checkScope()
            val r =
                request(
                        cfg.getString("url"),
                        "/chat/completions",
                        obj(
                            "model" to cfg.getString("name"),
                            "messages" to messages,
                            "tools" to tools,
                            "stream" to true,
                        ),
                        bearer = cfg.optString("key"), stream = stream,
                    )
                    .body
            checkScope()
            val message = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val calls = message.array("tool_calls").objects()
            val answer = if (message.isNull("content")) "" else message.optString("content")
            if (calls.isEmpty()) return Turn(answer)
            if (multi && calls.all { it.getJSONObject("function").getString("name") == "event_query" }) {
                messages.put(message)
                var length = 0
                for (call in calls) {
                    val result = groupedQuery(call)
                    length += result.length
                    require(length <= 24000) { "结果太多，请缩小日期范围" }
                    messages.put(obj("role" to "tool", "tool_call_id" to call.getString("id"), "content" to result))
                }
                return@repeat
            }
            require(calls.size == 1) { "请让助手一次执行一个操作" }
            messages.put(message)
            val call = calls.single()
            val fn = call.getJSONObject("function")
            val op = fn.getString("name").replace('_', '.')
            if (device.schemas.has(op)) {
                require(tools.objects().any { it.getJSONObject("function").getString("name") == fn.getString("name") })
                val args = JSONObject(fn.getString("arguments"))
                if (op == "calendar.trash" || op == "calendar.restore") {
                    require(includeGlobal && Account.read(ctx) == session &&
                        db.accountBooks(ctx).filter { it.role != "none" }.all { it.id in ids }) { "请全选日历后重试" }
                    val scope = args.getString("scope")
                    require(scope == "local" || session != null)
                    if (op == "calendar.restore") args.put("operationId", operationId)
                    Contract.check(device.schemas.getJSONObject(op), args)
                    if (op == "calendar.restore") {
                        val title = listedCalendars[Triple(scope, args.getString("target"), args.getString("revision"))]
                            ?: error("请先让助手查看回收站，再选择要恢复的日历")
                        val source = if (scope == "local") "本机" else "服务器"
                        return Turn("恢复${source}日历「$title」和其中的日程？原共享授权、邀请和链接不会恢复。",
                            obj("device" to op, "args" to args, "selection" to JSONArray(ids),
                                "session" to recoverySession(session)), target = first.id)
                    }
                    val result = device.run(op, args)
                    for (row in result.array("items").objects()) {
                        listedCalendars[Triple(scope, row.getString("id"), row.getString("revision"))] = row.getString("name")
                    }
                    messages.put(obj("role" to "tool","tool_call_id" to call.getString("id"),"content" to result.toString()))
                    return@repeat
                }
                if(device.plannerTools.has(op)) {
                    if (!multi && !args.has("calendarId")) args.put("calendarId",first.id)
                    val target=books.find { it.id==args.optString("calendarId") && plannerAllowed(it,op) }
                        ?: error("目标不在当前授权的日历范围")
                    if (!device.readOnly(op)) args.put("operationId",operationId)
                    Contract.check(device.schemas.getJSONObject(op),args)
                    val prompt = if (op == "event.restore") {
                        val item = listedEvents[Triple(target.id, args.getString("eventId"), args.getLong("revision"))]
                        require(item != null && item.getLong("baseVersion") == args.getLong("baseVersion")) { "请先查询日程的当前历史版本" }
                        val old = item.getJSONObject("record")
                        "在「${target.name}」恢复「${old.getJSONObject("event").getString("title")}」的版本 ${old.getLong("version")}？"
                    } else if (op == "automation.save" || op == "automation.delete") {
                        val snapshot = device.run("automation.list", obj("calendarId" to target.id))
                        automationConfirmation(target, op, args, snapshot)
                    } else if (teamCommand(op)) {
                        teamConfirmation(target, op, args, books, false)
                    } else if (op == "subscription.refresh" || op == "subscription.delete") {
                        val snapshot = device.run("subscription.list", obj("calendarId" to target.id))
                        subscriptionPrompt(target, op, args, snapshot)
                    } else "请核对「"+target.name+"」的操作"
                    if (!device.readOnly(op)) return Turn(prompt,
                        obj("device" to op,"args" to args,"origin" to target.origin,"user" to target.user),target=target.id)
                    val response = device.run(op,args)
                    if (op == "collab.members") {
                        response.put("calendarIds", JSONArray(response.array("calendarIds").strings().filter { it in ids }))
                    }
                    if (op == "event.history" || op == "event.trash") {
                        for (row in response.array("items").objects()) {
                            listedEvents[Triple(target.id, row.getJSONObject("record").getString("id"), row.getLong("seq"))] = row
                        }
                    }
                    val result=response.toString()
                    messages.put(obj("role" to "tool","tool_call_id" to call.getString("id"),"content" to
                        if(result.length<=36000) result else "结果较多，请缩小搜索条件"))
                    return@repeat
                }
                require(includeGlobal || (!op.startsWith("reminders.") && !op.startsWith("system.")))
                if (op=="calendar.delete") {
                    require(args.getString("calendarId") in ids)
                    args.put("operationId",operationId)
                }
                Contract.check(device.schemas.getJSONObject(op), args)
                if (!device.readOnly(op)) {
                    val target = books.find { it.id == args.optString("calendarId") }
                    val prompt = target?.let { "请核对「" + it.name + "」的改动" } ?: answer.ifBlank { "请核对设备操作" }
                    return Turn(prompt, obj("device" to op, "args" to args), target = target?.id.orEmpty())
                }
                messages.put(
                    obj(
                        "role" to "tool",
                        "tool_call_id" to call.getString("id"),
                        "content" to device.run(op, args).toString(),
                    )
                )
                return@repeat
            }
            require(op in names)
            val cmd = JSONObject(fn.getString("arguments")).put("v",1).put("op",op)
            if (multi && !cmd.has("calendarId")) return Turn("要操作哪本日历？请告诉我日历名称。")
            val id=cmd.optString("calendarId", first.id)
            val b=books.find { it.id==id } ?: error("目标不在所选日历范围")
            cmd.put("calendarId",id)
            if (op == "event.create") cmd.put("eventId", uid())
            if (op !in listOf("event.query", "event.get", "import.undoPreview"))
                cmd.put("operationId", uid())
            Contract.command(cmd)
            if (op !in listOf("event.query", "event.get", "import.preview", "import.undoPreview"))
                return Turn("请核对「" + b.name + "」的改动", cmd, target=b.id, preview=eventReview(db,b,cmd))
            val current = db.rows().book(b.id) ?: error("日历不存在")
            val body = Commands(db).run(current, cmd).toString()
            messages.put(
                obj(
                    "role" to "tool",
                    "tool_call_id" to call.getString("id"),
                    "content" to if (body.length < 90000) body else "结果太多，请缩小日期范围",
                )
            )
        }
        error("查询轮数已达上限，请缩小改班范围")
    }

    fun confirm(book: Book, t: Turn): String {
        if (t.confirmation.isNotEmpty()) {
            val a = shared(book)
            val reply = a.api("ai/confirm", obj("operationId" to t.confirmation))
            if (hasCopy(book, a)) Sync(ctx, db, a).syncBook(book.id)
            reply.optJSONObject("result")?.let(::requireOk)
            return reply.optString("text", "已确认")
        }
        t.proposal
            ?.optString("device")
            ?.takeIf { it.isNotBlank() }
            ?.let { name ->
                require(!name.startsWith("memory.")) { "请在偏好记忆中亲自查看和保存" }
                if (name == "calendar.restore") {
                    val ids = t.proposal.getJSONArray("selection").strings().toSet()
                    require(ids.isNotEmpty() && book.id in ids &&
                        t.proposal.getString("session") == recoverySession(Account.read(ctx)) &&
                        db.accountBooks(ctx).filter { it.role != "none" }.map { it.id }.toSet() == ids) {
                        "账号或日历已变化，请重新查看回收站"
                    }
                }
                if (t.proposal.has("origin")) {
                    val target=db.accountBooks(ctx).singleOrNull { it.id==book.id && it.role!="none" }
                    require(target!=null && target.origin==t.proposal.getString("origin") &&
                        target.user==t.proposal.getString("user") && target.id==t.proposal.getJSONObject("args").getString("calendarId") &&
                        plannerAllowed(target,name)) { "账号或日历权限已变化" }
                }
                val result = DeviceCommands(ctx).run(name, t.proposal.getJSONObject("args"))
                return "已执行 " + name + " · " + result
            }
        val b = db.accountBooks(ctx).find { it.id == book.id && it.role!="none" } ?: error("日历不可用")
        val reply = requireOk(Commands(db).run(b, t.proposal!!))
        Widgets.refresh(ctx, setOf(b.id))
        return "已执行 " + t.proposal.getString("op") + " · " + reply.getString("code")
    }
}

private fun recoverySession(account: Account?) =
    account?.let { hash(it.origin, it.user, it.cookie) } ?: "local"

private fun plannerAllowed(b:Book,op:String):Boolean {
    if (op.startsWith("ics.") || op == "subscription.add") return false
    if (op.startsWith("subscription.")) return op in setOf("subscription.list", "subscription.refresh", "subscription.delete") &&
        b.origin.isNotEmpty() && b.publication.isEmpty() && b.role !in setOf("none","reader")
    if (teamCommand(op)) return b.origin.isNotEmpty() && b.publication.isEmpty() && b.role != "none" &&
        (op != "swap.request" || b.role != "reader")
    if (op.startsWith("automation.")) return b.origin.isNotEmpty() && b.publication.isEmpty() && b.role != "none"
    if((op.startsWith("thread.") || op in setOf("event.attend","activity.list")) && (b.origin.isEmpty() || b.publication.isNotEmpty())) return false
    return when(op) {
        "event.history","event.trash","event.restore" -> b.role in setOf("editor","manager","contributor") && b.publication.isEmpty()
        "label.save","label.delete","shift.save","shift.delete" -> b.role in setOf("editor","manager")
        "event.copy","event.split","memo.save","memo.delete","memo.schedule" -> b.role !in setOf("none","reader")
        else -> b.role!="none"
    }
}

private fun subscriptionPrompt(book: Book, op: String, args: JSONObject, snapshot: JSONObject): String {
    val source = snapshot.getJSONArray("items").objects().find { it.getString("id") == args.getString("id") }
    require(source != null && source.getLong("version") == args.getLong("baseVersion")) { "订阅已变化，请先刷新列表" }
    val label = "「${book.name}」中的订阅「${source.getString("name")}」"
    return if (op == "subscription.refresh") "请求服务器刷新$label？已导入的日程不会因来源漏项被删除。"
        else "取消$label？已导入的日程会保留。"
}
