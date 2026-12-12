package server

import (
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"mime"
	"slices"
	"strings"
	"timepin/calendar"
	"unicode"
	"unicode/utf8"
)

var workspaceConflict = problem{409, "内容已经改变，请刷新后再试"}

func workspaceWrite(ctx context.Context, tx *sql.Tx, c calendarView, u viewer, w workspaceCommand) (any, error) {
	switch w.Op {
	case "shift.save", "shift.delete":
		return writeTemplate(tx, u.ID, w)
	case "event.restore":
		return restoreVersion(tx, u.ID, w)
	case "notification.save":
		_, err := tx.Exec(`INSERT INTO notification_preferences VALUES(?,?,?) ON CONFLICT(user_id) DO UPDATE SET participants_only=excluded.participants_only,digest_time=excluded.digest_time`, u.ID, w.ParticipantsOnly, w.DigestTime)
		return notificationSettings{w.ParticipantsOnly, w.DigestTime}, err
	case "label.save", "label.delete":
		return writeLabel(tx, u.ID, w)
	case "memo.save", "memo.delete", "memo.schedule":
		return writeMemo(ctx, tx, c, u, w)
	}
	r, err := workspaceEvent(tx, c.ID, w.EventID)
	if err != nil {
		return nil, err
	}
	switch w.Op {
	case "thread.delete":
		result, err := tx.Exec("DELETE FROM event_posts WHERE calendar_id=? AND event_id=? AND id=?", c.ID, r.ID, w.ID)
		if err != nil {
			return nil, err
		}
		n, err := result.RowsAffected()
		if err != nil {
			return nil, err
		}
		if n != 1 {
			return nil, missing
		}
		err = workspaceActivity(tx, c.ID, u.ID, w.Op, r.ID, r.Event.Title)
		return map[string]bool{"ok": true}, err
	case "thread.post":
		return postEvent(tx, u, r, w)
	case "event.attend", "event.copy", "event.split":
		if r.Version != w.BaseVersion {
			return nil, workspaceConflict
		}
	default:
		return nil, invalid("未知协作写入操作")
	}
	if w.Op == "event.split" {
		return splitWorkspaceEvent(ctx, tx, c, u, w, r)
	}
	if w.Op == "event.attend" {
		old := r
		joined := slices.Contains(r.Event.Participants, u.ID)
		if joined != w.Joined {
			if w.Joined {
				if len(r.Event.Participants) >= 512 {
					return nil, invalid("参与人已达上限")
				}
				r.Event.Participants = append(r.Event.Participants, u.ID)
				slices.Sort(r.Event.Participants)
			} else {
				r.Event.Participants = slices.DeleteFunc(r.Event.Participants, func(id string) bool { return id == u.ID })
			}
			r.Version++
			raw, err := json.Marshal(r)
			if err != nil {
				return nil, err
			}
			if _, err = tx.Exec("UPDATE events SET record=? WHERE calendar_id=? AND event_id=?", raw, c.ID, r.ID); err != nil {
				return nil, err
			}
			if err = calendar.RecordActivity(tx, u.ID, w.Op, old, r); err != nil {
				return nil, err
			}
		}
		return map[string]any{"record": r}, nil
	}
	if r.Event.Repeat != nil {
		return nil, invalid("请选择单次事件作为复制模板")
	}
	copies := make([]calendar.Record, 0, len(w.Dates))
	for _, d := range w.Dates {
		e := r.Event
		e.Span, err = r.Event.Span.OnDate(d)
		if err != nil {
			return nil, invalid(err.Error())
		}
		copyID := "copy-" + hex.EncodeToString(digest(strings.Join([]string{c.ID, u.ID, w.OperationID, d}, "\x00"))[:20])
		added, err := writeWorkspaceEvent(ctx, tx, c, u, map[string]any{"op": "event.create", "eventId": copyID, "event": e})
		if err != nil {
			return nil, err
		}
		copies = append(copies, added)
	}
	return map[string]any{"items": copies}, nil
}

