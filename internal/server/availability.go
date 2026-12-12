package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"
	"time"
	"timepin/calendar"
)

func collabMembers(tx *sql.Tx, cal string) ([]map[string]any, error) {
	rows, err := tx.Query(`SELECT u.id,coalesce(nullif(p.display_name,''),u.name),
        EXISTS(SELECT 1 FROM active_availability x WHERE x.calendar_id=? AND x.user_id=u.id)
        FROM users u LEFT JOIN profiles p ON p.user_id=u.id
        WHERE u.id IN (SELECT user_id FROM access_paths WHERE calendar_id=?)
        AND NOT EXISTS(SELECT 1 FROM disabled_users d WHERE d.user_id=u.id)
        ORDER BY 2 COLLATE NOCASE,u.id`, cal, cal)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	members := []map[string]any{}
	for rows.Next() {
		var id, name string
		var sharing bool
		if err := rows.Scan(&id, &name, &sharing); err != nil {
			return nil, err
		}
		members = append(members, map[string]any{"id": id, "name": name, "sharing": sharing})
	}
	return members, rows.Err()
}

func availability(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	if w.Op == "collab.members" {
		members, err := collabMembers(tx, w.CalendarID)
		if err != nil {
			return nil, err
		}
		var version int64
		err = tx.QueryRow(`SELECT coalesce((SELECT version FROM availability_preferences WHERE calendar_id=? AND user_id=?),0)`, w.CalendarID, user).Scan(&version)
		if err != nil {
			return nil, err
		}
		rows, err := tx.Query("SELECT source_id FROM active_availability WHERE calendar_id=? AND user_id=? ORDER BY source_id", w.CalendarID, user)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		ids := []string{}
		for rows.Next() {
			var id string
			if err = rows.Scan(&id); err != nil {
				return nil, err
			}
			ids = append(ids, id)
		}
		return map[string]any{"items": members, "calendarIds": ids, "version": version}, rows.Err()
	}
	switch w.Op {
	case "availability.share":
		if len(w.CalendarIDs) > 20 {
			return nil, invalid("最多选择 20 本日历")
		}
		seen := map[string]bool{}
		for _, src := range w.CalendarIDs {
			if seen[src] {
				return nil, invalid("来源日历不能重复")
			}
			seen[src] = true
			if _, err := allowed(tx, user, src); err != nil {
				return nil, err
			}
		}
		var result sql.Result
		var err error
		if w.BaseVersion == 0 {
			result, err = tx.Exec("INSERT INTO availability_preferences VALUES(?,?,1) ON CONFLICT DO NOTHING", w.CalendarID, user)
		} else {
			result, err = tx.Exec("UPDATE availability_preferences SET version=version+1 WHERE calendar_id=? AND user_id=? AND version=?", w.CalendarID, user, w.BaseVersion)
		}
		if _, err = versionResult(result, err, w); err != nil {
			return nil, err
		}
		if _, err = tx.Exec("DELETE FROM availability_sources WHERE calendar_id=? AND user_id=?", w.CalendarID, user); err != nil {
			return nil, err
		}
		for _, src := range w.CalendarIDs {
			if _, err = tx.Exec("INSERT INTO availability_sources VALUES(?,?,?)", w.CalendarID, user, src); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "version": w.BaseVersion + 1}, nil
	case "availability.query":
		return commonFree(tx, w)
	case "poll.create":
		title := strings.TrimSpace(w.Title)
		if title == "" || len(w.Dates) < 2 || len(w.Dates) > 16 {
			return nil, invalid("请填写标题并选择 2 至 16 个日期")
		}
		seen := map[string]bool{}
		for _, day := range w.Dates {
			d, err := time.Parse(time.DateOnly, day)
			if err != nil || d.Year() < 1 || seen[day] {
				return nil, invalid("请检查投票日期")
			}
			seen[day] = true
		}
		key := id("poll")
		dates, _ := json.Marshal(w.Dates)
		_, err := tx.Exec("INSERT INTO calendar_polls(id,calendar_id,creator_id,title,dates) VALUES(?,?,?,?,?)", key, w.CalendarID, user, title, string(dates))
		return map[string]string{"id": key}, err
	case "poll.list":
		return listPolls(tx, w)
	case "poll.close", "poll.vote":
		return changePoll(tx, user, w)
	}
	return nil, invalid("未知的协作命令")
}

