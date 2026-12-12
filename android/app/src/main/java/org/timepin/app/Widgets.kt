package org.timepin.app

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.graphics.Typeface
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.time.*

object Widgets {
    private data class RenderSize(val width: Int, val height: Int, val portrait: Boolean, val date: LocalDate, val zone: ZoneId, val night: Int)
    private val rendered = java.util.concurrent.ConcurrentHashMap<Int, RenderSize>()

    private fun renderSize(c: Context, id: Int, now: ZonedDateTime): RenderSize {
        val o = AppWidgetManager.getInstance(c).getAppWidgetOptions(id)
        val portrait = c.resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        return RenderSize(
            o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
            o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT),
            portrait, now.toLocalDate(), now.zone, c.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
    }

    // Some launchers bind the host before delivering the provider callbacks.
    fun reconcile(c: Context, force: Boolean = false, installed: Map<Int, String> = WidgetDayReceiver.schedule(c)) {
        val now = ZonedDateTime.now()
        rendered.keys.retainAll(installed.keys)
        for ((id, type) in installed) {
            if (force || rendered[id] != renderSize(c,id,now)) render(c,id,type,now)
        }
    }
    const val PINNED = "org.timepin.WIDGET_PINNED"

    fun requestPin(c: Context, provider: ComponentName): Boolean {
        val manager = AppWidgetManager.getInstance(c)
        if (!manager.isRequestPinAppWidgetSupported) return false
        val ready =
            PendingIntent.getBroadcast(
                c,
                0,
                Intent(PINNED).setComponent(provider),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return manager.requestPinAppWidget(provider, null, ready)
    }

    private val cells = intArrayOf(R.id.d0, R.id.d1, R.id.d2, R.id.d3, R.id.d4, R.id.d5, R.id.d6)
    private val columns = intArrayOf(R.id.day_column_0, R.id.day_column_1, R.id.day_column_2,
        R.id.day_column_3, R.id.day_column_4, R.id.day_column_5, R.id.day_column_6)
    private val dateHeaders = intArrayOf(R.id.date_header_0, R.id.date_header_1, R.id.date_header_2,
        R.id.date_header_3, R.id.date_header_4, R.id.date_header_5, R.id.date_header_6)

    private fun prefs(c: Context) = c.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    fun selected(c: Context, id: Int) = prefs(c).getStringSet("books-" + id, null)?.toSet()

    fun installed(c: Context): Map<Int, String> {
        val manager = AppWidgetManager.getInstance(c)
        return buildMap {
            for ((type, name) in listOf(MonthWidget::class.java to "month", AgendaWidget::class.java to "agenda", FocusWidget::class.java to "focus")) {
                for (id in manager.getAppWidgetIds(ComponentName(c,type))) put(id,name)
            }
        }
    }

    fun save(c: Context, id: Int, ids: Set<String>) {
        prefs(c).edit().putStringSet("books-" + id, ids.toSet()).apply()
    }

    fun modes(kind: String) = when (kind) {
        "month" -> linkedMapOf("month" to "整月", "week" to "一周")
        "agenda" -> linkedMapOf("agenda" to "近七天", "day" to "指定日期")
        "focus" -> focusModes
        else -> error("未知组件")
    }

    fun viewMode(c: Context, id: Int, kind: String): String {
        val options = modes(kind)
        return prefs(c).getString("view-$id", null)?.takeIf { it in options } ?: options.keys.first()
    }

    fun setViewMode(c: Context, id: Int, kind: String, mode: String, date: LocalDate? = null) {
        require(mode in modes(kind)) { "组件不支持此视图" }
        val edit = prefs(c).edit().putString("view-$id", mode)
        if (date != null) {
            require(mode in setOf("week", "day"))
            if (date == LocalDate.now()) edit.remove("date-$id") else edit.putString("date-$id", date.toString())
        }
        edit.apply()
    }

    internal fun anchorDay(c: Context, id: Int, today: LocalDate): LocalDate =
        prefs(c).getString("date-$id", null)?.let(LocalDate::parse) ?: today

    fun drop(c: Context, id: Int) {
        Backdrops.drop(c,id)
        rendered.remove(id)
        prefs(c).edit().remove("books-" + id).remove("offset-" + id).remove("month-" + id)
            .remove("view-$id").remove("date-$id").apply()
    }

    internal fun displayedMonth(c: Context, id: Int, current: YearMonth): YearMonth {
        val p = prefs(c)
        p.getString("month-" + id, null)?.let { return YearMonth.parse(it) }
        // Older widgets saved the number of pages from the current month.
        if (!p.contains("offset-" + id)) return current
        val previous = current.plusMonths(p.getInt("offset-" + id, 0).toLong())
        val edit = p.edit().remove("offset-" + id)
        if (previous != current) edit.putString("month-" + id, previous.toString())
        edit.apply()
        return previous
    }

    fun move(c: Context, id: Int, step: Int, current: YearMonth = YearMonth.now()) {
        val target = displayedMonth(c, id, current).plusMonths(step.toLong())
        val edit = prefs(c).edit()
        if (target == current) edit.remove("month-" + id) else edit.putString("month-" + id, target.toString())
        edit.apply()
    }

    fun refresh(c: Context, changed: Set<String>? = null): Set<Int> {
        val refreshed = mutableSetOf<Int>()
        for ((id,kind) in installed(c)) {
            val choices = selected(c, id)
            if (changed == null || choices == null || choices.any { it in changed }) {
                render(c, id, kind)
                refreshed.add(id)
            }
        }
        return refreshed
    }

    fun render(c: Context, id: Int, month: Boolean, now: ZonedDateTime = ZonedDateTime.now()) =
        render(c, id, if (month) "month" else "agenda", now)

    fun render(c: Context, id: Int, kind: String, now: ZonedDateTime = ZonedDateTime.now()) {
        val month = kind == "month"
        val layoutSize = renderSize(c,id,now)
        val db = Store.get(c)
        db.initLocal()
        val books = db.accountBooks(c).filter { it.role != "none" }
        val choices = selected(c, id) ?: books.filter { it.visible }.map { it.id }.toSet()
        val mine = books.filter { it.id in choices }
        val today = now.toLocalDate()
        val currentMonth = YearMonth.from(today)
        val mode = viewMode(c, id, kind)
        val anchor = anchorDay(c,id,today)
        val ym = if (mode == "week") YearMonth.from(anchor) else if (month) displayedMonth(c, id, currentMonth) else currentMonth
        val display = MonthOptions.read(c)
        val lead = display.lead(ym.atDay(1))
        val first = when (mode) {
            "week" -> anchor.minusDays(display.lead(anchor).toLong())
            "day" -> anchor
            "month" -> ym.atDay(1).minusDays(lead.toLong())
            else -> today
        }
        val weeks = if (mode == "week") 1 else (ym.lengthOfMonth() + lead + 6) / 7
        val end = if (month) first.plusWeeks(weeks.toLong()) else first.plusDays(if (mode=="day") 1 else 7)
        val zone = now.zone
        val focus = if (kind == "focus") db.focusContent(mine,mode,today,zone) else null
        val slots = if (focus == null) db.agenda(mine, first, end, zone) else emptyList()
        val mgr = AppWidgetManager.getInstance(c)
        fun action(kind: String, day: LocalDate = today, slot: Slot? = null, target: String? = null): PendingIntent {
            val i =
                when (kind) {
                    "prev",
                    "next" -> Intent(c, if (month) MonthWidget::class.java else AgendaWidget::class.java).setAction("org.timepin.PAGE")
                    "setup" -> Intent(c, WidgetSettings::class.java)
                    else -> Intent(c, MainActivity::class.java).setAction("org.timepin.OPEN")
                }
            i.data =
                Uri.Builder()
                    .scheme("timepin")
                    .authority("widget")
                    .appendPath(id.toString())
                    .appendPath(kind)
                    .appendPath(day.toString())
                    .appendPath(target ?: slot?.id ?: "")
                    .build()
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra("step", if (kind == "prev") -1 else 1)
                .putExtra("day", day.toString())
                .putExtra("new", kind == "add" || kind == "quick")
                .putExtra("cal", target ?: slot?.cal ?: mine.firstOrNull()?.id)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (kind in listOf("prev", "next")) PendingIntent.getBroadcast(c, 0, i, flags)
            else PendingIntent.getActivity(c, 0, i, flags)
        }
        val width = layoutSize.width.takeIf { it > 0 } ?: 280
        val height = layoutSize.height.takeIf { it > 0 } ?: if (month) 245 else 205
        val narrow = width < 210
        val mini = height < 144
        val spec = Backdrops.resolve(c,id)
        val eventBackground = Backdrops.eventBackground(c, id)
        // Pre-31 RemoteViews cannot clip a title to its rounded outline via XML.
        // Carry the final pixels for those hosts; repeated colors share one small strip per render.
        val strips = mutableMapOf<Int, Bitmap>()
        fun RemoteViews.eventFill(fill: Int, title: Int, swatch: Int, plainInk: Int) {
            val useStrip = eventBackground && Build.VERSION.SDK_INT < 31
            setViewVisibility(fill, if (useStrip) View.VISIBLE else View.GONE)
            if (useStrip) {
                val bitmap = strips.getOrPut(swatch) {
                    val w = if (month && title != R.id.focus_title) 48 else 144
                    Bitmap.createBitmap(w, 16, Bitmap.Config.ARGB_8888).also {
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = swatch }
                        Canvas(it).drawRoundRect(0f, 0f, w.toFloat(), 16f, 3f, 3f, paint)
                    }
                }
                setImageViewBitmap(fill, bitmap)
                // Neutralize a filter left by a cached 0.15.8/9 layout.
                setInt(fill, "setColorFilter", Color.TRANSPARENT)
            }
            setInt(title, "setBackgroundColor", if (eventBackground && !useStrip) swatch else Color.TRANSPARENT)
            setTextColor(title, if (eventBackground) onColor(swatch) else plainInk)
        }
        val system = spec.mode == "system"
        // A distinct layout lets the host reinflate day/night resources even with our process stopped.
        val layout = if (system) {
            if (layoutSize.night == android.content.res.Configuration.UI_MODE_NIGHT_YES) {
                if (mini) R.layout.widget_system_night_mini else R.layout.widget_system_night
            } else if (mini) R.layout.widget_mini else R.layout.widget
        } else if (mini) R.layout.glass_widget_mini else R.layout.glass_widget
        val v = RemoteViews(c.packageName, layout)
        val endDate = end.minusDays(1)
        val paper = when (spec.mode) {
            "solid" -> Color.parseColor(spec.color)
            "system" -> c.getColor(R.color.widget_paper)
            "glass" -> Color.rgb(48,62,72)
            else -> 0xffdce5ef.toInt()
        }
        val preferredInk = if (onColor(paper) == Color.WHITE) 0xfff1f6fc.toInt() else 0xff1d3549.toInt()
        val ink = readableAccent(preferredInk,paper,onColor(paper))
        val muted = readableAccent(blend(ink,paper,.25f),paper,ink)
        val heading = focusModes[mode] ?: when(mode) { "week" -> "周历"; "day" -> "当日日程"; "month" -> "${ym.monthValue}月"; else -> "近期日程" }
        val subtitle =
            focus?.subtitle ?: if (mode == "month") "${ym.year} 年"
            else if (mode == "day") first.toString()
            else
                "${first.monthValue}.${first.dayOfMonth} — ${endDate.monthValue}.${endDate.dayOfMonth}"
        v.setTextViewText(R.id.heading, heading)
        if (!mini) v.setTextViewText(R.id.widget_subtitle, subtitle)
        v.setContentDescription(R.id.widget_open, "$heading，$subtitle")
        v.setOnClickPendingIntent(
            R.id.widget_open,
            action("open", first.takeUnless { mode=="month" } ?: ym.atDay(1)),
        )
        if (!mini) v.setViewVisibility(R.id.widget_subtitle, if (height < 145) View.GONE else View.VISIBLE)
        for ((view, act) in
            listOf(
                R.id.prev to "prev",
                R.id.next to "next",
                R.id.setup to "setup",
                R.id.add to "add",
            )) {
            v.setOnClickPendingIntent(view, action(act, if (mode in setOf("day","week")) anchor else today))
            if (!system) v.setInt(view, "setColorFilter", ink)
        }
        v.setViewVisibility(R.id.prev, if (mode=="agenda" || focus!=null) View.GONE else View.VISIBLE)
        v.setViewVisibility(R.id.next, if (mode=="agenda" || focus!=null) View.GONE else View.VISIBLE)
        v.removeAllViews(R.id.items)
        if (!system) {
            v.setInt(R.id.widget_surface,"setBackgroundResource",0)
            v.setViewVisibility(R.id.backdrop,View.VISIBLE)
            v.setInt(R.id.backdrop, "setBackgroundResource", 0)
            if (spec.mode == "solid") {
                v.setImageViewResource(R.id.backdrop, R.drawable.widget_surface)
                v.setInt(R.id.backdrop, "setColorFilter", paper)
            } else {
                v.setInt(R.id.backdrop, "setColorFilter", Color.TRANSPARENT)
                if (spec.mode == "glass") v.setImageViewResource(R.id.backdrop,R.drawable.widget_clear)
                else {
                    val source = if (Backdrops.read(c,id).mode == "follow") 0 else id
                    v.setImageViewBitmap(R.id.backdrop, Backdrops.widgetTexture(c, spec, source, width, height))
                }
            }
            v.setTextColor(R.id.heading,ink)
            if (!mini) v.setTextColor(R.id.widget_subtitle,muted)
            v.setTextColor(R.id.focus_title,ink)
        }
        v.setContentDescription(R.id.setup,"组件设置")
        if (focus != null) {
            val compact = height < 150
            val capacity = ((height - (if (mini) 46 else 77)) / (if (compact) 26 else 41)).coerceIn(1,20)
            val titleInset = (3 * c.resources.displayMetrics.density).toInt()
            val lines = focus.lines.ifEmpty { listOf(FocusLine("",focus.empty,"",today)) }
            for (line in lines.take(capacity)) {
                val row = RemoteViews(c.packageName, R.layout.widget_line)
                val showDetail = !compact && line.detail.isNotEmpty()
                val text = if (compact) line.compact else line.title
                row.setViewVisibility(R.id.agenda_day, if (line.prefix.isBlank()) View.GONE else View.VISIBLE)
                row.setViewVisibility(R.id.agenda_time, if (showDetail) View.VISIBLE else View.GONE)
                row.setViewVisibility(R.id.agenda_color, if (line.color == null || eventBackground) View.GONE else View.VISIBLE)
                row.setTextViewText(R.id.agenda_day,line.prefix)
                row.setTextViewText(R.id.line,text)
                row.setTextViewText(R.id.agenda_time,line.detail)
                row.setViewPadding(R.id.line,titleInset,0,titleInset,0)
                if (narrow) row.setTextViewTextSize(R.id.line,TypedValue.COMPLEX_UNIT_SP,12f)
                if (!system) {
                    row.setTextColor(R.id.agenda_day,muted)
                    row.setTextColor(R.id.agenda_time,muted)
                    row.setTextColor(R.id.line,ink)
                }
                if (line.color != null) {
                    row.setInt(R.id.agenda_color,"setColorFilter",readableAccent(line.color,paper,ink))
                    row.eventFill(R.id.event_fill,R.id.line,line.color,if (system) c.getColor(R.color.widget_ink) else ink)
                } else {
                    row.setInt(R.id.line,"setBackgroundColor",Color.TRANSPARENT)
                    row.setViewVisibility(R.id.event_fill,View.GONE)
                }
                row.setContentDescription(R.id.agenda_row,listOf(line.prefix,line.title,line.detail).filter(String::isNotBlank).joinToString("，"))
                val command = when {
                    line.create -> "quick"
                    mine.isEmpty() || mode == "quick" -> "setup"
                    else -> "select"
                }
                row.setOnClickPendingIntent(R.id.agenda_row,action(command,line.day,target=line.calendar))
                v.addView(R.id.items,row)
            }
        } else if (month) {
            val density = c.resources.displayMetrics
            val holidays = DateNotes.holidays(c, display.region(c))
            val padding = AppWidgetHostView.getDefaultPaddingForWidget(c, ComponentName(c, MonthWidget::class.java), null)
            val gridWidthPx = (width - (if (mini) 12 else 22) - (if (display.weekNumbers) 16 else 0)) *
                density.density - padding.left - padding.right
            val columnInset = c.resources.getDimensionPixelSize(R.dimen.widget_day_inset)
            val cellPx = (gridWidthPx / 7f - 2 * columnInset - 2f).coerceAtLeast(1f)
            val showWeekdays = height >= 128
            val gridHeight = height - (padding.top + padding.bottom) / density.density -
                (if (mini) 29 else 60) - (if (showWeekdays) 16 else 0)
            val rowHeight = gridHeight / weeks
            var daySp = (display.fontSize - if (rowHeight < 18) 5 else 2).toFloat()
            val paint =
                TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, daySp, density)
                }
            if (rowHeight >= 20f) {
                val scale = (rowHeight * density.density / (2 * (paint.fontSpacing + 2))).coerceAtMost(1f)
                daySp = (daySp * scale).coerceAtLeast(8f)
                paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, daySp, density)
            }
            val notePaint = TextPaint(paint).apply { textSize *= .75f }
            val captionPaint = TextPaint(paint).apply { textSize *= .83f }
            val lineHeight = kotlin.math.ceil(paint.descent() - paint.ascent()) + 1f
            val captionHeight = kotlin.math.ceil(captionPaint.descent() - captionPaint.ascent()) + 1f
            val captions = ((rowHeight * density.density - lineHeight) / captionHeight).toInt().coerceIn(0, 3)
            fun caption(slot: Slot, lines: Int): CharSequence {
                val range = slot.span.label(zone)
                if (range.isEmpty()) return WidgetCaptions.allDay(slot.title, captionPaint, cellPx, lines)
                val compact = range.replace(":00–", "–").removeSuffix(":00")
                return if (captionPaint.measureText(compact) <= cellPx) compact
                else range.substringBefore('–')
            }
            val visible = mutableMapOf<LocalDate, MutableList<Slot>>()
            for (slot in slots.sortedWith(byAddition)) {
                val (start, last) = slot.span.daysIn(zone)
                var day = maxOf(first, start)
                while (day < end && day <= last) {
                    val cell = visible.getOrPut(day) { mutableListOf() }
                    if (cell.size < 2) cell.add(slot)
                    day = day.plusDays(1)
                }
            }
            val focusDay = if (captions == 0) {
                val dates = visible.keys.filter { YearMonth.from(it) == ym }
                dates.filter { it >= today }.minOrNull() ?: dates.maxOrNull()
            } else null
            val dateSp = if (focusDay == null) daySp else
                minOf(daySp, daySp * (gridHeight - 16) * density.density / (weeks * lineHeight)).coerceAtLeast(6f)
            val head = RemoteViews(c.packageName, R.layout.widget_weekdays)
            for ((k, view) in cells.withIndex()) {
                head.setTextViewText(view, display.weekdays[k].toString())
                if (!system) head.setTextColor(view, muted)
                head.setTextViewTextSize(
                    view,
                    TypedValue.COMPLEX_UNIT_SP,
                    (display.fontSize - 4).toFloat(),
                )
            }
            head.setViewVisibility(
                R.id.week_number,
                if (display.weekNumbers) View.VISIBLE else View.GONE,
            )
            if (showWeekdays) v.addView(R.id.items, head)
            val lightTodayBadge = onColor(paper) == Color.WHITE
            val todayDrawable = if (lightTodayBadge) R.drawable.glass_today else R.drawable.widget_today
            val todayInk = if (lightTodayBadge) c.getColor(R.color.widget_today) else Color.WHITE
            val dateInk = if (system) c.getColor(R.color.widget_ink) else ink
            val otherMonthInk = if (system) c.getColor(R.color.widget_muted) else muted
            for (w in 0 until weeks) {
                val weekStart = first.plusWeeks(w.toLong())
                val hasLabels = captions > 0 && (0..6).any { weekStart.plusDays(it.toLong()) in visible }
                val currentWeek = today in weekStart..weekStart.plusDays(6)
                val useColumns = hasLabels || currentWeek
                val weekLayout = when {
                    currentWeek -> R.layout.widget_week_today
                    hasLabels -> R.layout.widget_week_events
                    else -> R.layout.widget_week
                }
                val week = RemoteViews(c.packageName, weekLayout)
                week.setViewVisibility(
                    R.id.week_number,
                    if (display.weekNumbers) View.VISIBLE else View.GONE,
                )
                week.setTextViewText(
                    R.id.week_number,
                    display.week(first.plusWeeks(w.toLong())).toString(),
                )
                if (!system) week.setTextColor(R.id.week_number, muted)
                week.setTextViewTextSize(
                    R.id.week_number,
                    TypedValue.COMPLEX_UNIT_SP,
                    (display.fontSize - 5).toFloat(),
                )
                for (d in 0..6) {
                    val day = first.plusDays((w * 7 + d).toLong())
                    val isToday = day == today
                    val events = visible[day].orEmpty()
                    val note = DateNotes.label(day, holidays, display)
                    // Keep two lines for an all-day shift that wraps on narrow launchers.
                    val noteBelow = note.isNotEmpty() && captions > minOf(2, events.size * 2)
                    val captionLines = captions - if (noteBelow) 1 else 0
                    val eventDot = captions == 0 && events.isNotEmpty()
                    val separateNote = isToday && (note.isNotEmpty() || eventDot)
                    val span = SpannableStringBuilder().apply {
                        append(day.dayOfMonth.toString())
                        if (isToday) setSpan(StyleSpan(Typeface.BOLD), 0, length, 0)
                        if (!isToday && note.isNotEmpty()) {
                            val noteStart = length
                            val space = if (noteBelow) cellPx else
                                (cellPx - paint.measureText(day.dayOfMonth.toString() + " "))
                                    .coerceAtLeast(0f)
                            append(
                                (if (noteBelow) "\n" else " ") +
                                    android.text.TextUtils.ellipsize(
                                        note,
                                        notePaint,
                                        space,
                                        android.text.TextUtils.TruncateAt.END,
                                    )
                            )
                            setSpan(RelativeSizeSpan(.75f), noteStart, length, 0)
                            setSpan(ForegroundColorSpan(otherMonthInk), noteStart, length, 0)
                        }
                        if (!isToday && eventDot) append("·")
                    }
                    if (separateNote) {
                        val annotation = RemoteViews(c.packageName, R.layout.widget_day_note)
                        annotation.setTextViewText(R.id.widget_day_note, note + if (eventDot) "·" else "")
                        annotation.setTextViewTextSize(R.id.widget_day_note, TypedValue.COMPLEX_UNIT_SP, dateSp * .75f)
                        annotation.setTextColor(R.id.widget_day_note, otherMonthInk)
                        if (!noteBelow) {
                            // Share a baseline with the smaller annotation on compact widgets.
                            week.setInt(cells[d], "setMinWidth", 0)
                            week.setViewPadding(cells[d], columnInset, 0, columnInset, 0)
                            annotation.setViewPadding(R.id.widget_day_note, columnInset, 0, 0, 0)
                        }
                        week.addView(if (noteBelow) columns[d] else dateHeaders[d], annotation)
                    }
                    val shown = events.take(minOf(2, captionLines))
                    var available = captionLines
                    shown.forEachIndexed { index, slot ->
                        val label = caption(slot, available - (shown.lastIndex - index))
                        val swatch = slot.colorArgb
                        val band = RemoteViews(c.packageName, R.layout.widget_event_label)
                        band.setTextViewText(R.id.line, label)
                        band.setTextViewTextSize(R.id.line, TypedValue.COMPLEX_UNIT_SP, daySp * .83f)
                        band.eventFill(R.id.event_fill, R.id.line, swatch, readableAccent(swatch, paper, ink))
                        week.addView(columns[d], band)
                        available -= 1 + label.count { it == '\n' }
                    }
                    week.setTextViewText(cells[d], span)
                    week.setTextViewTextSize(
                        cells[d],
                        TypedValue.COMPLEX_UNIT_SP,
                        dateSp,
                    )
                    val dayTarget = if (useColumns) columns[d] else cells[d]
                    // Hosts may reapply a previous day, including the older whole-column highlight.
                    if (useColumns) week.setInt(dayTarget, "setBackgroundResource", 0)
                    week.setInt(cells[d], "setBackgroundResource", if (isToday) todayDrawable else 0)
                    week.setTextColor(cells[d], when {
                        isToday -> todayInk
                        day.month != ym.month -> otherMonthInk
                        else -> dateInk
                    })
                    week.setContentDescription(
                        dayTarget,
                        (listOf(day.toString(), if (isToday) "今天" else "", note).filter { it.isNotEmpty() } +
                                events.map { it.title })
                            .joinToString("，"),
                    )
                    week.setOnClickPendingIntent(dayTarget, action("select", day))
                }
                v.addView(R.id.items, week)
            }
            v.setViewVisibility(R.id.focus_title, if (focusDay == null) View.GONE else View.VISIBLE)
            v.setViewVisibility(R.id.focus_fill, View.GONE)
            if (focusDay != null) {
                val slot = visible.getValue(focusDay).first()
                v.setTextViewText(R.id.focus_title, "${focusDay.monthValue}/${focusDay.dayOfMonth}  ${slot.title}")
                v.eventFill(R.id.focus_fill, R.id.focus_title, slot.colorArgb, ink)
                v.setOnClickPendingIntent(R.id.focus_title, action("select", focusDay))
            }
        } else {
            val compact = height < 160
            val titleSp = if (narrow) 13f else 14f
            val metrics = c.resources.displayMetrics
            val titlePaint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, titleSp, metrics)
            }
            val hostPadding = AppWidgetHostView.getDefaultPaddingForWidget(c, ComponentName(c, AgendaWidget::class.java), null)
            val titleInset = if (eventBackground) (3 * metrics.density).toInt() else 0
            val titleWidth = ((width - (if (mini) 10 else 18) - 6 - 37 - 11) * metrics.density -
                hostPadding.left - hostPadding.right - 2 * titleInset - 2f).coerceAtLeast(1f)
            val capacity =
                ((height - (if (compact) 66 else 78)) / (if (compact) 26 else 41)).coerceIn(1, 20)
            if (slots.isEmpty()) {
                val empty = RemoteViews(c.packageName, R.layout.widget_line)
                for (view in listOf(R.id.agenda_day, R.id.agenda_color, R.id.agenda_time)) empty
                    .setViewVisibility(view, View.GONE)
                empty.setTextViewText(R.id.line, if (mine.isEmpty()) "请选择日历" else if(mode=="day") "当天没有日程" else "近七天没有日程")
                empty.setInt(R.id.line, "setBackgroundColor", Color.TRANSPARENT)
                if (!system) empty.setTextColor(R.id.line,ink)
                empty.setOnClickPendingIntent(
                    R.id.agenda_row,
                    action(if (mine.isEmpty()) "setup" else "open"),
                )
                v.addView(R.id.items, empty)
            }
            for (s in slots.take(capacity)) {
                val row = RemoteViews(c.packageName, R.layout.widget_line)
                val day = maxOf(first, s.span.daysIn(zone).first)
                val date =
                    when (day) {
                        today -> "今天"
                        today.plusDays(1) -> "明天"
                        else -> "${day.monthValue}/${day.dayOfMonth}"
                    }
                val time = s.span.label(zone).ifEmpty { "全天" }
                val swatch = s.colorArgb
                val color = readableAccent(swatch, paper, ink)
                if (!system) row.setTextColor(R.id.agenda_day,muted)
                if (!system) row.setTextColor(R.id.agenda_time,muted)
                row.setInt(R.id.agenda_color, "setColorFilter", color)
                row.setTextViewText(R.id.agenda_day, date)
                val shift = if (s.span.kind == "date") WidgetCaptions.shiftTitle(s.title, titlePaint, titleWidth, 1) else null
                val label = shift ?: if (compact) s.title + "  " + time else s.title
                row.setTextViewText(R.id.line, label)
                row.eventFill(R.id.event_fill, R.id.line, swatch,
                    if (system) c.getColor(R.color.widget_ink) else ink)
                row.setViewPadding(R.id.line, titleInset, 0, titleInset, 0)
                row.setViewVisibility(R.id.agenda_color, if (eventBackground) View.INVISIBLE else View.VISIBLE)
                if (compact) row.setViewVisibility(R.id.agenda_time, View.GONE)
                else row.setTextViewText(R.id.agenda_time, time)
                if (narrow) row.setTextViewTextSize(R.id.line, TypedValue.COMPLEX_UNIT_SP, titleSp)
                row.setContentDescription(R.id.agenda_row, "$date，${s.title}，$time")
                row.setOnClickPendingIntent(R.id.agenda_row, action("select", day, s))
                v.addView(R.id.items, row)
            }
        }
        mgr.updateAppWidget(id, v)
        rendered[id] = layoutSize
    }
}

