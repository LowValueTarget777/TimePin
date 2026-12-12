package server

import (
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"timepin/calendar"
)

// Only content is archived. Access grants, links, credentials, old AI proposals
// and invitations are intentionally not part of an owner's restore operation.
// Keep parent tables before their children when restoring.
var archiveTables = []string{"events", "receipts", "import_batches", "import_history", "calendar_labels", "calendar_memos", "event_posts", "workspace_receipts", "calendar_activity", "shift_templates"}

func initArchives(tx *sql.Tx) error {
	for _, table := range archiveTables {
		key := "calendar_id"
		if table == "events" {
			key += ",event_id"
		}
		if _, err := tx.Exec("CREATE TABLE IF NOT EXISTS bin_" + table + " AS SELECT * FROM " + table + " WHERE 0; CREATE INDEX IF NOT EXISTS by_bin_" + table + " ON bin_" + table + "(" + key + ")"); err != nil {
			return err
		}
	}
	return nil
}

func purgeArchives(tx *sql.Tx) error {
	if _, err := tx.Exec("DELETE FROM event_versions WHERE at<=unixepoch()-2592000"); err != nil {
		return err
	}
	for _, table := range archiveTables {
		if _, err := tx.Exec("DELETE FROM bin_" + table + " WHERE calendar_id IN (SELECT id FROM calendar_bin WHERE deleted_at<=unixepoch()-2592000)"); err != nil {
			return err
		}
	}
	_, err := tx.Exec("DELETE FROM calendar_bin WHERE deleted_at<=unixepoch()-2592000")
	return err
}

func archiveCalendar(tx *sql.Tx, target string) error {
	if err := purgeArchives(tx); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT INTO calendar_bin(id,name,color,person,team,revision,events)
 SELECT id,name,color,person,team,?,(SELECT count(*) FROM events WHERE calendar_id=? AND live=1)
 FROM calendars WHERE id=?`, id("bin"), target, target); err != nil {
		return err
	}
	for _, table := range archiveTables {
		if _, err := tx.Exec("INSERT INTO bin_"+table+" SELECT * FROM "+table+" WHERE calendar_id=?", target); err != nil {
			return err
		}
	}
	return nil
}

const archiveOwner = `deleted_at>unixepoch()-2592000 AND (person=? OR EXISTS(
 SELECT 1 FROM members m WHERE m.team=calendar_bin.team AND m.user_id=? AND m.role='admin'))`

func calendarTrash(tx *sql.Tx, actor string, offset int) (any, error) {
	rows, err := consoleRows(tx, `SELECT id,name,color,team,revision,deleted_at AS deletedAt,events
 FROM calendar_bin WHERE `+archiveOwner+` ORDER BY deleted_at DESC,id LIMIT 21 OFFSET ?`, actor, actor, offset)
	if err != nil {
		return nil, err
	}
	if rows == nil {
		rows = []map[string]any{}
	}
	return map[string]any{"items": rows[:min(len(rows), 20)], "more": len(rows) > 20}, nil
}

func restoreCalendar(tx *sql.Tx, actor string, m management) (any, error) {
	var revision string
	err := tx.QueryRow("SELECT revision FROM calendar_bin WHERE id=? AND "+archiveOwner, m.Target, actor, actor).Scan(&revision)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missing
	}
	if err != nil {
		return nil, err
	}
	if revision != m.Revision {
		return nil, workspaceConflict
	}
	if _, err = tx.Exec("INSERT INTO calendars SELECT id,name,color,person,team FROM calendar_bin WHERE id=?", m.Target); err != nil {
		return nil, err
	}
	for _, table := range archiveTables {
		query := "INSERT INTO " + table + " SELECT * FROM bin_" + table + " WHERE calendar_id=?"
		switch table {
		case "import_batches":
			// Non-AUTOINCREMENT seq may have been reused while the calendar was absent.
			query = "INSERT INTO import_batches(calendar_id,id) SELECT calendar_id,id FROM bin_import_batches WHERE calendar_id=? ORDER BY seq"
		case "calendar_activity":
			query += " AND at>unixepoch()-1209600"
		case "workspace_receipts":
			// A later unrelated operation may already occupy this actor's key.
			query += " ON CONFLICT(actor,op_id) DO NOTHING"
		}
		if _, err = tx.Exec(query, m.Target); err != nil {
			return nil, err
		}
		if table == "events" {
			// sync_insert assigned fresh numbers. Restore the exact original cursor space.
			if _, err = tx.Exec(`UPDATE events SET sync_seq=(SELECT b.sync_seq FROM bin_events b
    WHERE b.calendar_id=events.calendar_id AND b.event_id=events.event_id) WHERE calendar_id=?`, m.Target); err != nil {
				return nil, err
			}
		}
		if _, err = tx.Exec("DELETE FROM bin_"+table+" WHERE calendar_id=?", m.Target); err != nil {
			return nil, err
		}
	}
	_, err = tx.Exec("DELETE FROM calendar_bin WHERE id=?", m.Target)
	return map[string]any{"ok": true, "id": m.Target}, err
}

func eventVersions(tx *sql.Tx, c calendarView, user string, w workspaceCommand) (any, error) {
	if w.Before == 0 {
		w.Before = math.MaxInt64
	}
	filter := " AND v.removal=1 AND e.live=0 AND v.replaced_version=json_extract(CAST(e.record AS TEXT),'$.version')"
	args := []any{c.ID, w.Before}
	if w.Op == "event.history" {
		cur, err := workspaceEventIncludingDeleted(tx, c.ID, w.EventID)
		if err != nil {
			return nil, err
		}
		if rank(c.Role) < 3 && cur.CreatorID != user {
			return nil, denied
		}
		filter = " AND v.event_id=?"
		args = append(args, w.EventID)
	} else if rank(c.Role) < 3 {
		filter += " AND json_extract(CAST(e.record AS TEXT),'$.creatorId')=?"
		args = append(args, user)
	}
	rows, err := tx.Query(`SELECT v.seq,v.at,v.actor,v.record,json_extract(CAST(e.record AS TEXT),'$.version')
 FROM event_versions v JOIN events e USING(calendar_id,event_id)
 WHERE v.calendar_id=? AND v.seq<? AND v.at>unixepoch()-2592000`+filter+" ORDER BY v.seq DESC LIMIT 21", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []map[string]any{}
	var seq int64
	more := false
	for rows.Next() {
		if len(items) == 20 {
			more = true
			break
		}
		var at, base int64
		var actor string
		var data []byte
		if err = rows.Scan(&seq, &at, &actor, &data, &base); err != nil {
			return nil, err
		}
		items = append(items, map[string]any{"seq": seq, "at": at, "actor": actor, "record": json.RawMessage(data), "baseVersion": base})
	}
	return map[string]any{"items": items, "more": more, "nextBefore": seq}, rows.Err()
}

func restoreVersion(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	current, err := workspaceEventIncludingDeleted(tx, w.CalendarID, w.EventID)
	if err != nil {
		return nil, err
	}
	if current.Version != w.BaseVersion {
		return nil, workspaceConflict
	}
	var raw []byte
	err = tx.QueryRow("SELECT record FROM event_versions WHERE calendar_id=? AND event_id=? AND seq=? AND at>unixepoch()-2592000", w.CalendarID, w.EventID, w.Revision).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missing
	}
	if err != nil {
		return nil, err
	}
	var old calendar.Record
	if err = json.Unmarshal(raw, &old); err != nil {
		return nil, err
	}
	restored, err := calendar.RestoreSQL(tx, user, current, old.Event)
	return map[string]any{"ok": true, "record": restored}, err
}
