package server

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
)

func TestRecoveryRoundTrip(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	owner, peer := newClient(), newClient()
	for name, c := range map[string]*http.Client{"Owner": owner, "Peer": peer} {
		h.send(c, "register", obj{"name": name, "password": "test-recovery-local"}, 200)
	}
	cal := h.send(owner, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := func(role string) {
		h.manage(owner, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "Peer", "role": role}, 200)
	}
	grant("contributor")
	event := func(op, title string, version int) {
		v := obj{"v": 1, "op": op, "operationId": id("op"), "calendarId": cal, "eventId": "shift"}
		if title != "" {
			v["event"] = obj{"title": title, "notes": "keep details", "span": obj{"kind": "date", "start": "2026-11-08", "end": "2026-11-09"}}
		}
		if version > 0 {
			v["baseVersion"] = version
		}
		if got := h.send(owner, "commands", v, 200); got["code"] != "ok" {
			t.Fatal(got)
		}
	}
	event("event.create", "早班", 0)
	event("event.replace", "中班", 1)
	history := obj{"op": "event.history", "calendarId": cal, "eventId": "shift"}
	trash := obj{"op": "event.trash", "calendarId": cal}
	h.send(peer, "workspace", history, 403)
	first := h.send(owner, "workspace", history, 200)["items"].([]any)[0].(obj)
	event("event.delete", "", 2)
	if rows := h.send(peer, "workspace", trash, 200)["items"].([]any); len(rows) != 0 {
		t.Fatal(rows)
	}
	deleted := h.send(owner, "workspace", trash, 200)["items"].([]any)[0].(obj)
	resume := obj{"op": "event.restore", "calendarId": cal, "eventId": "shift", "baseVersion": 2, "operationId": "recover", "revision": first["seq"]}
	h.send(peer, "workspace", resume, 403)
	h.send(owner, "workspace", resume, 409)
	resume["baseVersion"] = deleted["baseVersion"]
	grant("editor")
	for range 2 {
		r := h.send(peer, "workspace", resume, 200)["record"].(obj)
		if r["version"] != 4.0 || r["event"].(obj)["title"] != "早班" || r["deleted"] != false {
			t.Fatal(r)
		}
	}
	grant("reader")
	h.send(peer, "workspace", resume, 403)
	if len(h.send(owner, "workspace", trash, 200)["items"].([]any)) > 0 {
		t.Fatal("stale tombstone")
	}
	event("event.delete", "", 4)
	if rows := h.send(owner, "workspace", trash, 200)["items"].([]any); len(rows) != 1 {
		t.Fatal(rows)
	}
	resume["baseVersion"], resume["operationId"] = 5, "again"
	h.send(owner, "workspace", resume, 200)
	h.send(owner, "workspace", obj{"op": "thread.post", "calendarId": cal, "eventId": "shift", "text": "note", "operationId": "post"}, 200)
	h.manage(owner, "calendar.share", obj{"target": cal, "enabled": true}, 200)
	pull := obj{"calendarId": cal, "limit": 10}
	pull["cursor"] = h.send(owner, "sync/pull", pull, 200)["cursor"]
	h.manage(owner, "calendar.delete", obj{"target": cal}, 200)
	bin := obj{"op": "calendar.trash"}
	if len(h.send(peer, "manage", bin, 200)["items"].([]any)) != 0 {
		t.Fatal("foreign bin")
	}
	book := h.send(owner, "manage", bin, 200)["items"].([]any)[0].(obj)
	undo := obj{"target": cal, "revision": book["revision"], "operationId": "recover-book"}
	h.manage(peer, "calendar.restore", undo, 404)
	for range 2 {
		h.manage(owner, "calendar.restore", undo, 200)
	}
	h.send(peer, "workspace", history, 403)
	if items := h.send(owner, "workspace", obj{"op": "thread.list", "calendarId": cal, "eventId": "shift"}, 200)["items"].([]any); len(items) != 1 {
		t.Fatal(items)
	}
	if n := len(h.send(owner, "sync/pull", pull, 200)["changes"].([]any)); n != 0 {
		t.Fatal("cursor changed", n)
	}
	event("event.replace", "新班", 6)
	if n := len(h.send(owner, "sync/pull", pull, 200)["changes"].([]any)); n != 1 {
		t.Fatal("update lost", n)
	}
	var n int
	if err = db.QueryRow("SELECT count(*) FROM shares WHERE calendar_id=?", cal).Scan(&n); err != nil || n != 0 {
		t.Fatal(n, err)
	}
	if _, err = db.Exec("UPDATE event_versions SET at=0"); err != nil {
		t.Fatal(err)
	}
	resume["baseVersion"], resume["operationId"] = 7, "old"
	h.send(owner, "workspace", resume, 404)
	h.manage(owner, "calendar.delete", obj{"target": cal}, 200)
	undo["operationId"] = "stale"
	h.manage(owner, "calendar.restore", undo, 409)
	if _, err = db.Exec("UPDATE calendar_bin SET deleted_at=0"); err != nil {
		t.Fatal(err)
	}
	h.manage(owner, "calendar.restore", undo, 404)
	if len(h.send(owner, "manage", bin, 200)["items"].([]any)) != 0 {
		t.Fatal("expired")
	}
}
