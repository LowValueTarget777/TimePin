package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"strings"
	"time"
	"timepin/calendar"
)

type shiftTemplate struct {
	Seq             int64           `json:"seq"`
	ID              string          `json:"id"`
	Name            string          `json:"name"`
	Color           string          `json:"color"`
	Shift           *calendar.Shift `json:"shift"`
	ReminderMinutes []int           `json:"reminderMinutes"`
	Version         int64           `json:"version"`
}

func listTemplates(tx *sql.Tx, w workspaceCommand) (any, error) {
	if w.Before == 0 {
		w.Before = 1 << 53
	}
	rows, err := tx.Query("SELECT seq,payload FROM shift_templates WHERE calendar_id=? AND version>0 AND seq<? ORDER BY seq DESC LIMIT ?", w.CalendarID, w.Before, workspacePage+1)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []shiftTemplate{}
	var next int64
	more := false
	for rows.Next() {
		if len(items) == workspacePage {
			more = true
			break
		}
		var b []byte
		if err = rows.Scan(&next, &b); err != nil {
			return nil, err
		}
		var t shiftTemplate
		if err = json.Unmarshal(b, &t); err != nil {
			return nil, err
		}
		t.Seq = next
		items = append(items, t)
	}
	return map[string]any{"items": items, "more": more, "nextBefore": next}, rows.Err()
}

func writeTemplate(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	var result sql.Result
	var err error
	deleting := w.Op == "shift.delete"
	v := shiftTemplate{0, w.ID, strings.TrimSpace(w.Name), strings.ToUpper(w.Color), w.Shift, w.ReminderMinutes, w.BaseVersion + 1}
	if deleting {
		result, err = tx.Exec("UPDATE shift_templates SET version=-version-1,payload=x'' WHERE calendar_id=? AND id=? AND version=?", w.CalendarID, w.ID, w.BaseVersion)
	} else {
		if !validName(v.Name) || v.Shift == nil {
			return nil, invalid("需要名称和班次内容")
		}
		if _, err := v.Shift.Minutes("2026-01-15"); err != nil {
			return nil, invalid("请核对班次时间、休息时长和时区")
		}
		if v.Shift.Kind == "rest" && len(v.ReminderMinutes) > 0 {
			return nil, invalid("休息日不设置上班提醒")
		}
		data, errJSON := json.Marshal(v)
		if errJSON != nil {
			return nil, errJSON
		}
		if w.BaseVersion == 0 {
			result, err = tx.Exec("INSERT INTO shift_templates(calendar_id,id,version,payload) VALUES(?,?,1,?) ON CONFLICT DO NOTHING", w.CalendarID, w.ID, data)
		} else {
			result, err = tx.Exec("UPDATE shift_templates SET version=version+1,payload=? WHERE calendar_id=? AND id=? AND version=?", data, w.CalendarID, w.ID, w.BaseVersion)
		}
	}
	_, err = versionResult(result, err, w)
	if err != nil {
		return nil, err
	}
	if err = workspaceActivity(tx, w.CalendarID, user, w.Op, "", v.Name); err != nil {
		return nil, err
	}
	if deleting {
		return map[string]bool{"ok": true}, nil
	}
	err = tx.QueryRow("SELECT seq FROM shift_templates WHERE calendar_id=? AND id=?", w.CalendarID, w.ID).Scan(&v.Seq)
	return v, err
}

type shiftReport struct {
	WorkMinutes     int `json:"workMinutes"`
	OvertimeMinutes int `json:"overtimeMinutes"`
	HolidayMinutes  int `json:"holidayMinutes"`
	WorkDays        int `json:"workDays"`
	RestDays        int `json:"restDays"`
	NightShifts     int `json:"nightShifts"`
	DaysUntilRest   int `json:"daysUntilRest"`
}

func shiftStats(ctx context.Context, tx *sql.Tx, c calendarView, w workspaceCommand) (any, error) {
	if w.StandardMinutes == 0 {
		w.StandardMinutes = 480
	}
	if w.From == "" {
		w.From = w.Start
	}
	from, err := time.Parse(time.DateOnly, w.From)
	if err != nil || w.From < w.Start || w.From >= w.End {
		return nil, invalid("起算日需在统计区间内")
	}
	holidays := map[string]bool{}
	for _, d := range w.HolidayDates {
		if _, err := time.Parse(time.DateOnly, d); err != nil {
			return nil, invalid("节假日日期无效")
		}
		holidays[d] = true
	}
	items, err := calendar.ShiftOccurrences(ctx, tx, c.Calendar, calendar.Window{Start: w.Start, End: w.End, Zone: "UTC"})
	if err != nil {
		return nil, invalid("无法统计，请检查日期并缩短区间")
	}
	daily := map[string]int{}
	work := map[string]bool{}
	total := shiftReport{DaysUntilRest: -1}
	for _, occ := range items {
		day := occ.Span.Start
		n, err := occ.Shift.Minutes(day)
		if err != nil {
			return nil, invalid("班次在该日时区中无效，请核对 " + day)
		}
		if occ.Shift.End < occ.Shift.Start {
			total.NightShifts++
		}
		if occ.Shift.Kind == "work" {
			work[day] = true
		}
		daily[day] += n
	}
	for d, n := range daily {
		if work[d] {
			total.WorkDays++
			total.WorkMinutes += n
			total.OvertimeMinutes += max(0, n-w.StandardMinutes)
			if holidays[d] {
				total.HolidayMinutes += n
			}
		} else {
			total.RestDays++
			if d >= w.From {
				day, _ := time.Parse(time.DateOnly, d)
				distance := int(day.Sub(from) / (24 * time.Hour))
				if total.DaysUntilRest < 0 || distance < total.DaysUntilRest {
					total.DaysUntilRest = distance
				}
			}
		}
	}
	return total, nil
}
