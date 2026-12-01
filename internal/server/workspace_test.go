package server

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"testing"
)

func TestCalendarWorkspace(t *testing.T) {
	path := filepath.Join(t.TempDir(), "timepin.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	alice, bob := newClient(), newClient()
	register := func(c *http.Client, name string) string {
		return h.send(c, "register", obj{"name": name, "password": "test-only-passphrase"}, 200)["id"].(string)
	}
	ownerID := register(alice, "Owner")
	bobID := register(bob, "Member")
	// A dialog opened by the owner must not save using another tab's new session.
	raw, _ := json.Marshal(obj{"op": "notification.save", "operationId": "stale-tab", "participantsOnly": true, "digestTime": "01:00"})
	req, _ := http.NewRequest("POST", srv.URL+"/api/v1/workspace", bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-TimePin-User", ownerID)
	cross, err := bob.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	cross.Body.Close()
	if cross.StatusCode != http.StatusConflict {
		t.Fatal("stale tab accepted", cross.StatusCode)
	}
	if h.send(bob, "workspace", obj{"op": "notification.detail"}, 200)["digestTime"] != "" {
		t.Fatal("stale tab changed account")
	}

	cal := h.send(alice, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"].(string)
	ws := func(c *http.Client, op string, args obj, status int) obj {
		if args == nil {
			args = obj{}
		}
		args["op"] = op
		if op != "notification.save" && op != "notification.detail" {
			args["calendarId"] = cal
		}
		return h.send(c, "workspace", args, status)
	}
	ws(bob, "activity.list", nil, 403)
	h.manage(alice, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "Member", "role": "reader"}, 200)
	label := ws(alice, "label.save", obj{"operationId": "palette", "id": "label-night", "baseVersion": 0, "name": "夜班", "color": "#665500"}, 200)
	if label["id"] != "label-night" {
		t.Fatal(label)
	}
	ws(bob, "label.save", obj{"operationId": "no", "name": "X", "color": "#555555", "baseVersion": 0}, 403)
	event := obj{"title": "工厂值班", "span": obj{"kind": "timed", "start": "2026-03-07T22:00:00-05:00", "end": "2026-03-08T06:00:00-04:00", "zone": "America/New_York"}, "labelId": label["id"], "notes": "带证件", "location": "三厂", "url": "https://example.org", "reminderMinutes": []int{5, 30}, "checklist": []obj{{"text": "交接", "done": false}}, "pinned": true, "countdown": true}
	record := h.send(alice, "commands", obj{"v": 1, "op": "event.create", "calendarId": cal, "operationId": "create", "eventId": "shift", "event": event}, 200)
	if record["code"] != "ok" {
		t.Fatal(record)
	}
	copyReq := obj{"operationId": "copy", "eventId": "shift", "baseVersion": 1, "dates": []string{"2026-03-14", "2026-03-25"}}
	copies := ws(alice, "event.copy", copyReq, 200)
	items := copies["items"].([]any)
	if len(items) != 2 || items[0].(obj)["event"].(obj)["span"].(obj)["start"] != "2026-03-14T22:00:00-04:00" {
		t.Fatal(copies)
	}
	if !reflect.DeepEqual(copies, ws(alice, "event.copy", copyReq, 200)) {
		t.Fatal("copy replay")
	}
	ws(alice, "event.copy", obj{"operationId": "atomic", "eventId": "shift", "baseVersion": 1, "dates": []string{"2026-04-01", "2026-02-31"}}, 400)
	found := ws(bob, "event.search", obj{"text": "证件", "labelId": "label-night"}, 200)
	if len(found["items"].([]any)) != 3 {
		t.Fatal(found)
	}
	ws(alice, "label.delete", obj{"id": "label-night", "baseVersion": 1, "operationId": "used"}, 409)
	attend := obj{"operationId": "attend", "eventId": "shift", "baseVersion": 1, "joined": true}
	joined := ws(bob, "event.attend", attend, 200)
	if ids := joined["record"].(obj)["event"].(obj)["participants"].([]any); len(ids) != 1 || ids[0] != bobID {
		t.Fatal(joined)
	}
	ws(bob, "event.attend", obj{"operationId": "stale", "eventId": "shift", "baseVersion": 1, "joined": false}, 409)
	if len(ws(alice, "event.search", obj{"participantId": bobID}, 200)["items"].([]any)) != 1 {
		t.Fatal("participant search")
	}
	post := obj{"operationId": "post", "eventId": "shift", "text": "交班文件", "mime": "application/pdf", "name": "交班.pdf", "data": base64.StdEncoding.EncodeToString([]byte("test document"))}
	postID := ws(bob, "thread.post", post, 200)["id"]
	thread := ws(alice, "thread.list", obj{"eventId": "shift"}, 200)["items"].([]any)
	if len(thread) != 1 || thread[0].(obj)["actorName"] != "Member" || thread[0].(obj)["data"] != nil {
		t.Fatal(thread)
	}
	if data := ws(alice, "attachment.get", obj{"eventId": "shift", "id": postID}, 200)["data"]; data != post["data"] {
		t.Fatal("attachment bytes")
	}
	own := ws(alice, "thread.post", obj{"operationId": "another", "eventId": "shift", "text": "临时讨论"}, 200)["id"]
	ws(bob, "thread.delete", obj{"operationId": "delete", "eventId": "shift", "id": own}, 403)
	rm := obj{"operationId": "cleanup", "eventId": "shift", "id": own}
	ws(alice, "thread.delete", rm, 200)
	ws(alice, "thread.delete", rm, 200)
	link := h.manage(alice, "calendar.share", obj{"target": cal, "enabled": true}, 200)["token"].(string)
	public := h.send(newClient(), "public/"+link+"?start=2026-03-07&end=2026-03-09&zone=UTC", nil, 200)["result"].(obj)["occurrences"].([]any)[0].(obj)
	for _, k := range []string{"notes", "labelId", "participants", "reminderMinutes"} {
		if _, ok := public[k]; ok {
			t.Fatalf("public leaked %s", k)
		}
	}
	edit := obj{"title": "工厂晚班", "span": event["span"]}
	h.send(alice, "commands", obj{"v": 1, "op": "event.replace", "calendarId": cal, "operationId": "update", "eventId": "shift", "event": edit, "baseVersion": 2}, 200)
	feed := ws(bob, "activity.list", nil, 200)["items"].([]any)
	last := feed[0].(obj)
	if last["actorName"] != "Owner" || last["before"].(obj)["title"] != "工厂值班" || last["after"].(obj)["title"] != "工厂晚班" {
		t.Fatal(last)
	}
	memo := ws(alice, "memo.save", obj{"id": "one", "operationId": "memo", "baseVersion": 0, "title": "暂定", "notes": "确认后排期"}, 200)
	ws(bob, "memo.schedule", obj{"id": memo["id"], "baseVersion": 1, "operationId": "denied", "span": event["span"]}, 403)
	schedule := obj{"id": "one", "operationId": "schedule", "baseVersion": 1, "span": obj{"kind": "date", "start": "2026-12-01", "end": "2026-12-02"}}
	first := ws(alice, "memo.schedule", schedule, 200)
	if !reflect.DeepEqual(first, ws(alice, "memo.schedule", schedule, 200)) || len(ws(alice, "memo.list", nil, 200)["items"].([]any)) != 0 {
		t.Fatal("memo conversion not atomic")
	}
	ws(alice, "memo.save", obj{"id": "one", "operationId": "reuse", "baseVersion": 0, "title": "同号新草稿"}, 409)
	prefs := ws(bob, "notification.save", obj{"operationId": "notify", "participantsOnly": true, "digestTime": "08:15"}, 200)
	if !reflect.DeepEqual(prefs, h.send(bob, "state", nil, 200)["notification"]) || ws(alice, "notification.detail", nil, 200)["digestTime"] != "" {
		t.Fatal("account notification isolation")
	}
	h.manage(alice, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "Member", "role": "remove"}, 200)
	ws(bob, "attachment.get", obj{"eventId": "shift", "id": postID}, 403)
	ws(bob, "thread.post", post, 403)
	ws(bob, "event.attend", attend, 403)
	ws(bob, "event.search", nil, 403)
	if _, err = db.Exec("PRAGMA user_version=12"); err != nil {
		t.Fatal(err)
	}
	reopened, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	var count int
	if err = reopened.QueryRow("SELECT count(*) FROM events WHERE calendar_id=? AND live=1", cal).Scan(&count); err != nil || count != 4 {
		t.Fatalf("reopen %d %v", count, err)
	}
}

func TestWorkspaceSplitRetainsExceptionsAndAuthorizesRetry(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "work.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	owner, other := newClient(), newClient()
	for i, c := range []*http.Client{owner, other} {
		h.send(c, "register", obj{"name": []string{"owner", "other"}[i], "password": "test-passphrase-only"}, 200)
	}
	cal := h.send(owner, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := func(role string) {
		h.manage(owner, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "other", "role": role}, 200)
	}
	span := func(start, end string) obj {
		return obj{"kind": "date", "start": "2026-12-" + start, "end": "2026-12-" + end}
	}
	weekly := obj{"frequency": "weekly", "interval": 1, "until": "2026-12-31"}
	original := obj{"title": "老系列", "span": span("01", "02"), "repeat": weekly, "exceptions": []obj{{"on": "2026-12-08", "cancel": true}, {"on": "2026-12-22", "move": span("23", "24")}}}
	h.send(owner, "commands", obj{"v": 1, "op": "event.create", "calendarId": cal, "eventId": "series", "operationId": "create", "event": original}, 200)
	split := obj{"op": "event.split", "operationId": "split", "calendarId": cal, "eventId": "series", "baseVersion": 1, "on": "2026-12-15", "followingId": "next", "event": obj{"title": "新系列", "span": span("15", "16"), "repeat": weekly}}
	grant("contributor")
	h.send(other, "workspace", split, 403)
	grant("editor")
	bad := obj{"op": "event.split", "operationId": "bad", "calendarId": cal, "eventId": "series", "baseVersion": 1, "on": "2026-12-15", "event": obj{"title": "单次", "span": span("15", "16")}}
	h.send(other, "workspace", bad, 409)
	invalid := obj{"op": "event.split", "operationId": "invalid", "calendarId": cal, "eventId": "series", "baseVersion": 1, "on": "2026-12-08", "cancel": true}
	h.send(other, "workspace", invalid, 400)
	result := h.send(other, "workspace", split, 200)
	prior := result["record"].(obj)["event"].(obj)
	next := result["following"].(obj)
	if prior["repeat"].(obj)["until"] != "2026-12-14" || prior["exceptions"].([]any)[0].(obj)["on"] != "2026-12-08" || next["id"] != "next" || next["event"].(obj)["exceptions"].([]any)[0].(obj)["on"] != "2026-12-22" {
		t.Fatal(result)
	}
	if !reflect.DeepEqual(result, h.send(other, "workspace", split, 200)) {
		t.Fatal("split replay")
	}
	grant("contributor")
	h.send(other, "workspace", split, 403)
	cancel := obj{"op": "event.split", "operationId": "end", "calendarId": cal, "eventId": "next", "baseVersion": 1, "on": "2026-12-15", "cancel": true}
	first := h.send(other, "workspace", cancel, 200)
	if first["record"].(obj)["deleted"] != true || first["following"] != nil || !reflect.DeepEqual(first, h.send(other, "workspace", cancel, 200)) {
		t.Fatal("first occurrence cancellation")
	}
}

func TestWorkspaceAssistant(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "work.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Messages []modelMessage }
		if json.NewDecoder(r.Body).Decode(&in) != nil || len(in.Messages) == 0 {
			http.Error(w, "bad", 400)
			return
		}
		last := in.Messages[len(in.Messages)-1]
		answer := obj{"role": "assistant", "content": "已查看备忘"}
		if last.Role == "user" {
			name := "memo_list"
			args := obj{}
			if last.Content == "记备忘" {
				name = "memo_save"
				args = obj{"title": "周末交接", "baseVersion": 0}
			}
			arguments, _ := json.Marshal(args)
			answer = obj{"role": "assistant", "tool_calls": []obj{{"id": "one", "type": "function", "function": obj{"name": name, "arguments": string(arguments)}}}}
		}
		json.NewEncoder(w).Encode(obj{"choices": []obj{{"message": answer}}})
	}))
	defer endpoint.Close()
	app := NewApp(db, true, false)
	app.Model = ModelConfig{BaseURL: endpoint.URL, Name: "test-chat", Key: "fixture", active: true}
	srv := httptest.NewServer(app.Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	user := newClient()
	h.send(user, "register", obj{"name": "member", "password": "test-passphrase-only"}, 200)
	cal := h.send(user, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	chat := func(op, msg string) obj {
		return h.send(user, "ai/chat", obj{"calendarIds": []any{cal}, "operationId": op, "message": msg, "zone": "Asia/Shanghai"}, 200)
	}
	write := chat("make", "记备忘")
	if write["status"] != "confirmation" || write["proposal"].(obj)["calendarId"] != cal {
		t.Fatal(write)
	}
	listed := func() int {
		return len(h.send(user, "workspace", obj{"op": "memo.list", "calendarId": cal}, 200)["items"].([]any))
	}
	if listed() != 0 {
		t.Fatal("wrote before confirmation")
	}
	confirm := func() { h.send(user, "ai/confirm", obj{"operationId": "make"}, 200) }
	confirm()
	confirm()
	if listed() != 1 {
		t.Fatal("duplicate write")
	}
	got := chat("list", "查看备忘")
	if got["op"] != "memo.list" || got["result"].(obj)["items"].([]any)[0].(obj)["title"] != "周末交接" {
		t.Fatal(got)
	}
}

func TestWorkspaceSearchCursorsSurviveVacuum(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "source.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err = db.Exec("INSERT INTO teams VALUES('team','Team'); INSERT INTO calendars VALUES('work','日历','#227788',NULL,'team')"); err != nil {
		t.Fatal(err)
	}
	for i := 1; i <= 53; i++ {
		key := fmt.Sprintf("e-%02d", i)
		record, _ := json.Marshal(obj{"id": key, "version": 1, "addedAt": i, "event": obj{"title": "模板", "url": "https://example.org/" + key}})
		if _, err = db.Exec("INSERT INTO events(calendar_id,event_id,record,source_version,live,first_day,last_day) VALUES('work',?,?,0,1,'2026-12-01','2026-12-02')", key, record); err != nil {
			t.Fatal(err)
		}
	}
	query := func(db *sql.DB, cmd workspaceCommand) map[string]any {
		t.Helper()
		cmd.CalendarID = "work"
		cmd.Op = "event.search"
		v, e := transaction(context.Background(), db, func(tx *sql.Tx) (any, error) { return workspaceRead(tx, "member", cmd) })
		if e != nil {
			t.Fatal(e)
		}
		return v.(map[string]any)
	}
	first := query(db, workspaceCommand{Text: "example.org"})
	if first["more"] != true {
		t.Fatal(first)
	}
	cursor := first["nextBefore"].(int64)
	if _, err = db.Exec("DELETE FROM events WHERE event_id='e-02'; UPDATE events SET record=CAST(json_set(CAST(record AS TEXT),'$.event.title','已改') AS BLOB) WHERE event_id='e-03'"); err != nil {
		t.Fatal(err)
	}
	find := query(db, workspaceCommand{Text: "已改"})
	if find["nextBefore"].(int64) >= cursor {
		t.Fatal("edit moved an older item past the cursor", find)
	}
	path := filepath.Join(t.TempDir(), "compacted.db")
	if _, err = db.Exec("VACUUM INTO ?", path); err != nil {
		t.Fatal(err)
	}
	restored, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer restored.Close()
	second := query(restored, workspaceCommand{Text: "example.org", Before: cursor})["items"].([]any)
	if len(second) != 2 {
		t.Fatal(second)
	}
	for i, want := range []string{"e-03", "e-01"} {
		var v struct{ ID string }
		if err = json.Unmarshal(second[i].(json.RawMessage), &v); err != nil || v.ID != want {
			t.Fatal(v, err)
		}
	}
}