func changePoll(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	var owner, raw string
	var closed bool
	err := tx.QueryRow("SELECT creator_id,dates,closed FROM calendar_polls WHERE calendar_id=? AND id=?", w.CalendarID, w.ID).Scan(&owner, &raw, &closed)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missing
	}
	if err != nil {
		return nil, err
	}
	if w.Op == "poll.close" && owner != user {
		return nil, denied
	}
	if closed {
		return nil, workspaceConflict
	}
	if w.Op == "poll.close" {
		result, err := tx.Exec("UPDATE calendar_polls SET closed=1,version=version+1 WHERE id=? AND version=?", w.ID, w.BaseVersion)
		_, err = versionResult(result, err, w)
		return map[string]bool{"ok": true}, err
	}
	var dates []string
	if err = json.Unmarshal([]byte(raw), &dates); err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	for _, day := range w.Dates {
		if !slices.Contains(dates, day) || seen[day] {
			return nil, invalid("请从候选日期中选择")
		}
		seen[day] = true
	}
	if len(w.Dates) == 0 {
		_, err = tx.Exec("DELETE FROM calendar_votes WHERE poll_id=? AND user_id=?", w.ID, user)
	} else {
		votes, _ := json.Marshal(w.Dates)
		_, err = tx.Exec("INSERT INTO calendar_votes VALUES(?,?,?) ON CONFLICT(poll_id,user_id) DO UPDATE SET dates=excluded.dates", w.ID, user, string(votes))
	}
	return map[string]bool{"ok": true}, err
}

func listPolls(tx *sql.Tx, w workspaceCommand) (any, error) {
	if w.Before == 0 {
		w.Before = math.MaxInt64
	}
	rows, err := tx.Query(`SELECT p.id,p.seq,p.title,p.creator_id,p.dates,p.closed,p.version,
        (SELECT json_group_array(json_object('userId',v.user_id,'dates',json(v.dates)) ORDER BY v.user_id)
         FROM calendar_votes v WHERE v.poll_id=p.id
         AND EXISTS (SELECT 1 FROM access_paths a WHERE a.calendar_id=p.calendar_id AND a.user_id=v.user_id)
         AND NOT EXISTS (SELECT 1 FROM disabled_users d WHERE d.user_id=v.user_id))
        FROM calendar_polls p WHERE p.calendar_id=? AND p.seq<? ORDER BY p.seq DESC LIMIT 21`, w.CalendarID, w.Before)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []map[string]any{}
	var next int64
	more := false
	for rows.Next() {
		if len(items) == 20 {
			more = true
			break
		}
		var id, title, owner, dates, votes string
		var closed bool
		var version int64
		if err := rows.Scan(&id, &next, &title, &owner, &dates, &closed, &version, &votes); err != nil {
			return nil, err
		}
		items = append(items, map[string]any{"id": id, "seq": next, "title": title, "creatorId": owner,
			"dates": json.RawMessage(dates), "closed": closed, "version": version, "votes": json.RawMessage(votes)})
	}
	return map[string]any{"items": items, "more": more, "nextBefore": next}, rows.Err()
}

