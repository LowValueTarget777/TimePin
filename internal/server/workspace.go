package server

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"strings"
	"timepin/calendar"
	contract "timepin/contract/v1"
)

type workspaceCommand struct {
	Content, URL                                                     string
	CalendarIDs, MemberIDs                                           []string
	Date, OtherEventID, Decision                                     string
	OtherVersion                                                     int64
	Trigger, Time, TimeZone, Keyword, Destination                    string
	Enabled, ParticipantOnly                                         bool
	Shift                                                            *calendar.Shift
	ReminderMinutes                                                  []int
	Start, End, From                                                 string
	StandardMinutes                                                  int
	HolidayDates                                                     []string
	On, FollowingID                                                  string
	Cancel                                                           bool
	Event                                                            *calendar.Event
	Op, CalendarID, OperationID, EventID, ID, LabelID, ParticipantID string
	Name, Text, Title, Notes, Color, Mime, Data, DigestTime          string
	BaseVersion, Before, Revision                                    int64
	Dates                                                            []string
	Span                                                             calendar.Span
	Joined, ParticipantsOnly                                         bool
}

type notificationSettings struct {
	ParticipantsOnly bool   `json:"participantsOnly"`
	DigestTime       string `json:"digestTime"`
}

func notificationPreferences(tx *sql.Tx, user string) (notificationSettings, error) {
	var v notificationSettings
	err := tx.QueryRow("SELECT participants_only,digest_time FROM notification_preferences WHERE user_id=?", user).Scan(&v.ParticipantsOnly, &v.DigestTime)
	if errors.Is(err, sql.ErrNoRows) {
		return v, nil
	}
	return v, err
}

func (a *App) workspace(_ http.ResponseWriter, r *http.Request) (any, error) {
	var raw json.RawMessage
	if err := input(r, &raw); err != nil {
		return nil, err
	}
	return transaction(r.Context(), a.DB, func(tx *sql.Tx) (any, error) {
		s, err := identity(tx, r)
		if err != nil {
			return nil, err
		}
		if expected := r.Header.Get("X-TimePin-User"); expected != "" && expected != s.user.ID {
			return nil, problem{409, "账号已切换，请重新打开日历"}
		}
		return a.workspaceExecute(r.Context(), tx, s, raw)
	})
}

