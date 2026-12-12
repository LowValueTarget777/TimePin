package server

import (
	"net/http/httptest"
	"path/filepath"
	"testing"
)

func TestSearchSubstrings(t *testing.T) {
	db, e := Open(filepath.Join(t.TempDir(), "search.db"))
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	client := newClient()
	h.send(client, "register", obj{"name": "Tester", "password": "qa-search-fixture"}, 200)
	book := h.send(client, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	other := h.manage(client, "calendar.create", obj{"name": "Other", "color": "#334455"}, 200)["id"]
	event := obj{"title": "周五开会", "location": "新办公楼", "notes": "FOO \"AND\" 已确认🚲🚲🚲", "url": "https://example.org/meet", "span": obj{"kind": "date", "start": "2026-12-12", "end": "2026-12-13"}}
	for _, b := range []any{book, other} {
		if r := h.send(client, "commands", obj{"v": 1, "op": "event.create", "operationId": "test", "calendarId": b, "eventId": "one", "event": event}, 200); r["code"] != "ok" {
			t.Fatal(r)
		}
	}
	check := func(query string, want int) {
		t.Helper()
		r := h.send(client, "workspace", obj{"op": "event.search", "calendarId": book, "text": query}, 200)
		if len(r["items"].([]any)) != want {
			t.Errorf("query %q, want %d: %v", query, want, r)
		}
	}
	for _, q := range []string{"开", "周五", "五开会", "办公楼", "foo", "\"AND\"", "已确认", "🚲🚲🚲", "EXAMPLE.ORG"} {
		check(q, 1)
	}
	check("未命中", 0)
	check("开会新办", 0)
	event["title"] = "更新后的日程"
	h.send(client, "commands", obj{"v": 1, "op": "event.replace", "operationId": "edit", "calendarId": book, "eventId": "one", "event": event, "baseVersion": 1}, 200)
	check("五开会", 0)
	check("更新后", 1)
	h.send(client, "commands", obj{"v": 1, "op": "event.delete", "operationId": "del", "calendarId": book, "eventId": "one", "baseVersion": 2}, 200)
	check("更新后", 0)
}
