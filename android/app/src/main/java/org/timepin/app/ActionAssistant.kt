package org.timepin.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ActionConfirmation(val scope: String, val personal: Boolean, val origin: String,
    val user: String, val selected: Set<String>, val operationId: String)

/** Account proposals execute on the instance; device proposals always execute on the phone. */
class ActionAssistant(private val ctx: Context, private val db: Store) {
    private val device = DeviceCommands(ctx)
    private val phoneOps = listOf("widgets.update", "sync.run", "sync.resolve", "background.update", "updates.skip")
    private val accountOps = setOf("calendar.create", "group.create", "invite.accept")
    private val invitation = Regex("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])")

    private fun selectedBooks(ids: Set<String>): List<Book> {
        val books = db.accountBooks(ctx).filter { it.id in ids && it.role != "none" }
        require(ids.isNotEmpty() && books.size == ids.size) { "请重新选择可用的本机日历" }
        return books
    }

    private fun widgets(ids: Set<String>) =
        device.run("widgets.detail",JSONObject()).getJSONArray("widgets").objects().filter {
            it.getJSONArray("calendarIds").strings().all(ids::contains)
        }

    private fun phoneTools(): JSONArray = JSONArray(phoneOps.map { op ->
        val schema = device.schemas.getJSONObject(op).copyJson()
        schema.getJSONObject("properties").remove("operationId")
        schema.put("required",JSONArray(schema.array("required").strings().filterNot { it == "operationId" }))
        obj("type" to "function","function" to obj("name" to op.replace('.','_'),
            "description" to schema.remove("description"),"parameters" to schema))
    })

    fun chat(scope: String, ids: Set<String>, text: String, history: JSONArray, personal: Boolean,
             stream: ChatStream, operationId: String): Turn {
        val a = Account.read(ctx)
        val meta = when (scope) {
            "account" -> obj("groups" to requireNotNull(a) { "请先登录实例" }.api("state").array("groups"))
            "device" -> obj("calendars" to JSONArray(selectedBooks(ids).map { book ->
                db.atomic {
                    val seqs = db.rows().conflictSeqs(book.id)
                    device.syncStatus(db, book, seqs.firstOrNull()).apply {
                        if (seqs.size > 1) put("otherConflicts", JSONArray(seqs.drop(1).map { device.syncStatus(db, book, it) }))
                    }
                }
            }), "widgets" to JSONArray(widgets(ids))).apply {
                put("background", Backdrops.detail(ctx,0).put("supportsWidgetEventBackground",true))
            }
            else -> error("未知的对话范围")
        }
        fun modelText(value: String) = if (scope == "account") invitation.replace(value,"[本次邀请]") else value
        val past = JSONArray(history.objects().map {
            obj("role" to it.getString("role"),"content" to modelText(it.getString("content")))
        })
        val requestBody = obj("scope" to scope,"message" to modelText(text),"history" to past,"context" to meta)
        val proposal: JSONObject
        if (personal) {
            val config = Vault(ctx).get("model") ?: error("请先配置个人模型")
            val tools = if (scope == "device") phoneTools() else
                requireNotNull(a).api("ai/actions?scope=account").getJSONArray("tools")
            val messages = JSONArray().put(obj("role" to "system","content" to
                ("你是 TimePin 助手。根据用户明确请求提出一项操作，确认后执行。目标不确定时询问。默认日历颜色 #278B77。选区和状态：" + meta)))
            past.objects().forEach { messages.put(it) }
            messages.put(obj("role" to "user","content" to modelText(text)))
            val answer = request(config.getString("url"),"/chat/completions",obj("model" to config.getString("name"),
                "tools" to tools,"messages" to messages,"stream" to true),bearer=config.optString("key"),stream=stream)
                .body.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val calls = answer.array("tool_calls").objects()
            if (calls.isEmpty()) return Turn(answer.optString("content"))
            require(calls.size == 1) { "请一次确认一项操作" }
            val fn = calls.single().getJSONObject("function")
            proposal = JSONObject(fn.getString("arguments")).put("op",fn.getString("name").replace('_','.'))
        } else {
            requireNotNull(a) { "请先登录实例" }
            val answer = a.api("ai/actions",requestBody,stream)
            proposal = answer.optJSONObject("proposal") ?: return Turn(answer.getString("text"))
        }
        val binding = ActionConfirmation(scope,personal,a?.origin.orEmpty(),a?.user.orEmpty(),ids,operationId)
        val op = proposal.getString("op")
        val prompt = if (scope == "account") {
            require(op in accountOps)
            if (op == "invite.accept") {
                val userText = history.objects().filter { it.optString("role")=="user" }.map { it.getString("content") } + text
                val codes = userText.lastOrNull(invitation::containsMatchIn)?.let { invitation.findAll(it).toList() }
                proposal.put("token",requireNotNull(codes?.singleOrNull()) { "请粘贴一份邀请链接或邀请码" }.value)
            }
            when (op) {
                "group.create" -> "在当前账号创建团组「${proposal.getString("name")}」？"
                "calendar.create" -> "创建日历「${proposal.getString("name")}」？"
                else -> "用当前账号接受这份邀请？"
            }
        } else {
            val args = deviceArgs(op,proposal,binding)
            if (op == "sync.resolve") {
                val query = obj("calendarId" to args.getString("calendarId"))
                if (args.has("seq")) query.put("seq", args.getLong("seq"))
                val info = device.run("sync.detail",query)
                require(info.optString("revision") == args.getString("revision")) { "冲突已变化，请重新查询" }
                val target = "「${info.getString("name")}」的草稿 #${info.getLong("seq")}"
                if (args.getString("choice") == "remote") {
                    if (args.has("seq")) "只放弃$target，采用远端版本？"
                    else "采用远端版本将放弃这本日历的全部 ${info.getInt("pendingCount")} 项本机草稿。"
                } else {
                    require(info.optBoolean("canRetryLocal"))
                    "将$target 重新提交，替换远端版本？"
                }
            } else when (op) {
                "background.update" -> {
                    val target = if (args.has("widgetId")) "组件 " + args.getInt("widgetId") else "雾光主题"
                    val style = when (args.optString("mode")) {
                        "solid" -> "纯色 " + args.optString("color","（上次选择）")
                        "photo" -> "已选图片"
                        "follow" -> "跟随应用背景"
                        "system" -> "跟随系统"
                        "glass" -> "透明玻璃"
                        else -> "雾光"
                    }
                    listOfNotNull(if (args.has("theme")) "应用主题改为" + when (args.getString("theme")) {
                        "system" -> "跟随系统"; "dark" -> "深色"; "light" -> "浅色"; "glass" -> "透明玻璃"; else -> "雾光"
                    } else null, if (args.has("mode")) "${target}的背景改为${style}" else null,
                        if (args.has("eventBackground")) target + (if (args.getBoolean("eventBackground")) "开启" else "关闭") + "事件彩色背景" else null
                    ).joinToString("，") + "？"
                }
                "updates.skip" -> "在这台手机跳过构建 " + args.getLong("versionCode") + " 的自动更新提示？"
                "widgets.update" -> {
                    val kind = Widgets.installed(ctx)[args.getInt("widgetId")]
                    val names = args.getJSONArray("calendarIds").strings().map { db.rows().book(it)!!.name }
                    val widget = when(kind) { "month" -> "桌面月历"; "focus" -> "日程卡片"; else -> "近期日程" }
                    val view = args.optString("view").takeIf { it.isNotBlank() }?.let {
                        " · " + requireNotNull(Widgets.modes(requireNotNull(kind))[it]) { "组件不支持此视图" }
                    }.orEmpty()
                    "将$widget$view 设为显示 ${names.joinToString("、").ifEmpty { "不显示日历" }}？"
                }
                else -> "确认立即同步这本日历？"
            }
        }
        return Turn(prompt,proposal,action=binding)
    }

