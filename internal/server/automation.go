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

type automationRule struct {
	ID              string `json:"id"`
	Name            string `json:"name"`
	Version         int64  `json:"version"`
	Enabled         bool   `json:"enabled"`
	Trigger         string `json:"trigger"`
	Time            string `json:"time"`
	TimeZone        string `json:"timeZone"`
	Keyword         string `json:"keyword"`
	ParticipantOnly bool   `json:"participantOnly"`
	Destination     string `json:"destination"`
	NextAt          int64  `json:"nextAt"`
}

func (a *App) SetHooks(path string) error {
	if path == "" {
		a.hooks = nil
		return nil
	}
	hooks, err := loadHooks(path)
	if err != nil {
		return err
	}
	a.hooks = hooks
	return nil
}

func (a *App) destination(user, id string) *hookTarget {
	for i, h := range a.hooks {
		if h.ID == id && slices.Contains(h.Members, user) {
			return &a.hooks[i]
		}
	}
	return nil
}
func (a *App) readAutomation(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	if w.Op == "automation.log" {
		if w.Before == 0 {
			w.Before = math.MaxInt64
		}
		logs, err := consoleRows(tx, `SELECT l.seq,l.at,r.id ruleId,json_extract(r.payload,'$.name') name,
  l.summary || CASE WHEN l.total>1 THEN '（共 '||l.total||' 条）' ELSE '' END summary,
  l.status,l.attempts FROM automation_log l JOIN automation_rules r ON l.rule_seq=r.seq
  WHERE r.user_id=? AND r.calendar_id=? AND l.seq<? ORDER BY l.seq DESC LIMIT 21`, user, w.CalendarID, w.Before)
		if err != nil {
			return nil, err
		}
		n := min(20, len(logs))
		var before any
		if n > 0 {
			before = logs[n-1]["seq"]
		}
		return map[string]any{"items": logs[:n], "more": len(logs) > 20, "nextBefore": before}, nil
	}
	destinations := []map[string]string{{"id": "inbox", "name": "站内记录"}}
	for _, h := range a.hooks {
		if slices.Contains(h.Members, user) {
			destinations = append(destinations, map[string]string{"id": h.ID, "name": h.Name})
		}
	}
	rows, err := tx.Query("SELECT payload,next_at FROM automation_rules WHERE user_id=? AND calendar_id=? AND version>0 ORDER BY seq DESC", user, w.CalendarID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	rules := []automationRule{}
	for rows.Next() {
		var raw []byte
		var next int64
		if err = rows.Scan(&raw, &next); err != nil {
			return nil, err
		}
		var r automationRule
		if err = json.Unmarshal(raw, &r); err != nil {
			return nil, err
		}
		r.NextAt = next
		rules = append(rules, r)
	}
	return map[string]any{"items": rules, "destinations": destinations}, rows.Err()
}

func (r automationRule) next(now time.Time) (int64, error) {
	n, err := nextBackup(now, r.Time, r.TimeZone)
	if err != nil {
		return 0, err
	}
	if !r.Enabled || r.Trigger == "change" {
		return 0, nil
	}
	if r.Trigger == "weekly" {
		loc, _ := time.LoadLocation(r.TimeZone)
		for time.Unix(n, 0).In(loc).Weekday() != time.Sunday {
			n, err = nextBackup(time.Unix(n, 0), r.Time, r.TimeZone)
			if err != nil {
				return 0, err
			}
		}
	}
	return n, nil
}

func (a *App) writeAutomation(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	var result sql.Result
	var err error
	if w.Op == "automation.delete" {
		result, err = tx.Exec("UPDATE automation_rules SET version=-1,enabled=0,kind='',payload='{}',next_at=0 WHERE calendar_id=? AND user_id=? AND id=? AND version=?", w.CalendarID, user, w.ID, w.BaseVersion)
		_, err = versionResult(result, err, w)
		if err == nil {
			_, err = tx.Exec("DELETE FROM automation_log WHERE rule_seq=(SELECT seq FROM automation_rules WHERE user_id=? AND calendar_id=? AND id=?)", user, w.CalendarID, w.ID)
		}
		return map[string]bool{"ok": true}, err
	}
	r := automationRule{w.ID, strings.TrimSpace(w.Name), w.BaseVersion + 1, w.Enabled, w.Trigger, w.Time, w.TimeZone, strings.TrimSpace(w.Keyword), w.ParticipantOnly, w.Destination, 0}
	if !validName(r.Name) {
		return nil, invalid("请填写规则名")
	}
	if r.Destination != "inbox" && a.destination(user, r.Destination) == nil {
		return nil, denied
	}
	r.NextAt, err = r.next(time.Now())
	if err != nil {
		return nil, err
	}
	data, err := json.Marshal(r)
	if err != nil {
		return nil, err
	}
	if w.BaseVersion == 0 {
		result, err = tx.Exec(`INSERT INTO automation_rules(calendar_id,user_id,id,version,payload,enabled,kind,next_at)
  SELECT ?,?,?,1,?,?,?,? WHERE (SELECT count(*) FROM automation_rules WHERE user_id=? AND calendar_id=? AND version>0)<20
  ON CONFLICT DO NOTHING`, w.CalendarID, user, r.ID, string(data), r.Enabled, r.Trigger, r.NextAt, user, w.CalendarID)
	} else {
		result, err = tx.Exec(`UPDATE automation_rules SET version=version+1,payload=?,enabled=?,kind=?,next_at=?
    WHERE calendar_id=? AND user_id=? AND id=? AND version=?`, string(data), r.Enabled, r.Trigger, r.NextAt, w.CalendarID, user, r.ID, w.BaseVersion)
	}
	if _, err = versionResult(result, err, w); err != nil {
		return nil, err
	}
	if w.BaseVersion != 0 {
		_, err = tx.Exec(`UPDATE automation_log SET status='failed' WHERE rule_seq=(SELECT seq FROM automation_rules WHERE user_id=? AND calendar_id=? AND id=?) AND status='pending'`, user, w.CalendarID, r.ID)
	}
	return r, err
}

// Recheck current membership both when assembling a digest and before every attempt.
func automationAccess(tx *sql.Tx, cal, user string) (calendarView, error) {
	var disabled bool
	if err := tx.QueryRow("SELECT EXISTS(SELECT 1 FROM disabled_users WHERE user_id=?)", user).Scan(&disabled); err != nil {
		return calendarView{}, err
	}
	if disabled {
		return calendarView{}, denied
	}
	return allowed(tx, user, cal)
}

func (r automationRule) digest(ctx context.Context, tx *sql.Tx, c calendarView, user string, now time.Time) (string, int, error) {
	loc, err := time.LoadLocation(r.TimeZone)
	if err != nil {
		return "", 0, err
	}
	today := now.In(loc)
	first := today.AddDate(0, 0, 1)
	switch r.Trigger {
	case "weekly":
		first = today.AddDate(0, 0, -6)
	case "streak":
		first = today.AddDate(0, 0, -5)
	}
	window := calendar.Window{Start: first.Format(time.DateOnly), End: today.AddDate(0, 0, 2).Format(time.DateOnly), Zone: r.TimeZone}
	if r.Trigger == "weekly" || r.Trigger == "streak" {
		window.End = today.AddDate(0, 0, 1).Format(time.DateOnly)
	}
	if r.ParticipantOnly {
		window.ParticipantID = user
	}
	cmd, _ := json.Marshal(map[string]any{"v": 1, "op": "event.query", "calendarId": c.ID, "window": window})
	raw, err := calendar.ExecuteSQL(ctx, tx, c.Calendar, calendar.Principal{ID: user, Role: c.Role}, cmd)
	if err != nil {
		return "", 0, err
	}
	var payload struct {
		Code        string
		Occurrences []calendar.Occurrence
	}
	if err = json.Unmarshal(raw, &payload); err != nil {
		return "", 0, err
	}
	if payload.Code != "ok" {
		return "", 0, errors.New("query failed")
	}
	var titles []string
	days := map[string]bool{}
	minutes, n, rest := 0, 0, false
	for _, o := range payload.Occurrences {
		if !strings.Contains(strings.ToLower(o.Title), strings.ToLower(r.Keyword)) {
			continue
		}
		if len(titles) < 3 {
			titles = append(titles, string([]rune(o.Title)[:min(100, len([]rune(o.Title)))]))
		}
		n++
		if s := o.Shift; s != nil {
			if s.Kind == "rest" {
				rest = true
				continue
			}
			m, err := s.Minutes(o.Span.Start)
			if err != nil {
				return "", 0, err
			}
			days[o.Span.Start] = true
			minutes += m
		}
	}
	switch r.Trigger {
	case "tomorrow":
		if n > 0 {
			return "明日 · " + strings.Join(titles, "、"), n, nil
		}
	case "rest":
		if rest && len(days) == 0 {
			return "明天休息 · " + window.Start, 1, nil
		}
	case "weekly":
		return fmt.Sprintf("近 7 天 · 工作 %d 天，%d 小时 %d 分钟", len(days), minutes/60, minutes%60), 1, nil
	case "streak":
		if len(days) == 6 {
			return "已连续工作至少 6 天", 1, nil
		}
	}
	return "", 0, nil
}