// Resolve both sides of each consent in the same transaction as the event query.
// A shared source needs expanding only once, even when multiple people selected it.
func busySources(tx *sql.Tx, w workspaceCommand) (map[string]string, error) {
	if len(w.MemberIDs) == 0 || len(w.MemberIDs) > 20 {
		return nil, invalid("请选择 1 至 20 位成员")
	}
	ids, _ := json.Marshal(w.MemberIDs)
	rows, err := tx.Query(`SELECT source_id,user_id FROM active_availability
        WHERE calendar_id=? AND user_id IN (SELECT value FROM json_each(?))`, w.CalendarID, string(ids))
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	sources := map[string]string{}
	sharing := map[string]bool{}
	for rows.Next() {
		var cal, user string
		if err := rows.Scan(&cal, &user); err != nil {
			return nil, err
		}
		sources[cal] = user
		sharing[user] = true
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	if len(sharing) != len(w.MemberIDs) {
		return nil, denied
	}
	return sources, nil
}

type freeInterval struct {
	start, end time.Time
	index      int
}

// Count complete wall-clock half hours. A nonexistent interval can never be
// proposed. During a repeated hour both real intervals must be free.
func wallIntervals(day time.Time, loc *time.Location) ([]freeInterval, [48]bool) {
	var free [48]bool
	var slots []freeInterval
	offsets := map[int]bool{}
	for h := -24; h <= 48; h += 6 {
		_, offset := day.Add(time.Duration(h) * time.Hour).In(loc).Zone()
		offsets[offset] = true
	}
	for i := range free {
		start := day.Add(time.Duration(i) * 30 * time.Minute)
		for offset := range offsets {
			a := start.Add(-time.Duration(offset) * time.Second)
			b := a.Add(30 * time.Minute)
			_, lo := a.In(loc).Zone()
			_, hi := b.Add(-time.Nanosecond).In(loc).Zone()
			if lo == offset && hi == offset {
				slots = append(slots, freeInterval{a, b, i})
				free[i] = true
			}
		}
	}
	return slots, free
}

func commonFree(tx *sql.Tx, w workspaceCommand) (any, error) {
	day, err := time.Parse(time.DateOnly, w.Date)
	if err != nil || day.Year() < 1 {
		return nil, invalid("日期无效")
	}
	loc, err := time.LoadLocation(w.TimeZone)
	if err != nil || w.TimeZone == "" || w.TimeZone == "Local" {
		return nil, invalid("请使用 IANA 时区")
	}
	sources, err := busySources(tx, w)
	if err != nil {
		return nil, err
	}
	intervals, free := wallIntervals(day, loc)
	// A work shift is stored on its local start date. Account for the maximum
	// zone difference and a shift which continues into the next day.
	first, last := day.AddDate(0, 0, -3), day.AddDate(0, 0, 3)
	if first.Year() < 1 {
		first = time.Date(1, 1, 1, 0, 0, 0, 0, time.UTC)
	}
	if last.Year() > 9999 {
		last = time.Date(9999, 12, 31, 0, 0, 0, 0, time.UTC)
	}
	if !last.After(day) {
		return nil, invalid("日期超出查询范围")
	}
	window := calendar.Window{Start: first.Format(time.DateOnly), End: last.Format(time.DateOnly), Zone: w.TimeZone}
	for cal, user := range sources {
		c, err := allowed(tx, user, cal)
		if err != nil {
			return nil, err
		}
		request, _ := json.Marshal(map[string]any{"v": 1, "op": "event.query", "calendarId": cal, "window": window})
		raw, err := calendar.ExecuteSQL(context.Background(), tx, c.Calendar, calendar.Principal{ID: user, Role: c.Role}, request)
		if err != nil {
			return nil, err
		}
		var reply struct {
			Code        string
			Occurrences []struct {
				Span  calendar.Span
				Shift *calendar.Shift
			}
		}
		if json.Unmarshal(raw, &reply) != nil || reply.Code != "ok" {
			return nil, invalid("无法完成忙闲查询")
		}
		for _, event := range reply.Occurrences {
			var start, end time.Time
			switch {
			case event.Shift != nil:
				if event.Shift.Kind == "rest" {
					continue
				}
				start, end, err = event.Shift.Bounds(event.Span.Start)
			case event.Span.Kind == "date":
				if event.Span.Start <= w.Date && event.Span.End > w.Date {
					return map[string]any{"slots": []any{}}, nil
				}
				continue
			default:
				start, err = time.Parse(time.RFC3339, event.Span.Start)
				if err == nil {
					end, err = time.Parse(time.RFC3339, event.Span.End)
				}
			}
			if err != nil {
				return nil, invalid("无法解析忙闲时段")
			}
			if !end.After(start) {
				continue
			}
			for _, slot := range intervals {
				if slot.start.Before(end) && slot.end.After(start) {
					free[slot.index] = false
				}
			}
		}
	}
	clock := func(i int) string { return fmt.Sprintf("%02d:%02d", i/2, 30*(i%2)) }
	slots := []map[string]string{}
	for i := 0; i < len(free); {
		if !free[i] {
			i++
			continue
		}
		start := i
		for i < len(free) && free[i] {
			i++
		}
		slots = append(slots, map[string]string{"start": clock(start), "end": clock(i)})
	}
	return map[string]any{"slots": slots}, nil
}
