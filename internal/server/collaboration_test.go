package server

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
)

func TestConfirmSwap(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	a, b, guest := newClient(), newClient(), newClient()
	register := func(c *http.Client, name string) string {
		return h.send(c, "register", obj{"name": name, "password": "swap-local-qa"}, 200)["id"].(string)
	}
	x, y := register(a, "Owner"), register(b, "Peer")
	register(guest, "Observer")
	cal := h.send(a, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := func(name, role string) {
		h.manage(a, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": name, "role": role}, 200)
	}
	grant("Peer", "contributor")
	grant("Observer", "editor")
	ws := func(c *http.Client, op string, data obj, status int) obj {
		data["op"], data["calendarId"] = op, cal
		return h.send(c, "workspace", data, status)
	}
	put := func(c *http.Client, key, user, start, end string) {
		e := obj{"title": key, "participants": []string{user}, "span": obj{"kind": "date", "start": start, "end": end}, "shift": obj{"kind": "work", "start": "09:00", "end": "18:00", "zone": "Asia/Shanghai", "breakMinutes": 60}}
		if res := h.send(c, "commands", obj{"op": "event.create", "calendarId": cal, "eventId": key, "event": e, "v": 1, "operationId": id("op")}, 200); res["code"] != "ok" {
			t.Fatal(res)
		}
	}
	put(a, "left", x, "2026-11-03", "2026-11-04")
	put(b, "right", y, "2026-11-04", "2026-11-05")
	request := func() any {
		return ws(a, "swap.request", obj{"eventId": "left", "otherEventId": "right", "participantId": y, "baseVersion": 1, "otherVersion": 1, "operationId": id("ask")}, 200)["id"]
	}
	swap := request()
	accept := obj{"id": swap, "decision": "accept", "operationId": id("accept")}
	ws(a, "swap.respond", accept, 403)
	ws(guest, "swap.respond", accept, 404)
	if len(ws(guest, "swap.list", obj{}, 200)["items"].([]any)) > 0 {
		t.Fatal("unrelated swap")
	}
	grant("Peer", "reader")
	ws(b, "swap.respond", accept, 403)
	grant("Peer", "contributor")
	// Abort exactly between the two record updates to verify full rollback.
	if _, err = db.Exec("CREATE TEMP TRIGGER fail_second BEFORE UPDATE OF record ON events WHEN OLD.event_id='right' BEGIN SELECT RAISE(ABORT,'rollback'); END"); err != nil {
		t.Fatal(err)
	}
	ws(b, "swap.respond", accept, 500)
	get := func(key string) obj {
		return h.send(a, "commands", obj{"v": 1, "op": "event.get", "calendarId": cal, "eventId": key}, 200)["record"].(obj)
	}
	if get("left")["version"] != 1.0 {
		t.Fatal("first shift leaked")
	}
	if _, err = db.Exec("DROP TRIGGER fail_second"); err != nil {
		t.Fatal(err)
	}
	ack := obj{"eventId": "left", "baseVersion": 1, "operationId": id("read")}
	ws(b, "event.ack", ack, 200)
	for range 2 {
		ws(b, "swap.respond", accept, 200)
	}
	for key, want := range map[string]string{"left": y, "right": x} {
		rec := get(key)
		if rec["version"] != 2.0 || rec["event"].(obj)["participants"].([]any)[0] != want {
			t.Fatal(rec)
		}
	}
	ack["operationId"] = id("reread")
	ws(b, "event.ack", ack, 409)
	for _, m := range ws(a, "event.readers", obj{"eventId": "left"}, 200)["items"].([]any) {
		if m.(obj)["read"] == true {
			t.Fatal("old receipt applied to new version")
		}
	}
	// With both current participants authorized on their own shifts, a late edit cancels acceptance.
	grant("Peer", "editor")
	stale := ws(a, "swap.request", obj{"eventId": "right", "otherEventId": "left", "participantId": y, "baseVersion": 2, "otherVersion": 2, "operationId": id("ask")}, 200)
	ws(b, "event.attend", obj{"eventId": "right", "baseVersion": 2, "joined": true, "operationId": id("attend")}, 200)
	ws(b, "swap.respond", obj{"id": stale["id"], "decision": "accept", "operationId": id("accept")}, 409)
	ws(a, "swap.respond", obj{"id": stale["id"], "decision": "cancel", "operationId": id("cancel")}, 200)
}