    private fun deviceArgs(op: String, proposal: JSONObject, binding: ActionConfirmation): JSONObject {
        require(op in phoneOps)
        selectedBooks(binding.selected)
        val args = proposal.copyJson().apply { remove("op"); remove("operationId") }
        if (op == "sync.resolve") args.put("operationId",binding.operationId)
        Contract.check(device.schemas.getJSONObject(op),args)
        if (op == "widgets.update") {
            require(args.getJSONArray("calendarIds").strings().all(binding.selected::contains) &&
                widgets(binding.selected).any { it.getInt("widgetId") == args.getInt("widgetId") }) { "组件或日历超出当前选区" }
        } else if (op == "background.update") {
            require(args.has("mode") || args.has("theme") || args.has("eventBackground")) { "请选择外观选项" }
            require(!args.has("eventBackground") || args.has("widgetId")) { "请选择桌面组件" }
            require(!args.has("widgetId") || !args.has("theme")) { "组件请使用背景选项" }
            if (args.has("widgetId")) require(widgets(binding.selected).any {
                it.getInt("widgetId") == args.getInt("widgetId")
            }) { "组件超出当前选区" }
            else require(args.optString("mode") !in setOf("follow","system","glass")) { "这个背景仅适用于组件" }
        } else if (op == "updates.skip") {
            require(binding.user.isNotEmpty()) { "请先登录实例" }
        } else require(args.getString("calendarId") in binding.selected) { "日历超出当前选区" }
        return args
    }

    fun confirm(turn: Turn): String {
        val binding = requireNotNull(turn.action)
        val a = Account.read(ctx)
        require(a?.user.orEmpty() == binding.user && a?.origin.orEmpty() == binding.origin) { "账号已切换，请重新发起对话" }
        val p = requireNotNull(turn.proposal).copyJson()
        val result = if (binding.scope == "account") {
            requireNotNull(a).api("ai/account/confirm",obj("userId" to a.user,"source" to
                (if (binding.personal) "personal" else "server"),"command" to p.put("operationId",binding.operationId)))
        } else {
            if (!binding.personal) require(requireNotNull(a).api("state").getJSONObject("ai").getBoolean("enabled")) { "模型授权已撤销" }
            val op = p.getString("op")
            device.run(op,deviceArgs(op,p,binding))
        }
        return "已执行 · " + result.toString()
    }
}
