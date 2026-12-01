package org.timepin.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import org.json.JSONObject

private const val limit = 64L * 1024 * 1024
private const val checkInterval = 12L * 60 * 60 * 1000

@Suppress("DEPRECATION")
private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
private fun PackageInfo.signers() =
    (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
        .orEmpty().map { it.toCharsString() }.toSet()

@Suppress("DEPRECATION")
internal fun PackageManager.readSignedUpdate(file: File, pkg: String): Pair<PackageInfo, PackageInfo> {
    // MIUI 12 on Android 10 only collects archive certificates when GET_SIGNATURES is also set.
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else PackageManager.GET_SIGNATURES
    val current = getPackageInfo(pkg, flags)
    val archive = getPackageArchiveInfo(file.path, flags)
    val trusted = current.signers()
    require(archive != null && archive.packageName == pkg && trusted.isNotEmpty() && archive.signers() == trusted) {
        "安装包的身份或签名与本应用不符"
    }
    return archive to current
}

internal object UpdatePrompts {
    private fun key(context: Context, account: Account) =
        "skipped/${context.packageName}/${account.origin}/${account.user}"

    fun isSkipped(context: Context, account: Account, versionCode: Long): Boolean =
        context.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
            .getStringSet(key(context, account), emptySet()).orEmpty().contains(versionCode.toString())

    @Synchronized
    fun skip(context: Context, account: Account, versionCode: Long) {
        require(Account.read(context) == account) { "账号已切换，请重新检查更新" }
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).code()
        require(versionCode > installed) { "只能跳过比当前应用更新的版本" }
        val prefs = context.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
        val key = key(context, account)
        val skipped = prefs.getStringSet(key, emptySet()).orEmpty()
            .filterTo(mutableSetOf()) { (it.toLongOrNull() ?: 0) > installed }
        skipped.add(versionCode.toString())
        prefs.edit().putStringSet(key, skipped).apply()
    }
}

internal class AppUpdates(private val app: MainActivity) {
    private class Check(val account: Account, var manual: Boolean)
    private data class Offer(val account: Account, val release: JSONObject, val manual: Boolean)

    private val pkg get() = app.packageName
    private val installed get() = app.packageManager.getPackageInfo(pkg, 0)
    private val prefs = app.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
    private var checking: Check? = null
    private var downloading = false
    private var awaitingFocus: Offer? = null
    private var afterPermission: Pair<Account, File>? = null

    fun page(): View = with(app) {
        val box = padded()
        val head = padded().apply { background = shape(panel, 20) }
        head.addView(medium("TimePin", 25))
        head.addView(text("安卓版本 " + installed.versionName + "（" + installed.code() + "）"))
        head.addView(text("作者  " + getString(R.string.timepin_author), 14, muted))
        box.addView(head)
        val account = Account.read(this)
        val status = if (account == null) "登录服务器后可检查更新" else "从已连接的服务器获取"
        box.addView(settingRow("检查更新", R.drawable.ic_sync, groupInk(SettingGroup.ABOUT)) { check(true) })
        box.addView(text(status, 13, muted))
        box
    }

    fun showAvailableUpdate() {
        val (account, release, manual) = awaitingFocus ?: return
        if (Account.read(app) != account || app.isFinishing || app.isDestroyed) {
            awaitingFocus = null
            return
        }
        val skipped = !manual && UpdatePrompts.isSkipped(app, account, release.getLong("versionCode"))
        if (!skipped && !app.hasWindowFocus()) return
        awaitingFocus = null
        rememberCheck(account)
        if (!skipped) showRelease(account, release)
    }

    fun foreground() {
        val pending = afterPermission
        if (pending != null) {
            afterPermission = null
            if (Account.read(app) == pending.first && app.packageManager.canRequestPackageInstalls()) install(pending.second)
            return
        }
        check(false)
    }

    // Preserve the foreground-check timestamp used by existing installations.
    private fun checkedKey(account: Account) = account.origin + "/" + account.user

    private fun rememberCheck(account: Account) {
        prefs.edit().putLong(checkedKey(account), System.currentTimeMillis()).apply()
    }