open class CalendarWidget : AppWidgetProvider() {
    private val kind get() = when(this) {
        is MonthWidget -> "month"
        is FocusWidget -> "focus"
        else -> "agenda"
    }
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == "org.timepin.PAGE") {
            val id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
            if (
                AppWidgetManager.getInstance(c).getAppWidgetInfo(id)?.provider !=
                    ComponentName(c, javaClass)
            )
                return
            update(c, intArrayOf(id), i.getIntExtra("step", 0).coerceIn(-1, 1))
        } else if (i.action == Widgets.PINNED) {
            val ids = AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, javaClass))
            if (ids.isNotEmpty()) update(c, ids)
        } else super.onReceive(c, i)
    }

    private fun update(c: Context, ids: IntArray, monthStep: Int = 0) {
        val p = goAsync()
        Store.io.execute {
            try {
                for (id in ids) {
                    if (monthStep != 0) {
                        val mode = Widgets.viewMode(c,id,kind)
                        when (mode) {
                            "week", "day" -> Widgets.setViewMode(c,id,kind,mode,
                                Widgets.anchorDay(c,id,LocalDate.now()).plusDays(monthStep.toLong() * if (mode=="week") 7 else 1))
                            "month" -> Widgets.move(c, id, monthStep)
                        }
                    }
                    Widgets.render(c, id, kind)
                }
            } finally {
                p.finish()
            }
        }
    }

    override fun onEnabled(c: Context) {
        WidgetDayReceiver.schedule(c, keepPending = true)
    }

    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        WidgetDayReceiver.schedule(c, keepPending = true)
        update(c, ids)
    }

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, o: Bundle) =
        update(c, intArrayOf(id))

    override fun onDeleted(c: Context, ids: IntArray) {
        ids.forEach { Widgets.drop(c, it) }
    }

    override fun onDisabled(c: Context) {
        WidgetDayReceiver.schedule(c, keepPending = true)
    }
}

