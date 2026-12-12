package calendar

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// ICSEntry carries an external series identity, never a local user's credentials.
type ICSEntry struct {
	UID   string
	Event Event
}

var icsDays = []string{"SU", "MO", "TU", "WE", "TH", "FR", "SA"}

const icsTime = "20060102T150405"

var escapeICAL = strings.NewReplacer("\\", "\\\\", "\r\n", "\\n", "\r", "\\n", "\n", "\\n", ";", "\\;", ",", "\\,")
var unescapeICAL = strings.NewReplacer("\\\\", "\\", "\\N", "\n", "\\n", "\n", "\\;", ";", "\\,", ",")

func icalDate(key string, s Span, stamp string) string {
	if s.Kind == "date" {
		return key + ";VALUE=DATE:" + strings.ReplaceAll(stamp, "-", "")
	}
	t, _ := time.Parse(time.RFC3339, stamp)
	if s.Zone == "UTC" {
		return key + ":" + t.UTC().Format(icsTime+"Z")
	}
	return key + ";TZID=" + s.Zone + ":" + t.Format(icsTime)
}

// Fold without splitting a UTF-8 character. Continuations have a one-byte prefix.
func EncodeICS(items []ICSEntry) (string, error) {
	var out strings.Builder
	var invalid bool
	line := func(k string) {
		if strings.ContainsAny(k, "\x00\r\n") {
			invalid = true
			return
		}
		for size := 75; len(k) > size; size = 74 {
			n := size
			for n > 0 && !utf8.RuneStart(k[n]) {
				n--
			}
			if n == 0 {
				invalid = true
				return
			}
			out.WriteString(k[:n])
			out.WriteString("\r\n ")
			k = k[n:]
		}
		out.WriteString(k)
		out.WriteString("\r\n")
	}
	line("BEGIN:VCALENDAR")
	line("VERSION:2.0")
	line("PRODID:-//TimePin//Calendar 1//EN")
	line("CALSCALE:GREGORIAN")
	for _, item := range items {
		e := item.Event
		if item.UID == "" || !utf8.ValidString(item.UID) {
			return "", fmt.Errorf("缺少 UID")
		}
		b, err := e.Span.bounds()
		if err != nil {
			return "", err
		}
		header := func(span Span) {
			line("BEGIN:VEVENT")
			line("UID:" + escapeICAL.Replace(item.UID))
			// Stable data for HTTP validators even when a resource is read repeatedly.
			line("DTSTAMP:" + b.start.UTC().Format(icsTime+"Z"))
			line(icalDate("DTSTART", span, span.Start))
			line(icalDate("DTEND", span, span.End))
			line("SUMMARY:" + escapeICAL.Replace(e.Title))
			if e.Notes != "" {
				line("DESCRIPTION:" + escapeICAL.Replace(e.Notes))
			}
			if e.Location != "" {
				line("LOCATION:" + escapeICAL.Replace(e.Location))
			}
			if e.URL != "" {
				line("URL:" + e.URL)
			}
			if e.Color != "" {
				line("X-TIMEPIN-COLOR:" + e.Color)
			}
		}
		header(e.Span)
		if r := e.Repeat; r != nil {
			rule := "RRULE:FREQ=" + strings.ToUpper(r.Frequency) + ";INTERVAL=" + strconv.Itoa(r.Interval)
			if r.WeekOrdinal != nil && *r.WeekOrdinal != 0 {
				rule += ";BYDAY=" + strconv.Itoa(*r.WeekOrdinal) + icsDays[b.first.Weekday()]
			}
			if r.Until != "" {
				if e.Span.Kind == "date" {
					rule += ";UNTIL=" + strings.ReplaceAll(r.Until, "-", "")
				} else {
					last, err := time.ParseInLocation(time.DateOnly, r.Until, b.start.Location())
					if err != nil {
						return "", err
					}
					rule += ";UNTIL=" + last.AddDate(0, 0, 1).Add(-time.Second).UTC().Format(icsTime+"Z")
				}
			}
			line(rule)
		}
		extra := Event{Shift: e.Shift, ShiftVersion: e.ShiftVersion, DetailsVersion: e.DetailsVersion, ReminderMinutes: e.ReminderMinutes, Checklist: e.Checklist, Countdown: e.Countdown, Pinned: e.Pinned}
		if extra.Shift != nil || extra.ShiftVersion != 0 || extra.DetailsVersion != 0 || extra.ReminderMinutes != nil || len(extra.Checklist) > 0 || extra.Countdown || extra.Pinned {
			data, err := json.Marshal(extra)
			if err != nil {
				return "", err
			}
			line("X-TIMEPIN-DETAILS:" + base64.StdEncoding.EncodeToString(data))
		}
		for _, x := range e.Exceptions {
			if x.Cancel {
				day, _ := date(x.On)
				s, ok := e.Span.at(b, day)
				if !ok {
					return "", fmt.Errorf("invalid exception")
				}
				line(icalDate("EXDATE", s, s.Start))
			}
		}
		line("END:VEVENT")
		for _, x := range e.Exceptions {
			if x.Move != nil {
				day, _ := date(x.On)
				s, ok := e.Span.at(b, day)
				if !ok {
					return "", fmt.Errorf("invalid move")
				}
				header(*x.Move)
				line(icalDate("RECURRENCE-ID", s, s.Start))
				line("END:VEVENT")
			}
		}
		if out.Len() > 16<<20 {
			return "", fmt.Errorf("导出超过 16 MiB")
		}
	}
	if invalid {
		return "", fmt.Errorf("无效日历属性")
	}
	line("END:VCALENDAR")
	return out.String(), nil
}