    private fun check(manual: Boolean) {
        val account = Account.read(app)
        if (account == null) {
            if (manual) app.message("请先在「账号与同步」登录服务器")
            return
        }
        val active = checking
        if (active != null && active.account == account) {
            if (manual) active.manual = true
            return
        }
        if (downloading) {
            if (manual) app.message("正在下载更新")
            return
        }
        if (!manual && awaitingFocus?.account == account) {
            showAvailableUpdate()
            return
        }
        awaitingFocus = null
        val key = checkedKey(account)
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong(key, 0) in 0 until checkInterval) return
        val request = Check(account, manual)
        checking = request
        app.work(Store.net, { runCatching {
            account.api("releases/" + pkg + "/latest").optJSONObject("release")?.apply {
                require(getString("packageName") == pkg && getLong("versionCode") > 0 &&
                    getString("versionName").isNotBlank() && getLong("bytes") in 1..limit) { "更新信息无效" }
            }
        } }) { result ->
            if (checking !== request) return@work
            checking = null
            if (Account.read(app) != account) return@work
            result.onSuccess { r ->
                val current = installed
                val code = r?.getLong("versionCode")
                val newer = code != null && code > current.code()
                val matchesInstalled = code == current.code() && r.getString("versionName") == current.versionName
                if (r != null && (newer || request.manual && matchesInstalled)) {
                    // A dialog or another activity may own focus; opening the app again must
                    // still offer the update if this Activity is destroyed before it can show.
                    awaitingFocus = Offer(account, r, request.manual)
                    showAvailableUpdate()
                } else {
                    rememberCheck(account)
                    if (request.manual) app.message(if (r == null) "服务器尚未发布此应用的安装包" else "服务器没有比当前版本更新的安装包")
                }
            }.onFailure {
                // Retry transient failures on a later foreground entry.
                prefs.edit().putLong(key, now - checkInterval + 5 * 60 * 1000L).apply()
                if (request.manual) app.message(if (it is HttpFailure && it.status == 404) "此服务器尚未支持应用更新" else it.message ?: "检查更新失败")
            }
        }
    }

    private fun showRelease(account: Account, release: JSONObject) {
        val name = release.getString("versionName")
        val code = release.getLong("versionCode")
        val notes = (release.opt("notes") as? String).orEmpty().trim()
        val details = with(app) {
            column().apply {
                setPadding(dp(24), dp(10), dp(24), dp(12))
                addView(medium("更新说明", 16))
                addView(text(notes.ifEmpty { "此版本未提供更新说明" }, 15, if (notes.isEmpty()) muted else ink).apply {
                    setPadding(0, dp(8), 0, dp(14))
                    setLineSpacing(dp(2).toFloat(), 1f)
                })
                val size = "%.1f MiB".format(release.getLong("bytes") / 1048576.0)
                addView(text("$name（$code） · $size\n${account.endpoint}", 13, muted))
            }
        }
        val dialog = app.calendarDialog().setView(app.scroll(details))
        if (code == installed.code()) {
            dialog.setTitle("当前已是最新版本").setPositiveButton("关闭", null).show()
            return
        }
        dialog.setTitle("发现新版本 " + name)
            .setNeutralButton("跳过此版本") { _, _ ->
                runCatching { UpdatePrompts.skip(app, account, release.getLong("versionCode")) }
                    .onFailure { app.message(it.message ?: "跳过更新失败") }
            }
            .setNegativeButton("稍后", null).setPositiveButton("下载并安装") { _, _ ->
                if (downloading || Account.read(app) != account) return@setPositiveButton
                downloading = true
                app.message("正在从服务器下载安装包")
                app.work(Store.net, { runCatching { download(account, release) } }) { result ->
                    downloading = false
                    if (Account.read(app) != account) return@work
                    result.onSuccess { file ->
                        if (app.packageManager.canRequestPackageInstalls()) install(file)
                        else app.calendarDialog().setTitle("允许安装 TimePin 更新")
                            .setMessage("在系统设置中允许 TimePin 安装应用，返回后继续更新。")
                            .setNegativeButton("取消", null).setPositiveButton("打开系统设置") { _, _ ->
                                afterPermission = account to file
                                runCatching { app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + pkg))) }
                                    .onFailure { afterPermission = null; app.message("请在系统设置中允许 TimePin 安装应用") }
                            }.show()
                    }.onFailure { app.message(it.message ?: "下载失败") }
                }
            }.show()
    }

    @Suppress("DEPRECATION")
    internal fun download(account: Account, r: JSONObject): File {
        val code = r.getLong("versionCode")
        val size = r.getLong("bytes")
        val sha = r.getString("sha256")
        require(r.getString("packageName") == pkg && code > installed.code() && size in 1..limit &&
            sha.matches(Regex("[0-9a-f]{64}"))) { "更新信息无效" }
        val dir = File(app.cacheDir,"updates").apply { mkdirs() }
        val target = File(dir, sha + ".apk")
        val temp = File.createTempFile("download-", ".part", dir)
        val conn = URI(baseUrl(account.endpoint, calendarServer = true) + "/api/v1/releases/" + pkg + "/" + code + "/apk").toURL().openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 60000
            conn.setRequestProperty("Cookie", account.cookie)
            require(conn.responseCode == 200) { "此版本无法下载，请重新检查更新" }
            val hash = MessageDigest.getInstance("SHA-256")
            var received = 0L
            conn.inputStream.use { input -> temp.outputStream().use { output ->
                val buf = ByteArray(32768)
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    received += n
                    require(received <= size) { "安装包大小不符" }
                    hash.update(buf,0,n)
                    output.write(buf,0,n)
                }
            } }
            require(received == size && hash.digest().joinToString("") { "%02x".format(it) } == sha) { "安装包校验失败" }
            val (archive, current) = app.packageManager.readSignedUpdate(temp, pkg)
            require(archive.code() == code && archive.versionName == r.getString("versionName") && code > current.code()) {
                "安装包版本与发布信息不符，或手机已安装此版本"
            }
            check(temp.renameTo(target)) { "无法保存已校验的安装包" }
            dir.listFiles()?.filter { it != target && it.extension == "apk" }?.forEach { it.delete() }
            return target
        } finally { conn.disconnect(); temp.delete() }
    }

    private fun install(file: File) {
        val uri = Uri.Builder().scheme("content").authority(pkg + ".updates").appendPath(file.name).build()
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { app.message("无法打开系统安装器") }
    }
}