func (a *App) workspaceExecute(ctx context.Context, tx *sql.Tx, s access, raw json.RawMessage) (any, error) {
	var w workspaceCommand
	if err := json.Unmarshal(raw, &w); err != nil {
		return nil, invalid("协作参数格式有误")
	}
	tool, ok := contract.Find(w.Op)
	if !ok || tool.Route != "workspace" || tool.Op != w.Op {
		return nil, invalid("未知协作操作")
	}
	if err := contract.ValidateManagement(raw); err != nil {
		return nil, invalid("协作操作的参数无效")
	}
	var c calendarView
	if strings.HasPrefix(w.Op, "notification.") {
		if s.target != "" {
			return nil, denied
		}
	} else {
		var err error
		c, err = s.calendar(tx, w.CalendarID)
		if err != nil {
			return nil, err
		}
		switch w.Op {
		case "shift.save", "shift.delete", "label.save", "label.delete":
			if rank(c.Role) < 3 {
				return nil, denied
			}
		case "event.trash", "event.history", "event.restore", "event.copy", "event.split", "memo.save", "memo.delete", "memo.schedule":
			if rank(c.Role) < 2 {
				return nil, denied
			}
		case "thread.post", "thread.delete", "event.attend":
			// A read-only API token never has a write path. Logged-in members can
			// independently participate even on a calendar whose events they only read.
			if s.target != "" && rank(s.role) < 2 {
				return nil, denied
			}
		}
	}
	if w.Op == "ics.export" {
		return exportICS(tx, c.ID)
	}
	if w.Op == "ics.preview" {
		if rank(c.Role) < 2 {
			return nil, denied
		}
		b, err := parseCalendarFile(w.Content, w.TimeZone, "ics", c.ID)
		if err != nil {
			return nil, err
		}
		return map[string]any{"batch": b}, nil
	}
	if strings.HasPrefix(w.Op, "subscription.") {
		if s.target != "" || rank(c.Role) < 2 {
			return nil, denied
		}
		if w.Op == "subscription.list" {
			return feedOperation(tx, s.user.ID, w)
		}
	}
	if isCollaboration(w.Op) {
		if s.target != "" {
			return nil, denied
		}
		if w.OperationID == "" {
			return collaboration(tx, s.user.ID, w)
		}
	}
	if strings.HasPrefix(w.Op, "automation.") {
		if s.target != "" {
			return nil, denied
		}
		if w.OperationID == "" {
			return a.readAutomation(tx, s.user.ID, w)
		}
	}
	if w.Op == "shift.stats" {
		return shiftStats(ctx, tx, c, w)
	}
	if w.Op == "shift.list" {
		return listTemplates(tx, w)
	}
	if w.Op == "event.trash" || w.Op == "event.history" {
		return eventVersions(tx, c, s.user.ID, w)
	}
	if w.OperationID == "" {
		return workspaceRead(tx, s.user.ID, w)
	}
	requiredRank := 0
	if w.ID != "" && strings.HasPrefix(w.Op, "memo.") {
		var creator string
		err := tx.QueryRow("SELECT creator_id FROM calendar_memos WHERE calendar_id=? AND id=?", c.ID, w.ID).Scan(&creator)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return nil, err
		}
		if err == nil && creator != s.user.ID {
			requiredRank = 3
			if rank(c.Role) < requiredRank {
				return nil, denied
			}
		}
	}
	if w.Op == "thread.delete" {
		var author string
		err := tx.QueryRow("SELECT actor FROM event_posts WHERE calendar_id=? AND event_id=? AND id=?", c.ID, w.EventID, w.ID).Scan(&author)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return nil, err
		}
		if err == nil && author != s.user.ID {
			requiredRank = 4
			if rank(c.Role) < requiredRank {
				return nil, denied
			}
		}
	}
	if w.Op == "event.restore" || w.Op == "event.split" {
		r, err := workspaceEventIncludingDeleted(tx, c.ID, w.EventID)
		if err != nil {
			return nil, err
		}
		if r.CreatorID != s.user.ID {
			requiredRank = 3
			if rank(c.Role) < requiredRank {
				return nil, denied
			}
		}
	}
	// Canonicalize only supplied fields. Adding a future optional struct field
	// must not change fingerprints of existing operations.
	var supplied map[string]any
	if err := json.Unmarshal(raw, &supplied); err != nil {
		return nil, err
	}
	canonical, err := json.Marshal(supplied)
	if err != nil {
		return nil, err
	}
	fingerprint := sha256.Sum256(canonical)
	hash := fingerprint[:]
	var old, body []byte
	var receiptRank int
	err = tx.QueryRow("SELECT hash,result,required_rank FROM workspace_receipts WHERE actor=? AND op_id=?", s.user.ID, w.OperationID).Scan(&old, &body, &receiptRank)
	if err == nil {
		if rank(c.Role) < receiptRank {
			return nil, denied
		}
		if !bytes.Equal(old, hash) {
			return nil, problem{409, "操作编号已用于其他请求"}
		}
		return json.RawMessage(body), nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}
	defer a.wakeAutomations()
	var result any
	if isCollaboration(w.Op) {
		result, err = collaboration(tx, s.user.ID, w)
	} else if strings.HasPrefix(w.Op, "subscription.") {
		result, err = feedOperation(tx, s.user.ID, w)
	} else if strings.HasPrefix(w.Op, "automation.") {
		result, err = a.writeAutomation(tx, s.user.ID, w)
	} else {
		result, err = workspaceWrite(ctx, tx, c, s.user, w)
	}
	if err != nil {
		return nil, err
	}
	body, err = json.Marshal(result)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec("INSERT INTO workspace_receipts VALUES(?,?,?,?,NULLIF(?,''),?)", s.user.ID, w.OperationID, hash, body, c.ID, requiredRank)
	return result, err
}

func isWorkspaceMutation(op string) bool {
	t, ok := contract.Find(op)
	return ok && t.Route == "workspace" && !workspaceReadTool(op)
}
func (a *App) workspaceJSON(ctx context.Context, tx *sql.Tx, u viewer, raw json.RawMessage) (json.RawMessage, error) {
	value, err := a.workspaceExecute(ctx, tx, access{user: u}, raw)
	if err != nil {
		return nil, err
	}
	return json.Marshal(value)
}

const workspacePage = 50