type iField struct{ text, zone string }
type iFields map[string][]iField

func (f iFields) get(key string) iField {
	if a := f[key]; len(a) > 0 {
		return a[0]
	}
	return iField{}
}
func (f iFields) text(key string) string { return unescapeICAL.Replace(f.get(key).text) }
func (p iField) stamp(fallback string) (time.Time, string, error) {
	if len(p.text) == 8 {
		t, err := time.Parse("20060102", p.text)
		return t, "", err
	}
	if strings.HasSuffix(p.text, "Z") {
		t, err := time.Parse(icsTime+"Z", p.text)
		return t, "UTC", err
	}
	zone := p.zone
	if zone == "" {
		zone = fallback
	}
	loc, err := location(zone)
	if err != nil {
		return time.Time{}, "", err
	}
	t, err := time.ParseInLocation(icsTime, p.text, loc)
	if err == nil && t.Format(icsTime) != p.text {
		err = fmt.Errorf("无效时区时间")
	}
	return t, zone, err
}
func (f iFields) span(zone string) (Span, error) {
	start, z, err := f.get("DTSTART").stamp(zone)
	if err != nil {
		return Span{}, err
	}
	end, ez, err := f.get("DTEND").stamp(zone)
	if len(f["DTEND"]) == 0 {
		ez = z
	}
	if len(f["DURATION"]) > 0 {
		if len(f["DTEND"]) > 0 {
			return Span{}, fmt.Errorf("不能同时指定结束时间和时长")
		}
		duration := f.text("DURATION")
		switch {
		case strings.HasPrefix(duration, "PT") && z != "":
			d, e := time.ParseDuration(strings.ToLower(duration[2:]))
			if e != nil {
				return Span{}, e
			}
			end = start.Add(d)
		case strings.HasPrefix(duration, "P") && strings.HasSuffix(duration, "D"):
			n, e := strconv.Atoi(duration[1 : len(duration)-1])
			if e != nil || n < 1 || n > 36600 {
				return Span{}, fmt.Errorf("无效天数")
			}
			end = start.AddDate(0, 0, n)
		default:
			return Span{}, fmt.Errorf("不支持的时长")
		}
		ez = z
		err = nil
	} else if z == "" && len(f["DTEND"]) == 0 {
		end = start.AddDate(0, 0, 1)
		err = nil
	}
	if err != nil || (z == "") != (ez == "") {
		return Span{}, fmt.Errorf("缺少或无效的 DTEND")
	}
	if z == "" {
		return Span{Kind: "date", Start: start.Format(time.DateOnly), End: end.Format(time.DateOnly)}, nil
	}
	return Span{Kind: "timed", Zone: z, Start: start.Format(time.RFC3339), End: end.In(start.Location()).Format(time.RFC3339)}, nil
}

