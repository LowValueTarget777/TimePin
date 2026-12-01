package org.timepin.app

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ListPopupWindow
import android.os.Build
import android.text.InputType
import java.util.Locale

private fun MainActivity.pick(
    title: String,
    values: List<String>,
    selected: Int,
    save: (Int) -> Unit,
) {
    calendarDialog()
        .setTitle(title)
        .setSingleChoiceItems(values.toTypedArray(), selected) { dialog, index ->
            dialog.dismiss()
            save(index)
        }
        .setNegativeButton("取消", null)
        .show()
}

private fun MainActivity.saveDisplay(value: MonthOptions) {
    MonthOptions.save(this, value)
    work(fn = { Widgets.refresh(this) }) { reload() }
}

internal fun MainActivity.monthSettings(item: (String, Int, () -> Unit) -> View) {
    val value = MonthOptions.read(this)
    val icon = R.drawable.ic_calendar
    val sunday = value.weekStart == "sunday"
    item("每周第一天 · " + if (sunday) "周日" else "周一", icon) {
        pick("每周第一天", listOf("周日", "周一"), if (sunday) 0 else 1) {
            saveDisplay(value.copy(weekStart = if (it == 0) "sunday" else "monday"))
        }
    }
    val lang = resources.configuration.locales[0]
    fun name(code: String) = Locale("", code).getDisplayCountry(lang).ifEmpty { code }
    val system = "跟随系统地区 · " + name(value.copy(holidayRegion = "system").region(this))
    val region =
        when (value.holidayRegion) {
            "system" -> system
            "off" -> "关闭"
            else -> name(value.holidayRegion)
        }
    item("节假日 · " + region, icon) {
        val codes = listOf("system", "off") + DateNotes.regions(this).sortedBy { name(it) }
        pick(
            "节假日地区",
            listOf(system, "关闭") + codes.drop(2).map(::name),
            codes.indexOf(value.holidayRegion),
        ) {
            saveDisplay(value.copy(holidayRegion = codes[it]))
        }
    }
    val lunarMode = if (!value.lunar) 0 else if (value.lunarFormat == "numeric") 2 else 1
    val formats = listOf("关闭", "中文 · 廿五", "数字 · 11/25")
    lateinit var lunarRow: View
    lunarRow = item("农历 · " + formats[lunarMode], R.drawable.ic_lunar) {
        ListPopupWindow(this).apply {
            anchorView = lunarRow
            isModal = true
            setContentWidth(minOf(lunarRow.width, dp(220)))
            setDropDownGravity(android.view.Gravity.END)
            setBackgroundDrawable(windowSurface(14))
            setAdapter(ArrayAdapter(this@monthSettings,android.R.layout.simple_list_item_single_choice,formats))
            setOnItemClickListener { _, _, index, _ ->
                dismiss()
                saveDisplay(value.copy(lunar = index != 0, lunarFormat = if (index == 2) "numeric" else "text"))
            }
            show()
            listView?.choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            listView?.setItemChecked(lunarMode,true)
        }
    }
    item("周数 · " + if (value.weekNumbers) "显示" else "隐藏", R.drawable.ic_list) {
        saveDisplay(value.copy(weekNumbers = !value.weekNumbers))
    }
    val sizes = listOf(12, 14, 16, 18)
    val labels = listOf("小", "标准", "大", "特大")
    item("月历字号 · " + labels[sizes.indexOf(value.fontSize)], R.drawable.ic_sliders) {
        pick("月历字号", labels, sizes.indexOf(value.fontSize)) {
            saveDisplay(value.copy(fontSize = sizes[it]))
        }
    }
}

internal fun MainActivity.reminderSettings(item: (String, Int, () -> Unit) -> Unit) {
    val on = Reminders.enabled(this)
    item("参与范围与每日摘要", R.drawable.ic_clock) {
        val account = Account.read(this)
        val old = Reminders.options(this,account)
            val box=padded()
            val only=android.widget.CheckBox(this).apply { text="只提醒我参与的日程"; isChecked=old.participantsOnly }
            val digest=field("每日摘要时间，如 08:30（留空关闭）",old.digestTime)
            box.addView(only); box.addView(digest)
            form("参与范围与每日摘要",box,"保存") { dialog ->
                val clock=digest.text.toString().trim()
                require(clock.isEmpty() || clock.matches(Regex("([01][0-9]|2[0-3]):[0-5][0-9]"))) { "请使用 24 小时时间，例如 08:30" }
                val value=Reminders.Options(only.isChecked,clock).json()
                work(Store.net,{
                    require(Account.read(this)==account) { "账号已切换" }
                    val saved=account?.api("workspace",value.copyJson().put("op","notification.save").put("operationId",uid())) ?: value
                    check(Account.read(this)==account) { "账号已切换" }
                    Reminders.acceptOptions(this,account,saved)
                }) { dialog.dismiss(); reload() }
            }
    }
    item("日程通知 · " + if (on) "开" else "关", R.drawable.ic_clock) {
        if (
            !on &&
                Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        )
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        else {
            Reminders.configure(this, on = !on)
            reload()
        }
    }
    val manager = getSystemService(android.app.NotificationManager::class.java)
    if (on) {
        val blocked =
            !manager.areNotificationsEnabled() ||
                manager.getNotificationChannel("calendar-events")?.importance ==
                    android.app.NotificationManager.IMPORTANCE_NONE
        item(if (blocked) "系统已关闭通知 · 查看系统设置" else "系统通知设置", R.drawable.ic_sliders) {
            startActivity(
                android.content
                    .Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }
    }
    val minutes = Reminders.minutes(this)
    item("提前时间 · " + (if (minutes == 0) "准时" else "${minutes} 分钟"), R.drawable.ic_clock) {
        val f = padded()
        val input =
            field("提前分钟数", minutes.toString()).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        f.addView(text("0 表示准时提醒，最多提前 7 天。全天日程以当天 09:00 为基准。"))
        f.addView(input)
        form("提前通知时间", f, "保存") { d ->
            Reminders.configure(this, advance = input.text.toString().toInt())
            d.dismiss()
            reload()
        }
    }
    item("选择提醒日历", R.drawable.ic_calendar) {
        val available = books.filter { it.role != "none" }
        val excluded = Reminders.muted(this).toMutableSet()
        calendarDialog()
            .setTitle("选择提醒日历")
            .setMultiChoiceItems(
                available.map { it.name }.toTypedArray(),
                BooleanArray(available.size) { available[it].id !in excluded },
            ) { _, i, enabled ->
                if (enabled) excluded.remove(available[i].id) else excluded.add(available[i].id)
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                Reminders.configure(this, excluded = excluded)
                reload()
            }
            .show()
    }
}
