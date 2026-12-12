package server

import (
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"slices"
	"timepin/calendar"
)

func isCollaboration(op string) bool {
	switch op {
	case "collab.members", "availability.share", "availability.query", "poll.create", "poll.vote", "poll.close", "poll.list", "swap.request", "swap.respond", "swap.list", "event.ack", "event.readers":
		return true
	}
	return false
}

func collaboration(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	switch w.Op {
	case "event.ack", "event.readers":
		record, err := workspaceEvent(tx, w.CalendarID, w.EventID)
		if err != nil {
			return nil, err
		}
		if w.Op == "event.ack" {
			if record.Version != w.BaseVersion {
				return nil, workspaceConflict
			}
			_, err = tx.Exec(`INSERT INTO event_reads VALUES(?,?,?,?) ON CONFLICT(calendar_id,event_id,user_id)
    DO UPDATE SET version=excluded.version`, w.CalendarID, w.EventID, user, w.BaseVersion)
			return map[string]bool{"ok": true}, err
		}
		members, err := collabMembers(tx, w.CalendarID)
		if err != nil {
			return nil, err
		}
		readers, err := consoleRows(tx, "SELECT user_id FROM event_reads WHERE calendar_id=? AND event_id=? AND version=?", w.CalendarID, w.EventID, record.Version)
		if err != nil {
			return nil, err
		}
		seen := map[any]bool{}
		for _, reader := range readers {
			seen[reader["user_id"]] = true
		}
		for _, m := range members {
			delete(m, "sharing")
			m["read"] = seen[m["id"]]
		}
		return map[string]any{"version": record.Version, "items": members}, nil
	case "swap.list":
		if w.Before == 0 {
			w.Before = math.MaxInt64
		}
		items, err := consoleRows(tx, `SELECT seq,id,requester requesterId,participant participantId,
  event_id eventId,other_event otherEventId,title,other_title otherTitle,day,other_day otherDay,status
  FROM shift_swaps WHERE calendar_id=? AND ? IN (requester,participant) AND seq<? ORDER BY seq DESC LIMIT 21`, w.CalendarID, user, w.Before)
		if err != nil {
			return nil, err
		}
		n := min(20, len(items))
		var before any
		if n > 0 {
			before = items[n-1]["seq"]
		}
		return map[string]any{"items": items[:n], "more": len(items) > 20, "nextBefore": before}, nil
	case "swap.request":
		if w.EventID == w.OtherEventID || w.ParticipantID == user {
			return nil, invalid("请选择另一位成员的不同班次")
		}
		first, err := verifyShift(tx, w.CalendarID, w.EventID, w.BaseVersion, user, w.ParticipantID)
		if err != nil {
			return nil, err
		}
		second, err := verifyShift(tx, w.CalendarID, w.OtherEventID, w.OtherVersion, w.ParticipantID, user)
		if err != nil {
			return nil, err
		}
		request := id("swap")
		result, err := tx.Exec(`INSERT INTO shift_swaps(id,calendar_id,requester,participant,event_id,other_event,first_version,other_version,title,other_title,day,other_day)
  VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING`, request, w.CalendarID, user, w.ParticipantID, w.EventID, w.OtherEventID, w.BaseVersion, w.OtherVersion, first.Event.Title, second.Event.Title, first.Event.Span.Start, second.Event.Span.Start)
		if err != nil {
			return nil, err
		}
		if n, err := result.RowsAffected(); err != nil || n != 1 {
			return nil, workspaceConflict
		}
		return map[string]string{"id": request}, nil
	case "swap.respond":
		return respondSwap(tx, user, w)
	}
	return availability(tx, user, w)
}

// The two principals authorize edits to their own respective shifts. No
// participants, versions or replacement content are taken from the response.
func verifyShift(tx *sql.Tx, cal, id string, version int64, from, to string) (calendar.Record, error) {
	var zero calendar.Record
	c, err := automationAccess(tx, cal, from)
	if err != nil {
		return zero, err
	}
	r, err := workspaceEvent(tx, cal, id)
	if err != nil {
		return zero, err
	}
	if rank(c.Role) < 3 && !(c.Role == "contributor" && from == r.CreatorID) {
		return zero, denied
	}
	if r.Version != version {
		return zero, workspaceConflict
	}
	if r.Event.Shift == nil || r.Event.Shift.Kind != "work" || r.Event.Repeat != nil {
		return zero, invalid("只能交换非重复工作班")
	}
	p := r.Event.Participants
	if !slices.Contains(p, from) || slices.Contains(p, to) {
		return zero, workspaceConflict
	}
	return r, nil
}

func respondSwap(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	var left, right, requester, participant, status string
	var lv, rv int64
	err := tx.QueryRow(`SELECT requester,participant,event_id,other_event,first_version,other_version,status FROM shift_swaps WHERE id=? AND calendar_id=? AND ? IN(requester,participant)`, w.ID, w.CalendarID, user).Scan(&requester, &participant, &left, &right, &lv, &rv, &status)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, missing
	}
	if err != nil {
		return nil, err
	}
	if status != "pending" {
		return nil, workspaceConflict
	}
	if (w.Decision == "cancel") != (user == requester) {
		return nil, denied
	}
	switch w.Decision {
	case "cancel":
		status = "canceled"
	case "decline":
		status = "declined"
	case "accept":
		first, err := verifyShift(tx, w.CalendarID, left, lv, requester, participant)
		if err != nil {
			return nil, err
		}
		second, err := verifyShift(tx, w.CalendarID, right, rv, participant, requester)
		if err != nil {
			return nil, err
		}
		for _, pair := range []struct {
			r        calendar.Record
			from, to string
		}{{first, requester, participant}, {second, participant, requester}} {
			r := pair.r
			p := slices.Clone(r.Event.Participants)
			p[slices.Index(p, pair.from)] = pair.to
			slices.Sort(p)
			r.Event.Participants = p
			r.Version++
			raw, err := json.Marshal(r)
			if err != nil {
				return nil, err
			}
			if _, err = tx.Exec("UPDATE events SET record=? WHERE calendar_id=? AND event_id=?", raw, w.CalendarID, r.ID); err != nil {
				return nil, err
			}
			if err = calendar.RecordActivity(tx, user, "swap.accept", pair.r, r); err != nil {
				return nil, err
			}
		}
		status = "accepted"
	default:
		return nil, invalid("请选择接受、拒绝或取消")
	}
	_, err = tx.Exec("UPDATE shift_swaps SET status=? WHERE id=?", status, w.ID)
	return map[string]bool{"ok": true}, err
}