func parseRule(raw string, b bounds, span Span, budget *int) (*Repeat, error) {
	r := &Repeat{Interval: 1}
	var count int
	seen := map[string]bool{}
	for _, part := range strings.Split(strings.ToUpper(raw), ";") {
		k, v, ok := strings.Cut(part, "=")
		if !ok || v == "" || seen[k] {
			return nil, fmt.Errorf("无效 RRULE")
		}
		seen[k] = true
		switch k {
		case "FREQ":
			r.Frequency = strings.ToLower(v)
		case "INTERVAL":
			i, e := strconv.Atoi(v)
			if e != nil || i < 1 || i > 999 {
				return nil, fmt.Errorf("无效间隔")
			}
			r.Interval = i
		case "COUNT":
			n, e := strconv.Atoi(v)
			if e != nil || n < 1 || n > 10000 {
				return nil, fmt.Errorf("无效重复次数")
			}
			count = n
		case "UNTIL":
			d, z, e := (iField{text: v}).stamp(span.Zone)
			if e != nil {
				return nil, e
			}
			if z != "" {
				d = d.In(b.start.Location())
				if d.Format("150405") < b.start.Format("150405") {
					d = d.AddDate(0, 0, -1)
				}
			}
			r.Until = d.Format(time.DateOnly)
		case "BYDAY":
			if !strings.HasSuffix(v, icsDays[b.first.Weekday()]) {
				return nil, fmt.Errorf("仅支持从起始日重复的单个星期")
			}
			if len(v) > 2 {
				n, e := strconv.Atoi(v[:len(v)-2])
				if e != nil || n == 0 || n < -1 || n > 5 {
					return nil, fmt.Errorf("不支持的周次")
				}
				r.WeekOrdinal = &n
			}
		case "WKST": // One weekday per rule, with DTSTART as anchor.
		default:
			return nil, fmt.Errorf("不支持的重复条件 %s", k)
		}
	}
	switch r.Frequency {
	case "daily", "weekly", "monthly", "yearly":
	default:
		return nil, fmt.Errorf("不支持的重复周期")
	}
	if seen["BYDAY"] && r.WeekOrdinal == nil && r.Frequency != "weekly" {
		return nil, fmt.Errorf("多日重复不可简化")
	}
	if count > 0 {
		if r.Until != "" {
			return nil, fmt.Errorf("次数与结束日不能同时设置")
		}
		for i := 0; i < 150000; i++ {
			*budget--
			if *budget < 0 {
				return nil, fmt.Errorf("重复次数总量过大，请分批导入")
			}
			d, ok := r.slot(b.first, i)
			if !ok {
				continue
			}
			if d.Year() > 9999 {
				break
			}
			if _, ok := span.at(b, d); !ok {
				continue
			}
			count--
			if count == 0 {
				r.Until = d.Format(time.DateOnly)
				break
			}
		}
		if count != 0 {
			return nil, fmt.Errorf("重复超出可表示范围")
		}
	}
	return r, nil
}