func workspaceRead(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	if w.Before == 0 {
		w.Before = math.MaxInt64
	}
	var rows []map[string]any
	var err error
	switch w.Op {
	case "notification.detail":
		return notificationPreferences(tx, user)
	case "event.search":
		from, order := "workspace_search", "seq"
		filter := ""
		args := []any{w.CalendarID, w.Before}
		if w.Text != "" {
			if query := searchTrigrams(w.Text); query != "" {
				from = "workspace_tri CROSS JOIN workspace_search ON workspace_search.seq=workspace_tri.rowid"
				order = "workspace_tri.rowid"
				filter += " AND workspace_tri MATCH ?"
				args = append(args, query)
			}
			filter += " AND instr(workspace_search.terms,lower(?))>0"
			args = append(args, w.Text)
		}
		if w.LabelID != "" {
			filter += " AND label=?"
			args = append(args, w.LabelID)
		}
		if w.ParticipantID != "" {
			filter += " AND EXISTS(SELECT 1 FROM json_each(people) WHERE value=?)"
			args = append(args, w.ParticipantID)
		}
		// Limit matching event keys before fetching full records with potentially lengthy notes.
		rows, err = consoleRows(tx, `WITH hits AS MATERIALIZED (
  SELECT seq,calendar_id,event_id FROM `+from+` WHERE calendar_id=? AND live=1 AND `+order+`<? `+filter+` ORDER BY `+order+` DESC LIMIT 51)
  SELECT hits.seq,e.record FROM hits JOIN events e USING(calendar_id,event_id) ORDER BY hits.seq DESC`, args...)
	case "label.list":
		rows, err = consoleRows(tx, "SELECT seq,id,name,color,version FROM calendar_labels WHERE calendar_id=? AND version>0 AND seq<? ORDER BY seq DESC LIMIT 51", w.CalendarID, w.Before)
	case "memo.list":
		rows, err = consoleRows(tx, "SELECT seq,id,creator_id creatorId,title,notes,version FROM calendar_memos WHERE calendar_id=? AND version>0 AND seq<? ORDER BY seq DESC LIMIT 51", w.CalendarID, w.Before)
	case "activity.list":
		rows, err = consoleRows(tx, `SELECT a.seq,a.actor actorId,coalesce(nullif(p.display_name,''),u.name,a.actor) actorName,a.kind,a.event_id eventId,a.title,a.previous 'before',a.current 'after',a.at
   FROM calendar_activity a LEFT JOIN users u ON u.id=a.actor LEFT JOIN profiles p ON p.user_id=a.actor WHERE a.calendar_id=? AND a.seq<? AND a.at>=unixepoch()-1209600 ORDER BY a.seq DESC LIMIT 51`, w.CalendarID, w.Before)
	case "thread.list", "attachment.get":
		if _, err := workspaceEvent(tx, w.CalendarID, w.EventID); err != nil {
			return nil, err
		}
		if w.Op == "attachment.get" {
			var name, mime string
			var data []byte
			err := tx.QueryRow("SELECT name,mime,data FROM event_posts WHERE calendar_id=? AND event_id=? AND id=? AND bytes>0", w.CalendarID, w.EventID, w.ID).Scan(&name, &mime, &data)
			if errors.Is(err, sql.ErrNoRows) {
				return nil, missing
			}
			return map[string]any{"name": name, "mime": mime, "data": data}, err
		}
		rows, err = consoleRows(tx, `SELECT t.seq,t.id,t.actor actorId,coalesce(nullif(p.display_name,''),u.name,t.actor) actorName,t.text,t.name,t.mime,t.bytes size,t.at
  FROM event_posts t LEFT JOIN users u ON u.id=t.actor LEFT JOIN profiles p ON p.user_id=t.actor WHERE calendar_id=? AND event_id=? AND seq<? ORDER BY seq DESC LIMIT 51`, w.CalendarID, w.EventID, w.Before)
	default:
		return nil, invalid("此操作需要操作编号")
	}
	if err != nil {
		return nil, err
	}
	more := len(rows) > workspacePage
	if more {
		rows = rows[:workspacePage]
	}
	var next int64
	items := make([]any, 0, len(rows))
	for _, row := range rows {
		next = row["seq"].(int64)
		if record, ok := row["record"].([]byte); ok {
			items = append(items, json.RawMessage(record))
			continue
		}
		if w.Op == "activity.list" {
			for _, key := range []string{"before", "after"} {
				if value, ok := row[key].(string); ok {
					row[key] = json.RawMessage(value)
				}
			}
		}
		items = append(items, row)
	}
	return map[string]any{"items": items, "more": more, "nextBefore": next}, nil
}

func workspaceEvent(tx *sql.Tx, cal, eventID string) (calendar.Record, error) {
	r, err := workspaceEventIncludingDeleted(tx, cal, eventID)
	if err == nil && r.Deleted {
		return r, missing
	}
	return r, err
}
func workspaceEventIncludingDeleted(tx *sql.Tx, cal, eventID string) (calendar.Record, error) {
	var r calendar.Record
	var data []byte
	err := tx.QueryRow("SELECT record FROM events WHERE calendar_id=? AND event_id=?", cal, eventID).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return r, missing
	}
	if err != nil {
		return r, err
	}
	err = json.Unmarshal(data, &r)
	return r, err
}

// SQLite lower() folds only ASCII. Keep exactly the same normalization as
// workspace_search. Use bounded literal trigrams without FTS query syntax.
func searchTrigrams(text string) string {
	if strings.ContainsRune(text, 0) {
		return ""
	}
	r := []rune(text)
	if len(r) < 3 {
		return ""
	}
	for i, v := range r {
		if v >= 'A' && v <= 'Z' {
			r[i] = v + 32
		}
	}
	chunks := []string{}
	for _, i := range []int{len(r) - 3, 0, (len(r) - 3) / 2} {
		s := "\"" + strings.ReplaceAll(string(r[i:i+3]), "\"", "\"\"") + "\""
		if len(chunks) == 0 || chunks[0] != s && chunks[len(chunks)-1] != s {
			chunks = append(chunks, s)
		}
	}
	return strings.Join(chunks, " AND ")
}
