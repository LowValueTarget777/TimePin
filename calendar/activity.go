package calendar

import (
	"database/sql"
	"encoding/json"
)

// RecordActivity stores the two event summaries in the same transaction as the change.
// Notes, file bytes and reminder preferences never enter the feed.
func RecordActivity(tx *sql.Tx, actor, kind string, before, after Record) error {
	if before.Version > 0 && !before.Deleted {
		data, err := json.Marshal(before)
		if err != nil {
			return err
		}
		if _, err = tx.Exec("INSERT INTO event_versions(calendar_id,event_id,actor,record,removal,replaced_version) VALUES(?,?,?,?,?,?)", after.CalendarID, after.ID, actor, data, after.Deleted, after.Version); err != nil {
			return err
		}
	}
	type summary struct {
		Title string `json:"title"`
		Span  Span   `json:"span"`
	}
	snapshot := func(r Record) any {
		if r.Version == 0 || r.Deleted {
			return nil
		}
		data, _ := json.Marshal(summary{r.Event.Title, r.Event.Span})
		return string(data)
	}
	_, err := tx.Exec("INSERT INTO calendar_activity(calendar_id,actor,kind,event_id,title,previous,current) VALUES(?,?,?,?,?,?,?)", after.CalendarID, actor, kind, after.ID, after.Event.Title, snapshot(before), snapshot(after))
	return err
}

// RestoreSQL writes an authorized, version-checked snapshot as a new revision.
// Leave source_version untouched so future imports treat restoration as a manual edit.
func RestoreSQL(tx *sql.Tx, actor string, current Record, event Event) (Record, error) {
	if err := event.normalize(); err != nil {
		return Record{}, err
	}
	next := current
	next.Version++
	next.Deleted = false
	next.Event = event
	data, err := json.Marshal(next)
	if err != nil {
		return Record{}, err
	}
	first, last := indexDays(next.Event)
	_, err = tx.Exec("UPDATE events SET record=?,live=1,first_day=?,last_day=? WHERE calendar_id=? AND event_id=?", data, first, last, next.CalendarID, next.ID)
	if err != nil {
		return Record{}, err
	}
	return next, RecordActivity(tx, actor, "event.restore", current, next)
}