// ParseICS imports each master and its exceptions as one event. Identity is
// keyed by the original UID even when an override precedes its master.
func ParseICS(text, fallbackZone string) ([]ICSEntry, error) {
	if len(text) > 16<<20 || !utf8.ValidString(text) || strings.ContainsRune(text, 0) {
		return nil, fmt.Errorf("需要 UTF-8 日历文件")
	}
	if _, err := location(fallbackZone); err != nil {
		return nil, fmt.Errorf("无效的默认时区")
	}
	text = strings.TrimPrefix(text, "\ufeff")
	text = strings.NewReplacer("\r\n", "\n", "\r", "\n").Replace(text)
	text = strings.NewReplacer("\n ", "", "\n\t", "").Replace(text)
	var stack []string
	masters := map[string]iFields{}
	moves := map[string][]iFields{}
	var order []string
	var current iFields
	started, ended := false, false
	for _, line := range strings.Split(text, "\n") {
		if line == "" {
			continue
		}
		key, val, ok := strings.Cut(line, ":")
		if !ok || ended {
			return nil, fmt.Errorf("日历行格式无效")
		}
		params := strings.Split(key, ";")
		key = strings.ToUpper(params[0])
		if key == "BEGIN" {
			kind := strings.ToUpper(val)
			switch kind {
			case "VCALENDAR":
				if started {
					return nil, fmt.Errorf("不支持嵌套日历")
				}
				started = true
			case "VEVENT":
				if len(stack) != 1 || stack[0] != "VCALENDAR" {
					return nil, fmt.Errorf("日程层级无效")
				}
				current = iFields{}
			default:
				if !started || len(stack) > 12 {
					return nil, fmt.Errorf("组件层级无效")
				}
			}
			stack = append(stack, kind)
			continue
		}
		n := len(stack)
		if n == 0 {
			return nil, fmt.Errorf("缺少 VCALENDAR")
		}
		kind := stack[n-1]
		if key == "END" {
			if !strings.EqualFold(kind, val) {
				return nil, fmt.Errorf("日历组件未正确结束")
			}
			stack = stack[:n-1]
			if kind == "VCALENDAR" {
				ended = true
			}
			if kind == "VEVENT" {
				uid := current.text("UID")
				if strings.TrimSpace(uid) == "" || len(uid) > 1024 || strings.ContainsAny(uid, "\r\n") {
					return nil, fmt.Errorf("事件缺少有效 UID")
				}
				if len(current["RECURRENCE-ID"]) > 0 {
					moves[uid] = append(moves[uid], current)
				} else {
					if masters[uid] != nil {
						return nil, fmt.Errorf("重复 UID")
					}
					masters[uid] = current
					order = append(order, uid)
				}
				current = nil
			}
			continue
		}
		if kind != "VEVENT" {
			continue
		}
		if key == "RDATE" || key == "EXRULE" {
			return nil, fmt.Errorf("暂不支持 %s", key)
		}
		if key != "EXDATE" && len(current[key]) > 0 {
			switch key {
			case "UID", "DTSTART", "DTEND", "SUMMARY", "RRULE", "RECURRENCE-ID", "DURATION":
				return nil, fmt.Errorf("重复属性 %s", key)
			}
		}
		p := iField{text: val}
		for _, pair := range params[1:] {
			k, v, _ := strings.Cut(pair, "=")
			if strings.EqualFold(k, "TZID") {
				p.zone = strings.Trim(v, "\"")
			}
			if strings.EqualFold(k, "RANGE") {
				return nil, fmt.Errorf("暂不支持范围改期")
			}
		}
		current[key] = append(current[key], p)
	}
	if !ended || len(order) > 5000 {
		return nil, fmt.Errorf("日历不完整或超过 5000 项")
	}
	entries := make([]ICSEntry, 0, len(order))
	budget := 200000
	for i, uid := range order {
		f := masters[uid]
		if strings.EqualFold(f.text("STATUS"), "CANCELLED") {
			return nil, fmt.Errorf("不接受整组取消的日程")
		}
		span, err := f.span(fallbackZone)
		if err != nil {
			return nil, fmt.Errorf("第 %d 项时间无效: %w", i+1, err)
		}
		e := Event{Title: f.text("SUMMARY"), Notes: f.text("DESCRIPTION"), Location: f.text("LOCATION"), URL: f.get("URL").text, Color: f.text("X-TIMEPIN-COLOR"), Span: span}
		if e.Title == "" {
			e.Title = "未命名日程"
		}
		if e.Color == "" && validColor.MatchString(f.text("COLOR")) {
			e.Color = f.text("COLOR")
		}
		if extra := f.text("X-TIMEPIN-DETAILS"); extra != "" {
			data, err := base64.StdEncoding.DecodeString(extra)
			var v Event
			if err != nil || json.Unmarshal(data, &v) != nil {
				return nil, fmt.Errorf("无效的日程扩展")
			}
			e.Shift, e.ShiftVersion, e.DetailsVersion, e.Checklist, e.ReminderMinutes, e.Pinned, e.Countdown = v.Shift, v.ShiftVersion, v.DetailsVersion, v.Checklist, v.ReminderMinutes, v.Pinned, v.Countdown
		}
		b, err := span.bounds()
		if err != nil {
			return nil, err
		}
		if rule := f.text("RRULE"); rule != "" {
			e.Repeat, err = parseRule(rule, b, span, &budget)
			if err != nil {
				return nil, fmt.Errorf("第 %d 项: %w", i+1, err)
			}
		}
		original := func(p iField) (string, error) {
			t, z, err := p.stamp(fallbackZone)
			if err != nil {
				return "", err
			}
			if (span.Kind == "date") != (z == "") {
				return "", fmt.Errorf("例外与原日程日期类型不同")
			}
			t = t.In(b.start.Location())
			if z != "" && t.Format("150405") != b.start.Format("150405") {
				return "", fmt.Errorf("例外未对应原班次时间")
			}
			return t.Format(time.DateOnly), nil
		}
		for _, p := range f["EXDATE"] {
			for _, d := range strings.Split(p.text, ",") {
				on, err := original(iField{text: d, zone: p.zone})
				if err != nil {
					return nil, err
				}
				e.Exceptions = append(e.Exceptions, Exception{On: on, Cancel: true})
			}
		}
		for _, m := range moves[uid] {
			if len(m["RRULE"])+len(m["EXDATE"]) > 0 {
				return nil, fmt.Errorf("不支持嵌套的例外规则")
			}
			on, err := original(m.get("RECURRENCE-ID"))
			if err != nil {
				return nil, err
			}
			ex := Exception{On: on, Cancel: strings.EqualFold(m.text("STATUS"), "CANCELLED")}
			if !ex.Cancel {
				if title := m.text("SUMMARY"); title != "" && title != e.Title {
					return nil, fmt.Errorf("无法单独更改某次的标题")
				}
				moved, err := m.span(fallbackZone)
				if err != nil {
					return nil, err
				}
				ex.Move = &moved
			}
			e.Exceptions = append(e.Exceptions, ex)
		}
		delete(moves, uid)
		if err = e.normalize(); err != nil {
			return nil, fmt.Errorf("第 %d 项: %w", i+1, err)
		}
		entries = append(entries, ICSEntry{uid, e})
	}
	if len(moves) > 0 {
		return nil, fmt.Errorf("例外缺少所属日程")
	}
	return entries, nil
}
