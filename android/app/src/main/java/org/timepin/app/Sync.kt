package org.timepin.app

import android.app.job.*
import android.content.ComponentName
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Sync(private val ctx: Context, private val db: Store, private val a: Account) {
    private val sql = db.rows()
    private var supportsAdditionOrder = false

    private fun owned(b: Book) = b.origin == a.origin && b.user == a.user

    private fun notifyViews() =
        ctx.contentResolver.notifyChange(android.net.Uri.parse("content://${ctx.packageName}.device"), null)

    fun createCalendar(book: Book) {
        db.atomic {
            require(Account.read(ctx) == a) { "账号已切换，请重新创建日历" }
            require(sql.book(book.id) == null)
            sql.save(book)
            stagePublication(book.id)
        }
        retryWhenOnline(ctx)
    }

    private fun stagePublication(id: String) {
        require(Account.read(ctx) == a) { "账号已切换" }
        val b = sql.book(id) ?: error("日历不存在")
        if (b.origin.isNotEmpty()) {
            require(owned(b))
            return
        }
        val records = JSONArray()
        for (row in sql.live(id)) {
            val r = JSONObject(row.json)
            records.put(obj("id" to row.id, "addedAt" to r.getLong("addedAt"), "event" to r.getJSONObject("event"),
                "version" to r.getLong("version"), "sourceVersion" to row.source.coerceAtLeast(0)))
        }
        val payload = obj("op" to "calendar.publish", "operationId" to uid(), "target" to id,
            "name" to b.name, "color" to b.color, "records" to records).toString()
        require(payload.toByteArray().size < 16 * 1024 * 1024) { "发布快照超过实例 16 MiB 请求限制" }
        if (id.startsWith("system-")) SystemCalendars.markSource(db, id)
        sql.clearHistory(id) // 连接后共享历史以服务器为准。
        sql.save(b.copy(origin = a.origin, user = a.user, publication = payload))
    }

    private fun forget(id: String, why: String) =
        db.atomic {
            val b = sql.book(id) ?: return@atomic
            sql.clearEvents(id)
            sql.clearReceipts(id)
            sql.clearBatches(id)
            sql.hold(id, why)
            val detached = why == "revoked" || why == "signed_out"
            sql.save(
                b.copy(
                    name = if (detached) "已断开的共享日历" else b.name,
                    color = if (detached) "#60766A" else b.color,
                    cursor = "",
                    role = if (detached) "none" else b.role,
                    publication = "",
                )
            )
        }

    private fun pull(id: String): Boolean {
        var dirty = false
        while (true) {
            val old = sql.book(id) ?: return dirty
            val page =
                try {
                    a.api(
                        "sync/pull",
                        obj(
                            "calendarId" to old.serverId,
                            "sources" to true,
                            "cursor" to old.cursor.takeIf { it.isNotEmpty() },
                        ),
                    )
                } catch (e: HttpFailure) {
                    if (e.status == 409 && old.cursor.isNotEmpty()) {
                        forget(id, "needs_review")
                        dirty = true
                        continue
                    }
                    if (e.status == 403) {
                        forget(id, "revoked")
                        return true
                    }
                    throw e
                }
            supportsAdditionOrder = page.optString("eventOrder") == "addedAt"
            if (page.getString("status") == "revoked") {
                forget(id, "revoked")
                return true
            }
            db.atomic {
                var b = sql.book(id)!!
                page.optJSONObject("calendar")?.let {
                    b =
                        b.copy(
                            name = it.getString("name"),
                            color = it.getString("color"),
                            role = it.getString("role"),
                        )
                    dirty = true
                }
                for (r in page.getJSONArray("changes").objects()) {
                    val eid = r.getString("id")
                    if (!sql.hasLocalOverlay(id, eid)) {
                        val prev = sql.entry(id, eid)
                        if (
                            prev == null ||
                                JSONObject(prev.json).getLong("version") <= r.getLong("version")
                        )
                            db.saveRecord(id, r, page.optJSONObject("sources")?.optLong(eid) ?: 0)
                        dirty = true
                    }
                }
                val next = b.copy(cursor = page.getString("cursor"))
                if (next != old) sql.save(next)
            }
            if (!page.getBoolean("more")) return dirty
        }
    }

    private fun push(id: String): Boolean {
        var dirty = false
        while (true) {
            val op = sql.nextUpload(id) ?: return dirty
            val reply =
                try {
                    val book = requireNotNull(sql.book(id))
                    val command = JSONObject(op.command)
                    if (!supportsAdditionOrder && command.has("addedAt")) {
                        command.remove("addedAt")
                        // Persist the legacy wire form so a lost reply can be replayed after a server upgrade.
                        db.atomic { sql.update(op.copy(command = command.toString())) }
                    }
                    command.put("calendarId", book.serverId)
                    if (command.optString("op") in setOf("event.split","event.copy")) {
                        try { a.api("workspace",command).put("code","ok") }
                        catch(e:HttpFailure) {
                            when(e.status) {
                                400,404,409 -> result("conflict")
                                403 -> result("forbidden")
                                else -> throw e
                            }
                        }
                    } else a.api("commands", command)
                } catch (e: HttpFailure) {
                    if (e.status == 403) {
                        forget(id, "revoked")
                        return true
                    }
                    throw e
                }
            val code = reply.getString("code")
            val failedRows =
                (reply.array("rows").objects() + reply.array("undo").objects()).any {
                    it.optString("outcome") in setOf("conflict", "forbidden", "changed")
                }
            if (code != "ok" || failedRows) {
                db.atomic {
                    sql.update(
                        op.copy(
                            state = if (failedRows) "conflict" else code,
                            detail = reply.toString(),
                        )
                    )
                }
                dirty = true
                continue
            }
            db.atomic {
                sql.detach(op.seq)
                sql.dequeue(op.seq)
                (listOfNotNull(reply.optJSONObject("record"),reply.optJSONObject("following")) + reply.array("items").objects()).forEach {
                    val eid = it.getString("id")
                    if (!sql.hasLocalOverlay(id, eid)) db.saveRecord(id, it, sql.entry(id, eid)?.source ?: 0)
                }
            }
            dirty = true
        }
    }

    fun syncBook(id: String): Boolean = syncBook(id, false)

    private fun syncBook(id: String, background: Boolean): Boolean {
        synchronized(syncLock) {
            val b = sql.book(id) ?: return false
            require(owned(b)) { "账号或实例与副本不符" }
            if (b.role == "none") return false
            try {
                if (b.publication.isNotEmpty()) {
                    val snapshot = JSONObject(b.publication)
                    val records = snapshot.getJSONArray("records").objects()
                    if (records.any { it.has("addedAt") } && a.api("instance").optString("eventOrder") != "addedAt") {
                        snapshot.put("records", JSONArray(records.sortedBy { it.optLong("addedAt") }))
                        records.forEach { it.remove("addedAt") }
                        db.atomic { sql.save(sql.book(id)!!.copy(publication = snapshot.toString())) }
                    }
                    a.api("manage", snapshot)
                    db.atomic { sql.save(sql.book(id)!!.copy(publication = "")) }
                }
                val changed = pull(id)
                val current = sql.book(id)
                if (current != null && owned(current) && current.role != "none") {
                    publishPlannerMaterials(ctx, db, a, current)
                }
                val sent = sql.book(id)?.role != "none" && push(id)
                val pulled = sent && sql.book(id)?.role != "none" && pull(id)
                if (changed || sent || pulled) Widgets.refresh(ctx, setOf(id))
                SyncHealth.record(ctx, a, id, background = background)
                return changed || sent || pulled
            } catch (e: Exception) {
                SyncHealth.record(ctx, a, id, e)
                Widgets.refresh(ctx, setOf(id))
                // Earlier pages or command receipts may already have committed.
                notifyViews()
                throw e
            }
        }
    }

    // A later draft may use the conflicted record's optimistic version as its base.
    // Keep the command for inspection, but never let that version coincidentally
    // match a remote change and overwrite it. A batch can extend the dependency chain.
    private fun holdFollowers(target: Pending): Set<String> {
        val affected = mutableSetOf<String>()
        for ((seq, group) in sql.relatedRefs(target.cal, target.seq).groupBy { it.seq }) {
            if (seq != target.seq && group.none { it.id in affected }) continue
            if (seq != target.seq) sql.holdDependent(seq)
            group.mapTo(affected) { it.id }
        }
        return affected
    }

    private fun latest(book: Book, eventId: String): JSONObject? {
        val reply = a.api("commands", obj("v" to 1, "op" to "event.get",
            "calendarId" to book.serverId, "eventId" to eventId))
        return if (reply.getString("code") == "not_found") null else requireOk(reply).getJSONObject("record")
    }

    fun resolve(id: String, revision: String, choice: String, operationId: String, seq: Long? = null) {
        synchronized(syncLock) {
            require(Account.read(ctx) == a) { "账号已切换，请重新打开" }
            val actor = "resolve:" + hash(a.origin, a.user)
            val fingerprint = if (seq == null) hash(revision, choice) else hash(revision, choice, seq.toString())
            fun authorized(): Book {
                val b = sql.book(id) ?: error("日历不存在")
                require(owned(b) && b.role != "none" && b.publication.isEmpty()) { "日历归属或权限已变化" }
                return b
            }
            fun target(): Pending {
                val drafts = if (seq == null) sql.queue(id) else listOfNotNull(sql.queued(id, seq))
                val item = drafts.firstOrNull() ?: error("冲突已经处理")
                require(item.state != "pending" && queueRevision(drafts) == revision) { "待处理内容已变化，请重新核对" }
                require(seq != null || choice == "remote" || drafts.size == 1) { "请选择一项修改" }
                return item
            }
            authorized()
            sql.receipt(id, actor, operationId)?.let {
                require(it.fingerprint == fingerprint) { "操作编号已用于另一项冲突" }
                syncBook(id)
                return
            }
            val selected = target()
            val edit = JSONObject(selected.command)
            val single = edit.optString("op") in setOf("event.create", "event.replace", "event.delete")
            // Check current membership before throwing away any local input. A revoke
            // clears the replica and holds its drafts, so recheck the revision below.
            val remote = try {
                if (pull(id)) Widgets.refresh(ctx, setOf(id))
                val book = authorized()
                if (single && (seq != null || choice == "local")) latest(book, edit.getString("eventId")) else null
            } catch (e: Exception) {
                if (e is HttpFailure && e.status == 403) {
                    forget(id, "revoked")
                    Widgets.refresh(ctx, setOf(id))
                }
                SyncHealth.record(ctx, a, id, e)
                throw e
            }
            if (choice == "local" && selected.state == "conflict" && edit.optString("op") == "event.replace") {
                val current = JSONObject(selected.detail).optJSONObject("current")
                if (remote == null || remote.optBoolean("deleted") || remote.optLong("version") != current?.optLong("version")) {
                    db.atomic {
                        authorized()
                        val item = target()
                        sql.update(item.copy(detail = result("conflict", "current" to remote).toString()))
                    }
                    error("远端已再次修改，请重新核对")
                }
            }
            db.atomic {
                require(Account.read(ctx) == a) { "账号已切换，请重新打开" }
                val b = authorized()
                val head = target()
                if (choice == "remote" && seq == null) {
                    // Legacy whole-calendar confirmation retains its original semantics.
                    for (p in sql.queue(id)) { sql.detach(p.seq); sql.dequeue(p.seq) }
                    sql.clearEvents(id)
                    sql.clearReplicaReceipts(id,actor)
                    sql.clearBatches(id)
                    sql.save(b.copy(cursor = ""))
                } else {
                    val active = head.state !in setOf("needs_review", "revoked", "signed_out")
                    val affected = if (active) holdFollowers(head) else emptySet()
                    val eventId = edit.optString("eventId")
                    val source = sql.entry(id, eventId)?.source ?: 0L
                    if (choice == "remote") {
                        sql.detach(head.seq)
                        sql.dequeue(head.seq)
                    } else {
                        require(choice == "local" && edit.getString("op") == "event.replace" &&
                            active && remote != null && !remote.getBoolean("deleted")) { "这项冲突无法直接重试本机改班" }
                        val current = JSONObject(head.detail).getJSONObject("current")
                        require(remote.getLong("version") == current.getLong("version")) { "远端已再次修改，请重新核对" }
                        db.saveRecord(id, remote, source)
                        edit.put("operationId", uid()).put("baseVersion", remote.getLong("version"))
                        requireOk(Commands(db).run(b, edit, b.user, b.role, false))
                        sql.update(head.copy(command = edit.toString(), state = "pending", detail = ""))
                    }
                    // Only refresh discarded overlays. Multi-event operations also need
                    // the import source versions, which are carried by sync/pull.
                    var rebuild = false
                    for (eid in affected) if (!sql.hasLocalOverlay(id, eid)) {
                        if (single && eid == eventId && remote != null) db.saveRecord(id, remote, source)
                        else {
                            sql.erase(id, eid)
                            if (!single || eid != eventId) rebuild = true
                        }
                    }
                    if (rebuild) sql.save(b.copy(cursor = ""))
                }
                sql.save(Receipt(id,actor,operationId,fingerprint,"[]","{}"))
            }
            if (!syncBook(id)) Widgets.refresh(ctx, setOf(id))
        }
    }

    // Use an installation-specific challenge to recognize an earlier instance even when
    // its original URL has retired. These anonymous requests never carry the login cookie.
    private fun verifiedAliases(candidates: Set<String>): Set<String> {
        val prefs = ctx.getSharedPreferences("replica-identity", Context.MODE_PRIVATE)
        val key = hash(a.user, a.origin)
        if (candidates.isEmpty() && prefs.contains(key)) return emptySet()
        val nonce = prefs.getString("challenge", null) ?: uid().replace("-", "").also {
            check(prefs.edit().putString("challenge", it).commit())
        }
        fun proof(url: String): String? = try {
            request(url, "/api/v1/instance?challenge=" + nonce, calendarServer = true,
                connectTimeoutMs = 2000, readTimeoutMs = 3000).body.optString("proof")
                .takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        } catch (_: java.io.IOException) { null }
          catch (_: HttpFailure) { null }
          catch (_: org.json.JSONException) { null }
        val current = proof(a.endpoint) ?: return emptySet()
        prefs.edit().putString(key, current).apply()
        return candidates.filterTo(mutableSetOf()) { old ->
            val saved = prefs.getString(hash(a.user, old), null)
            (saved ?: proof(old)) == current
        }
    }

    private fun discover(state: JSONObject): Set<String> {
        require(state.getJSONObject("user").getString("id") == a.user)
        state.optJSONObject("notification")?.let { Reminders.acceptOptions(ctx,a,it) }
        val calendars = state.getJSONArray("calendars").objects()
        val books = sql.books()
        val available = calendars.map { it.getString("id") }.toSet()
        val mine = books.filter(::owned).associateBy { it.serverId }
        val previous = books.filter { it.origin.isNotEmpty() && !owned(it) && it.user == a.user &&
            it.serverId in available && it.serverId !in mine }
        val aliases = verifiedAliases(previous.map { it.origin }.toSet())
        val recoverable = previous.filter { it.origin in aliases }.associateBy { it.serverId }
        val hidden = mutableSetOf<String>()
        db.atomic {
            for (meta in calendars) {
                val id = meta.getString("id")
                val prior = (mine[id] ?: recoverable[id])?.let { sql.book(it.id) }
                val book = if (prior == null) {
                    val localId = if (sql.book(id) == null && sql.archived(id) == null) id else "replica-" + uid()
                    Book(localId, meta.getString("name"), meta.getString("color"),
                        visible = meta.getBoolean("visible"), origin = a.origin, user = a.user,
                        role = meta.getString("role"), remoteId = if (localId == id) "" else id)
                } else {
                    prior.copy(origin = a.origin, role = meta.getString("role"),
                        name = meta.getString("name"), color = meta.getString("color"))
                }
                if (prior != book) sql.save(book)
                if (!meta.getBoolean("visible")) hidden.add(book.id)
            }
        }
        return hidden
    }

    fun all(force: Boolean = true, foregroundActivity: Boolean = false): Boolean = synchronized(syncLock) {
        if (Account.read(ctx) != a) return false
        try {
            val changed = syncAll(force, foregroundActivity)
            SyncHealth.record(ctx, a, background = !force)
            changed
        } catch (e: Exception) {
            SyncHealth.record(ctx, a, error = e)
            // A proxy 401, a failed model call or a timeout must never detach local data.
            if (e is HttpFailure && e.invalidSession && Account.read(ctx) == a) {
                logout(ctx, db, a, remote = true)
                notifyViews()
            }
            throw e
        }
    }

    private fun syncAll(force: Boolean, foregroundActivity: Boolean): Boolean {
        schedule(ctx)
        val revision = try {
            a.api("changes").getString("revision")
        } catch (e: HttpFailure) {
            if (e.status != 404) throw e
            null
        }
        val refresh = force || revision == null || observedAccount != a || observedRevision != revision
        val state = if (refresh) a.api("state") else null
        if (state != null) canRenew = state.optInt("sessionDays") > 0
        if (foregroundActivity && canRenew) {
            a.api("manage", obj("op" to "session.refresh"))
        }
        val hidden = if (state != null) discover(state) else webHidden
        val pending = sql.pendingBooks().toSet() + sql.materialBooks()
        var changed = false
        var failure: Exception? = null
        for (b in sql.books()) {
            if (b.role == "none" || (b.origin.isNotEmpty() && !owned(b))) continue
            try {
                if (b.origin.isEmpty()) db.atomic { stagePublication(b.id) }
                if (b.origin.isEmpty() || refresh || b.id in hidden || b.id in pending || b.cursor.isEmpty() || b.publication.isNotEmpty()) {
                    if (syncBook(b.id, !force)) changed = true
                    if (b.origin.isEmpty()) changed = true
                }
            } catch (e: HttpFailure) {
                if (e.status == 401) throw e
                failure = e
            } catch (e: IllegalArgumentException) {
                failure = e
            }
        }
        val profileChanged = state != null && AccountProfiles.sync(ctx, a, state)
        if (changed || profileChanged) {
            notifyViews()
        }
        failure?.let { throw it }
        observedRevision = revision
        observedAccount = a
        webHidden = hidden
        return changed
    }

    companion object {
        fun queueRevision(drafts: List<Pending>) = hash(*drafts.map {
            hash(it.seq.toString(), it.command, it.state, it.detail)
        }.toTypedArray())
        private val syncLock = Any()
        fun changeEndpoint(ctx: Context, prior: Account, url: String) = synchronized(syncLock) {
            require(Account.read(ctx) == prior) { "账号已变化，请重新连接" }
            Vault(ctx).set("account", prior.copy(endpoint = url).json())
            retryWhenOnline(ctx)
        }
        private var observedAccount: Account? = null
        private var observedRevision: String? = null
        private var canRenew = false
        private var webHidden = emptySet<String>()
        private const val PERIODIC = 501
        private const val RETRY = 502
        private const val PERIOD = 60 * 60 * 1000L

        fun logout(ctx: Context, db: Store, a: Account, remote: Boolean = false) {
            synchronized(syncLock) {
                if (Account.read(ctx) != a) return
                val sync = Sync(ctx, db, a)
                // A publication without an acknowledgement may be the only copy of the
                // original local book. Its frozen snapshot is retried by this account.
                val ids =
                    db.rows()
                        .books()
                        .filter { sync.owned(it) && it.publication.isEmpty() }
                        .map { it.id }
                for (id in ids) sync.forget(id, "signed_out")
                if (remote) {
                    ctx.getSharedPreferences("display", Context.MODE_PRIVATE).edit().putBoolean("session-ended", true).apply()
                } else runCatching { a.api("logout", JSONObject()) }
                Vault(ctx).set("account", null)
                AccountProfiles.clear(ctx)
                observedAccount = null
                observedRevision = null
                canRenew = false
                webHidden = emptySet()
                val scheduler = ctx.getSystemService(JobScheduler::class.java)
                scheduler.cancel(PERIODIC)
                scheduler.cancel(RETRY)
                Widgets.refresh(ctx)
            }
        }

        fun schedule(ctx: Context) {
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            val prior = scheduler.getPendingJob(PERIODIC)
            if (prior == null || !prior.isPersisted || prior.intervalMillis != PERIOD)
                scheduler.schedule(
                    JobInfo.Builder(PERIODIC, ComponentName(ctx, SyncJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .setPeriodic(PERIOD, PERIOD / 4)
                        .build()
                )
        }

        fun retryWhenOnline(ctx: Context) {
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(RETRY) == null)
                scheduler.schedule(JobInfo.Builder(RETRY, ComponentName(ctx, SyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build())
        }
    }
}

class SyncJob : JobService() {
    private val active = mutableMapOf<Int, JobParameters>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        active[params.jobId] = params
        Store.net.execute {
            val failure = runCatching { Account.read(this)?.let { Sync(this, Store.get(this), it).all(false) } }.exceptionOrNull()
            main.post {
                if (active[params.jobId] === params) {
                    active.remove(params.jobId)
                    jobFinished(params, failure is java.io.IOException || failure is HttpFailure && failure.status >= 500)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)
        return true
    }
}
