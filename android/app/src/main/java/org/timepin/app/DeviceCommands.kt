package org.timepin.app

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

internal class DeviceCommands(private val c: Context) {
    val plannerTools by lazy { c.assets.open("workspace.json").bufferedReader().use { JSONObject(it.readText()) } }
    val schemas by lazy {
        c.assets.open("device.json").bufferedReader().use { JSONObject(it.readText()) }.apply {
            for(name in plannerTools.keys()) put(name,plannerTools.getJSONObject(name))
        }
    }

    fun readOnly(op: String) = op.endsWith(".detail") || op.endsWith(".list") ||
        op in setOf("event.search", "event.history", "event.trash", "calendar.trash", "shift.stats", "automation.log",
            "collab.members", "availability.query", "event.readers", "ics.export", "ics.preview")

    fun syncStatus(db: Store, book: Book, seq: Long? = null): JSONObject = db.atomic {
        val sql = db.rows()
        val head = if (seq == null) sql.head(book.id) else sql.queued(book.id, seq) ?: error("草稿已处理或不属于这本日历")
        val info = obj("calendarId" to book.id, "name" to book.name, "linked" to book.origin.isNotEmpty(),
            "role" to book.role, "pendingCount" to (if (head == null) 0 else sql.queueCount(book.id)),
            "status" to (head?.state ?: "ready"))
        if (book.origin.isNotEmpty()) {
            val a = Account.read(c)
            require(a != null && a.origin == book.origin && a.user == book.user) { "账号已切换，请重新打开" }
            val health = SyncHealth.read(c, a, book.id)
            info.put("lastSuccessAt", health.lastSuccessAt).put("lastError", health.lastError)
        }
        if (head != null && book.role != "none" && head.state != "pending") {
            val edit = JSONObject(head.command)
            val current = runCatching { JSONObject(head.detail).optJSONObject("current") }.getOrNull()
            fun summary(event: JSONObject?) = event?.let { obj("title" to it.optString("title"), "span" to it.optJSONObject("span")) }
            val retry = edit.optString("op") == "event.replace" && current?.optBoolean("deleted", true) == false &&
                (book.role in setOf("manager", "editor") || book.role == "contributor" && current.optString("creatorId") == book.user)
            info.put("seq", head.seq)
                .put("revision", Sync.queueRevision(if (seq == null) sql.queue(book.id) else listOf(head)))
                .put("localEvent", summary(edit.optJSONObject("event")))
                .put("remoteEvent", summary(current?.optJSONObject("event")))
                .put("canRetryLocal", retry && (seq != null || info.getInt("pendingCount") == 1))
        }
        info
    }

    fun memory(op: String, args: JSONObject, session: Account?): JSONObject {
        Contract.check(schemas.getJSONObject(op), args)
        return AssistantMemory.execute(c, session, op, args)
    }