class MonthWidget : CalendarWidget()

class AgendaWidget : CalendarWidget()

class WidgetSettings : Activity() {
    override fun onCreate(state: Bundle?) {
        installCalendarTheme()
        theme.applyStyle(R.style.WidgetSettingsOverlay,true)
        super.onCreate(state)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
        val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)
        if (info == null || info.provider.packageName != packageName) {
            finish()
            return
        }
        Store.io.execute {
            val db = Store.get(this)
            db.initLocal()
            val books = db.accountBooks(this).filter { it.role != "none" }
            val prior = Widgets.selected(this, id)
            val marks =
                BooleanArray(books.size) { prior?.contains(books[it].id) ?: books[it].visible }
            runOnUiThread {
                val kind = Widgets.installed(this)[id] ?: run { finish(); return@runOnUiThread }
                val dialog = calendarDialog()
                    .setTitle("此组件显示的日历")
                    .setMultiChoiceItems(books.map { it.name }.toTypedArray(), marks) { _, i, v ->
                        marks[i] = v
                    }
                    .setNegativeButton("取消") { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .setPositiveButton("保存") { _, _ ->
                        Widgets.save(
                            this,
                            id,
                            books.filterIndexed { i, _ -> marks[i] }.map { it.id }.toSet(),
                        )
                        Store.io.execute {
                            Widgets.render(this,id,kind)
                            runOnUiThread {
                                setResult(
                                    RESULT_OK,
                                    Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id),
                                )
                                finish()
                            }
                        }
                    }
                    .apply { setNeutralButton(if (kind=="focus") "模式与外观" else "组件外观", null) }
                    .show()
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    startActivity(Intent(this,BackdropActivity::class.java).putExtra("widgetId",id))
                }
            }
        }
    }
}
