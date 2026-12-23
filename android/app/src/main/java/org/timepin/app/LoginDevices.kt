package org.timepin.app

import android.widget.LinearLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val loginTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal fun MainActivity.loginDevices(account: Account) {
    val app = this
    detailSheet("登录设备") { box, dialog ->
        val list = column()
        box.addView(text("每次登录单独列出。使用时自动续期，连续 90 天未使用需重新登录。", 14, muted)
            .apply { setPadding(0, dp(10), 0, dp(6)) })
        box.addView(list)
        fun time(seconds: Long) = loginTime.format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))
        fun load(target: String? = null, operationId: String = uid()) {
            list.removeAllViews()
            list.addView(text(if (target == null) "正在读取登录记录…" else "正在退出…", 14, muted))
            work(Store.net, {
                runCatching {
                    check(Account.read(app) == account)
                    if (target != null) account.api("manage", obj(
                        "op" to "session.revoke", "target" to target, "operationId" to operationId
                    ))
                    account.api("manage", obj("op" to "session.detail")).getJSONArray("devices").objects()
                }
            }) { result ->
                if (!dialog.isShowing) return@work
                if (Account.read(app) != account) {
                    dialog.dismiss()
                    return@work
                }
                list.removeAllViews()
                val devices = result.getOrElse { error ->
                    val code = (error as? HttpFailure)?.status
                    list.addView(text(when (code) {
                        400 -> "请将日历服务器升级到 1.0.3 或更高版本。"
                        401 -> "登录已失效，请重新登录。"
                        404 -> "这次登录已失效，请刷新列表。"
                        else -> "无法获取登录设备，请检查网络连接。"
                    }, 14, muted))
                    if (code == 404) list.addView(button("刷新列表") { load() })
                    else if (code != 400 && code != 401) list.addView(button("重试") { load(target, operationId) })
                    return@work
                }
                if (target != null) message("已退出所选登录")
                fun ask(id: String, title: String) {
                    calendarDialog().setTitle(title)
                        .setMessage("退出后需要重新登录。离线设备联网后生效，未提交的草稿会保留。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确认退出") { _, _ -> load(id) }.show()
                }
                for (device in devices) {
                    val name = device.getString("name")
                    val created = time(device.getLong("created"))
                    val item = row().apply {
                        setPadding(dp(12), dp(13), dp(9), dp(13))
                        background = shape(blend(panel, green, .08f), 16)
                    }
                    val info = column()
                    info.addView(medium(name, 15))
                    info.addView(text("最近使用 " + time(device.getLong("lastUsed")), 12, muted))
                    info.addView(text("登录于 $created", 12, muted))
                    item.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    if (device.getBoolean("current")) item.addView(medium("当前设备", 13, green))
                    else item.addView(button("退出") {
                        ask(device.getString("id"), "退出 $name？\n登录于 $created")
                    })
                    list.addView(item, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                }
                if (devices.size > 1) list.addView(button("退出其他所有设备") {
                    ask("*", "仅保留当前登录？")
                })
                else list.addView(text("没有其他登录设备", 13, muted).apply { setPadding(0, dp(14), 0, dp(8)) })
            }
        }
        load()
    }
}