    fun run(op: String, args: JSONObject): JSONObject {
        if (op == "memory.detail" || op == "memory.update") return memory(op, args, Account.read(c))
        Contract.check(schemas.getJSONObject(op), args)
        val db = Store.get(c)
        if (op == "calendar.trash" || op == "calendar.restore") return calendarRecovery(c, db, op, args)
        if (plannerTools.has(op)) {
            val b=db.accountBooks(c).find { it.id==args.getString("calendarId") && it.role!="none" } ?: error("日历不可用")
            val result=plannerRequest(c,b,Account.read(c),op,args)
            if (!readOnly(op) && !op.startsWith("automation.") && !teamCommand(op) && !op.startsWith("subscription.")) {
                if (op != "event.restore" || b.origin.isEmpty()) Widgets.refresh(c,setOf(b.id))
                if (op == "event.restore") Reminders.reschedule(c)
                else if (b.origin.isNotEmpty()) Sync.retryWhenOnline(c)
            }
            return result
        }
        return when (op) {
            "updates.detail", "updates.skip" -> {
                val account = Account.read(c) ?: error("请先登录实例")
                val code = args.getLong("versionCode")
                if (op == "updates.skip") UpdatePrompts.skip(c, account, code)
                obj("versionCode" to code, "skipped" to UpdatePrompts.isSkipped(c, account, code))
            }
            "drafts.list", "drafts.detail" -> {
                val account = Account.read(c) ?: error("请先登录实例")
                db.atomic {
                    if (op == "drafts.list") {
                        val rows = db.rows().accountDrafts(account.origin, account.user, args.optLong("after"))
                        val page = rows.take(30)
                        obj("drafts" to JSONArray(page.map {
                            obj("seq" to it.seq, "calendarId" to it.calendarId, "name" to it.name, "state" to it.state)
                        })).apply { if (rows.size > page.size) put("next", page.last().seq) }
                    } else {
                        val seq = args.getLong("seq")
                        val offset = args.optInt("offset")
                        val pageSize = 16384
                        val draft = db.rows().accountDraft(account.origin, account.user, seq, offset, pageSize + 1)
                            ?: error("草稿已处理或不属于当前账号")
                        require(draft.input.isNotEmpty()) { "草稿位置无效" }
                        val more = draft.input.codePointCount(0, draft.input.length) > pageSize
                        val input = if (more) draft.input.dropLast(Character.charCount(draft.input.codePointBefore(draft.input.length))) else draft.input
                        obj("seq" to seq, "calendarId" to draft.calendarId, "name" to draft.name,
                            "state" to draft.state, "input" to input).apply {
                            if (more) put("nextOffset", offset + pageSize)
                            if (offset == 0 && draft.role != "none" && draft.state != "pending") {
                                db.rows().draftReceiptPreview(account.origin, account.user, seq)
                                    ?.takeIf { it.isNotEmpty() }?.let { put("receiptPreview", it) }
                                put("resolution", syncStatus(db, requireNotNull(db.rows().book(draft.calendarId)), seq))
                            }
                        }
                    }
                }.also { check(Account.read(c) == account) { "账号已切换，请重新打开" } }
            }
            "server.detail", "server.connect" -> {
                val origin = if (op == "server.connect") Account.connect(c, args.getString("url")) else Account.selectedServer(c)
                obj("url" to origin, "signedIn" to (Account.read(c) != null))
            }
            "background.detail", "background.update", "background.photo" -> {
                val id = args.optInt("widgetId")
                val widgets = Widgets.installed(c)
                require(id == 0 || id in widgets) { "组件已被移除" }
                if (op != "background.detail") {
                    Backdrops.save(c, id, if (op == "background.photo") args.copyJson().put("mode","photo") else args)
                    for ((widget, kind) in widgets) {
                        if (widget == id || id == 0 && Backdrops.read(c,widget).mode == "follow")
                            Widgets.render(c,widget,kind)
                    }
                    if (id == 0) c.contentResolver.notifyChange(Uri.parse("content://" + c.packageName + ".device"), null)
                }
                Backdrops.detail(c,id)
            }
            "widgets.detail", "widgets.update" -> {
                val installed = Widgets.installed(c)
                val books = db.accountBooks(c).filter { it.role != "none" }
                if (op == "widgets.update") {
                    val id = args.getInt("widgetId")
                    val kind = installed[id] ?: error("组件已被移除")
                    val ids = args.getJSONArray("calendarIds").strings().toSet()
                    require(ids.all { cal -> books.any { it.id == cal } }) { "日历不可用" }
                    if (args.has("view") || args.has("date")) Widgets.setViewMode(c,id,kind,
                        args.optString("view",Widgets.viewMode(c,id,kind)),
                        args.optString("date").takeIf { it.isNotEmpty() }?.let(LocalDate::parse))
                    Widgets.save(c, id, ids)
                    Widgets.render(c,id,kind)
                    return obj("ok" to true)
                }
                obj("widgets" to JSONArray(installed.map { (id, kind) ->
                    val selected = Widgets.selected(c,id)
                    obj("widgetId" to id, "kind" to kind, "calendarIds" to JSONArray(books.filter {
                        selected?.contains(it.id) ?: it.visible
                    }.map { it.id })).apply {
                        put("background",Backdrops.detail(c,id))
                        val view = Widgets.viewMode(c,id,kind)
                        put("view",view)
                        if (view in setOf("week","day")) put("date",Widgets.anchorDay(c,id,LocalDate.now()).toString())
                    }
                }))
            }
            "sync.detail", "sync.run", "sync.resolve" -> {
                val id = args.getString("calendarId")
                val seq = if (args.has("seq")) args.getLong("seq") else null
                require(db.accountBooks(c).any { it.id == id && it.role != "none" }) { "日历不可用" }
                if (op != "sync.detail") {
                    val a = Account.read(c) ?: error("请先登录实例")
                    val sync = Sync(c,db,a)
                    when (op) {
                        "sync.run" -> sync.syncBook(id)
                        "sync.resolve" -> sync.resolve(id,args.getString("revision"),args.getString("choice"),args.getString("operationId"),seq)
                    }
                }
                syncStatus(db, db.rows().book(id) ?: error("日历已移除"), if (op == "sync.detail") seq else null)
            }
            "calendar.update", "calendar.visibility" -> {
                val id = args.getString("calendarId")
                val opId = args.getString("operationId")
                val book = db.accountBooks(c).firstOrNull { it.id == id && it.role != "none" } ?: error("日历不可用")
                val edit = op == "calendar.update"
                val name = if (edit) args.getString("name").trim() else ""
                val color = if (edit) args.getString("color").uppercase() else ""
                val visible = args.optBoolean("enabled")
                val actor = "book-settings"
                val fingerprint = hash(op, name, color, visible.toString())
                val sql = db.rows()
                if (edit) {
                    require(book.role == "manager" && book.publication.isEmpty()) { "当前无法编辑这本日历" }
                    require(name.isNotEmpty() && name.none { it.isISOControl() } && colorPattern.matches(color)) { "请检查日历名称和颜色" }
                }
                sql.receipt(id,actor,opId)?.let {
                    require(it.fingerprint == fingerprint) { "操作编号已用于其他请求" }
                    return obj("ok" to true)
                }
                if (edit && book.origin.isNotEmpty()) {
                    val account = Account.read(c) ?: error("请先登录")
                    require(account.origin == book.origin && account.user == book.user)
                    account.api("manage",obj("op" to op,"target" to book.serverId,"operationId" to opId,"name" to name,"color" to color))
                    Sync(c,db,account).syncBook(id)
                }
                db.atomic {
                    val live = db.accountBooks(c).firstOrNull { it.id == id } ?: error("日历已变更")
                    require(live.origin == book.origin && live.user == book.user && live.role != "none") { "日历授权已变更" }
                    val prior = sql.receipt(id,actor,opId)
                    if (prior != null) {
                        require(prior.fingerprint == fingerprint)
                    } else {
                        if (!edit) sql.save(live.copy(visible=visible))
                        else if (live.origin.isEmpty()) {
                            require(live.publication.isEmpty() && live.role == "manager")
                            sql.save(live.copy(name=name,color=color))
                        }
                        sql.save(Receipt(id,actor,opId,fingerprint,"[]","{}"))
                    }
                }
                Widgets.refresh(c,setOf(id))
                obj("ok" to true)
            }
            "calendar.delete" -> {
                val id = args.getString("calendarId")
                val opId = args.getString("operationId")
                val a = Account.read(c)
                val instanceActor = a?.let { "delete:" + hash(it.origin, it.user) }
                val localActor = "delete:local"
                val sql = db.rows()
                val b = db.accountBooks(c).find { it.id == id }
                if (b == null) {
                    require(listOfNotNull(localActor, instanceActor).any { sql.receipt(id,it,opId)!=null }) { "日历不可用" }
                    return obj("ok" to true)
                }
                require(b.role == "manager" || (b.origin.isNotEmpty() && b.role == "none")) { "没有删除权限" }
                require(b.publication.isEmpty()) { "请先完成日历发布" }
                val actor = if (b.origin.isEmpty()) localActor else requireNotNull(instanceActor)
                if (sql.receipt(id, actor, opId) != null) return obj("ok" to true)
                require(sql.head(id) == null) { "请先处理这本日历的待提交与冲突" }
                if (b.origin.isNotEmpty()) {
                    requireNotNull(a) { "请先登录实例" }
                    require(b.origin==a.origin && b.user==a.user)
                    a.api("manage",obj("op" to "calendar.delete","operationId" to args.getString("operationId"),"target" to b.serverId))
                }
                db.atomic {
                    if (sql.receipt(id, actor, opId) != null) return@atomic
                    val live = sql.book(id)
                    require(live != null) { "日历已被删除" }
                    require(live.origin == b.origin && live.user == b.user) { "日历归属已变化" }
                    if (live.origin.isEmpty()) {
                        require(live.role == "manager" && live.publication.isEmpty())
                        sql.archive(ArchivedBook(id, live.name, live.color, live.visible, live.user,
                            uid(), System.currentTimeMillis() / 1000, sql.countLive(id)))
                        sql.removeBook(id)
                    } else {
                        sql.clearEvents(id)
                        sql.clearHistory(id)
                        sql.clearMaterials(id)
                        sql.removeArchivedReceipts(id)
                        sql.clearBatches(id)
                        sql.clearObservations(id)
                        // Preserve concurrent offline drafts and any installation-specific alias.
                        if (sql.head(id) != null || live.remoteId.isNotEmpty()) {
                            sql.hold(id, "revoked")
                            sql.save(live.copy(name = "已断开的共享日历", color = "#60766A", role = "none", cursor = ""))
                        } else sql.removeBook(id)
                    }
                    sql.save(Receipt(id,actor,opId,"calendar.delete","[]","{}"))
                }
                Widgets.refresh(c,setOf(id))
                Reminders.reschedule(c)
                obj("ok" to true)
            }
            "system.autoImport.detail", "system.autoImport.update" -> {
                if (op.endsWith(".update")) SystemCalendarWatcher.setEnabled(c, args.getBoolean("enabled"))
                obj("enabled" to SystemCalendarWatcher.enabled(c),
                    "readGranted" to SystemCalendarWatcher.hasPermission(c))
            }
            "display.detail" -> MonthOptions.read(c).json()
            "display.update" -> {
                val old = MonthOptions.read(c)
                val updated =
                    MonthOptions(
                        args.optString("weekStart", old.weekStart),
                        args.optBoolean("weekNumbers", old.weekNumbers),
                        args.optBoolean("lunar", old.lunar),
                        args.optString("holidayRegion", old.holidayRegion),
                        args.optInt("fontSize", old.fontSize),
                        args.optString("lunarFormat", old.lunarFormat),
                    )
                MonthOptions.save(c, updated)
                Widgets.refresh(c)
                updated.json()
            }
            "reminders.detail",
            "reminders.update" -> {
                val books = db.accountBooks(c).filter { it.role != "none" }
                if (op == "reminders.update") {
                    val enabled = args.optBoolean("enabled", Reminders.enabled(c))
                    require(
                        !enabled ||
                            Build.VERSION.SDK_INT < 33 ||
                            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                                PackageManager.PERMISSION_GRANTED
                    ) {
                        "请先在手机上允许日程通知"
                    }
                    val muted = args.optJSONArray("muted")?.strings()?.toSet()
                    require(muted == null || muted.all { id -> books.any { it.id == id } }) {
                        "未知日历"
                    }
                    Reminders.configure(
                        c,
                        enabled,
                        args.optInt("minutes", Reminders.minutes(c)),
                        muted ?: Reminders.muted(c),
                    )
                }
                obj(
                    "enabled" to Reminders.enabled(c),
                    "minutes" to Reminders.minutes(c),
                    "muted" to
                        JSONArray(
                            Reminders.muted(c).intersect(books.map { it.id }.toSet()).toList()
                        ),
                    "calendars" to JSONArray(books.map { obj("id" to it.id, "name" to it.name) }),
                )
            }
            else -> {
                require(
                    c.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
                        PackageManager.PERMISSION_GRANTED
                ) {
                    "请先在手机上允许读取日历"
                }
                val sources = SystemCalendars.list(c)
                if (op == "system.list")
                    obj(
                        "calendars" to
                            JSONArray(sources.map { obj("sourceId" to it.id, "name" to it.name) })
                    )
                else {
                    val s = sources.single { it.id == args.getLong("sourceId") }
                    val counts =
                        SystemCalendars.copy(
                            c,
                            s,
                            LocalDate.parse(args.getString("from")),
                            LocalDate.parse(args.getString("until")),
                            args.optBoolean("updateShared"),
                        )
                    Widgets.refresh(c, setOf(s.localId))
                    obj("calendarId" to s.localId, "counts" to JSONObject(counts))
                }
            }
        }
    }
}

// The manifest and binder check restrict the command interface to the app or an authorized ADB
// shell.
class DeviceCommandProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val c = requireNotNull(context)
        c.enforceCallingOrSelfPermission(android.Manifest.permission.DUMP, "需要已授权的 ADB 连接")
        val caller = android.os.Binder.clearCallingIdentity()
        try {
            val commands = DeviceCommands(c)
            val result =
                if (method == "tools") commands.schemas
                else commands.run(method, JSONObject(arg ?: "{}"))
            if (method != "tools" && !commands.readOnly(method))
                c.contentResolver.notifyChange(
                    Uri.parse("content://" + c.packageName + ".device"),
                    null,
                )
            return Bundle().apply { putString("json", result.toString()) }
        } finally {
            android.os.Binder.restoreCallingIdentity(caller)
        }
    }

    override fun query(
        uri: Uri,
        p: Array<out String>?,
        s: String?,
        a: Array<out String>?,
        o: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, v: ContentValues?): Uri? = null

    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
}
