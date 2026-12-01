package calendar

import (
	"database/sql"
	"encoding/json"
)

// RecordActivity stores the two event summaries in the same transaction as the change.
// Notes, file bytes and reminder preferences never enter the feed.
func RecordActivity(tx *sql.Tx, actor, kind string, before, after Record) error {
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