func createWorkspaceEvent(ctx context.Context, tx *sql.Tx, c calendarView, u viewer, e calendar.Event) (calendar.Record, error) {
	return writeWorkspaceEvent(ctx, tx, c, u, map[string]any{"op": "event.create", "eventId": id("event"), "event": e})
}
func writeWorkspaceEvent(ctx context.Context, tx *sql.Tx, c calendarView, u viewer, cmd map[string]any) (calendar.Record, error) {
	cmd["v"] = 1
	cmd["calendarId"] = c.ID
	cmd["operationId"] = id("workspace")
	raw, err := json.Marshal(cmd)
	if err != nil {
		return calendar.Record{}, err
	}
	result, err := calendar.ExecuteSQL(ctx, tx, c.Calendar, calendar.Principal{ID: u.ID, Role: c.Role}, raw)
	if err != nil {
		return calendar.Record{}, err
	}
	var reply struct {
		Code, Detail string
		Record       calendar.Record
	}
	if err = json.Unmarshal(result, &reply); err != nil {
		return reply.Record, err
	}
	if reply.Code == "conflict" {
		return reply.Record, workspaceConflict
	}
	if reply.Code != "ok" {
		return reply.Record, invalid(reply.Detail)
	}
	return reply.Record, nil
}

func writeLabel(tx *sql.Tx, actor string, w workspaceCommand) (any, error) {
	if !validName(w.Name) && w.Op == "label.save" {
		return nil, invalid("标签名称需为 1～80 个字符")
	}
	if w.ID == "" {
		if w.BaseVersion != 0 {
			return nil, workspaceConflict
		}
		w.ID = id("label")
	}
	var result sql.Result
	var err error
	switch {
	case w.Op == "label.delete":
		var used bool
		if err = tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM workspace_search WHERE calendar_id=? AND live=1 AND label=?)`, w.CalendarID, w.ID).Scan(&used); err != nil {
			return nil, err
		}
		if used {
			return nil, problem{409, "请先移除日程上的这个标签"}
		}
		if err = tx.QueryRow("SELECT name FROM calendar_labels WHERE calendar_id=? AND id=? AND version=?", w.CalendarID, w.ID, w.BaseVersion).Scan(&w.Name); errors.Is(err, sql.ErrNoRows) {
			return nil, workspaceConflict
		} else if err != nil {
			return nil, err
		}
		result, err = tx.Exec("UPDATE calendar_labels SET version=-version-1,name='',color='' WHERE calendar_id=? AND id=? AND version=? AND version>0", w.CalendarID, w.ID, w.BaseVersion)
	case w.BaseVersion == 0:
		result, err = tx.Exec("INSERT INTO calendar_labels(calendar_id,id,name,color,version) VALUES(?,?,?,?,1) ON CONFLICT DO NOTHING", w.CalendarID, w.ID, w.Name, strings.ToUpper(w.Color))
	default:
		result, err = tx.Exec("UPDATE calendar_labels SET name=?,color=?,version=version+1 WHERE calendar_id=? AND id=? AND version=?", w.Name, strings.ToUpper(w.Color), w.CalendarID, w.ID, w.BaseVersion)
	}
	value, err := versionResult(result, err, w)
	if err == nil {
		err = workspaceActivity(tx, w.CalendarID, actor, w.Op, "", w.Name)
	}
	return value, err
}

func versionResult(res sql.Result, err error, w workspaceCommand) (any, error) {
	if err != nil {
		return nil, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return nil, err
	}
	if n != 1 {
		return nil, workspaceConflict
	}
	return map[string]any{"id": w.ID, "version": w.BaseVersion + 1}, nil
}

func writeMemo(ctx context.Context, tx *sql.Tx, c calendarView, u viewer, w workspaceCommand) (any, error) {
	if w.Op == "memo.save" && strings.TrimSpace(w.Title) == "" {
		return nil, invalid("备忘标题不能为空")
	}
	if w.ID == "" {
		if w.BaseVersion != 0 {
			return nil, workspaceConflict
		}
		w.ID = id("memo")
	}
	var result sql.Result
	var err error
	var title string
	switch {
	case w.Op == "memo.save":
		title = w.Title
		if w.BaseVersion == 0 {
			result, err = tx.Exec("INSERT INTO calendar_memos(calendar_id,id,creator_id,title,notes,version) VALUES(?,?,?,?,?,1) ON CONFLICT DO NOTHING", c.ID, w.ID, u.ID, w.Title, w.Notes)
		} else {
			result, err = tx.Exec("UPDATE calendar_memos SET title=?,notes=?,version=version+1 WHERE calendar_id=? AND id=? AND version=?", w.Title, w.Notes, c.ID, w.ID, w.BaseVersion)
		}
	case w.Op == "memo.delete" || w.Op == "memo.schedule":
		var notes string
		err = tx.QueryRow("SELECT title,notes FROM calendar_memos WHERE calendar_id=? AND id=? AND version=?", c.ID, w.ID, w.BaseVersion).Scan(&title, &notes)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, workspaceConflict
		}
		if err != nil {
			return nil, err
		}
		result, err = tx.Exec("UPDATE calendar_memos SET version=-version-1,title='',notes='' WHERE calendar_id=? AND id=? AND version=? AND version>0", c.ID, w.ID, w.BaseVersion)
		if err == nil && w.Op == "memo.schedule" {
			r, err := createWorkspaceEvent(ctx, tx, c, u, calendar.Event{Title: title, Notes: notes, Span: w.Span})
			if err != nil {
				return nil, err
			}
			if err = workspaceActivity(tx, c.ID, u.ID, w.Op, r.ID, title); err != nil {
				return nil, err
			}
			return map[string]any{"record": r}, nil
		}
	}
	value, err := versionResult(result, err, w)
	if err == nil {
		err = workspaceActivity(tx, c.ID, u.ID, w.Op, "", title)
	}
	return value, err
}

func workspaceActivity(tx *sql.Tx, cal, actor, kind, eventID, title string) error {
	_, err := tx.Exec("INSERT INTO calendar_activity(calendar_id,actor,kind,event_id,title) VALUES(?,?,?,?,?)", cal, actor, kind, eventID, title)
	return err
}

func postEvent(tx *sql.Tx, u viewer, r calendar.Record, w workspaceCommand) (any, error) {
	var data []byte
	if w.Data != "" {
		if strings.TrimSpace(w.Name) == "" || strings.ContainsAny(w.Name, "/\\") || strings.ContainsFunc(w.Name, unicode.IsControl) {
			return nil, invalid("附件文件名无效")
		}
		decoded, err := base64.StdEncoding.Strict().DecodeString(w.Data)
		if err != nil || len(decoded) == 0 || len(decoded) > 4<<20 {
			return nil, invalid("附件需为有效的 Base64，文件限 4 MiB")
		}
		data = decoded
		if w.Mime == "" {
			w.Mime = "application/octet-stream"
		}
		media, _, err := mime.ParseMediaType(w.Mime)
		if err != nil || !strings.Contains(media, "/") {
			return nil, invalid("附件类型无效")
		}
		w.Mime = media
		var used int64
		if err = tx.QueryRow("SELECT coalesce(sum(bytes),0) FROM event_posts WHERE calendar_id=?", r.CalendarID).Scan(&used); err != nil {
			return nil, err
		}
		if used+int64(len(data)) > 256<<20 {
			return nil, problem{413, "本日历附件已达 256 MiB 上限"}
		}
	} else if w.Name != "" || w.Mime != "" || strings.TrimSpace(w.Text) == "" {
		return nil, invalid("请填写讨论内容或选择非空文件")
	}
	if utf8.RuneCountInString(w.Text) > 4000 {
		return nil, invalid("讨论内容过长")
	}
	postID := id("post")
	_, err := tx.Exec("INSERT INTO event_posts(calendar_id,event_id,id,actor,text,name,mime,bytes,data) VALUES(?,?,?,?,?,?,?,?,?)", r.CalendarID, r.ID, postID, u.ID, w.Text, w.Name, w.Mime, len(data), data)
	if err != nil {
		return nil, err
	}
	err = workspaceActivity(tx, r.CalendarID, u.ID, w.Op, r.ID, r.Event.Title)
	return map[string]any{"id": postID}, err
}

func splitWorkspaceEvent(ctx context.Context, tx *sql.Tx, c calendarView, u viewer, w workspaceCommand, r calendar.Record) (any, error) {
	past, next, err := r.Event.SplitAt(w.On, w.Event)
	if errors.Is(err, calendar.ErrSeriesExceptions) {
		return nil, problem{409, err.Error()}
	}
	if err != nil {
		return nil, invalid(err.Error())
	}
	cmd := map[string]any{"op": "event.replace", "eventId": r.ID, "baseVersion": r.Version}
	switch {
	case past != nil:
		cmd["event"] = past
	case next != nil:
		cmd["event"] = next
	default:
		cmd["op"] = "event.delete"
	}
	original, err := writeWorkspaceEvent(ctx, tx, c, u, cmd)
	if err != nil {
		return nil, err
	}
	result := map[string]any{"record": original}
	if past != nil && next != nil {
		newID := w.FollowingID
		if newID == "" {
			newID = id("event")
		}
		result["following"], err = writeWorkspaceEvent(ctx, tx, c, u, map[string]any{"op": "event.create", "eventId": newID, "event": next})
	}
	return result, err
}
