package server

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"timepin/calendar"
)

func TestShiftDuration(t *testing.T) {
	s := calendar.Shift{Kind: "work", Start: "22:00", End: "06:00", Zone: "America/New_York", BreakMinutes: 30}
	for day, want := range map[string]int{"2026-03-07": 390, "2026-10-31": 510, "2026-03-10": 450} {
		if got, e := s.Minutes(day); e != nil || got != want {
			t.Fatal(day, got, e)
		}
	}
	s.Start, s.End = "02:30", "05:00"
	if got, e := s.Minutes("2026-03-08"); e != nil || got != 60 {
		t.Fatal(got, e)
	}
}

func TestShiftPlanning(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec("DROP TABLE shift_templates; DROP TABLE bin_shift_templates; PRAGMA user_version=14"); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	a, b := newClient(), newClient()
	for name, c := range map[string]*http.Client{"Owner": a, "Peer": b} {
		h.send(c, "register", obj{"name": name, "password": "local-shift-test"}, 200)
	}
	cal := h.send(a, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := func(role string) {
		h.manage(a, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "Peer", "role": role}, 200)
	}
	grant("editor")
	spec := obj{"kind": "work", "zone": "Asia/Shanghai", "start": "21:00", "end": "06:00", "breakMinutes": 0}
	save := obj{"op": "shift.save", "name": "夜班", "color": "#0000FF", "calendarId": cal, "shift": spec, "reminderMinutes": []int{30}, "id": "n", "baseVersion": 0, "operationId": "create"}
	for range 2 {
		if r := h.send(b, "workspace", save, 200); r["version"] != 1.0 || r["shift"].(obj)["breakMinutes"] != 0.0 {
			t.Fatal(r)
		}
	}
	grant("contributor")
	h.send(b, "workspace", save, 403)
	save["operationId"] = "dup"
	h.send(a, "workspace", save, 409)
	write := func(id, start, end string, shift obj) {
		out := h.send(a, "commands", obj{"v": 1, "op": "event.create", "operationId": id, "eventId": id, "calendarId": cal, "event": obj{"title": id, "span": obj{"kind": "date", "start": start, "end": end}, "shift": shift}}, 200)
		if out["code"] != "ok" {
			t.Fatal(out)
		}
	}
	write("night", "2026-11-17", "2026-11-18", spec)
	write("rest", "2026-11-17", "2026-11-18", obj{"kind": "rest"})
	write("rest2", "2026-11-19", "2026-11-20", obj{"kind": "rest"})
	stats := obj{"op": "shift.stats", "calendarId": cal, "start": "2026-11-01", "end": "2026-12-01", "from": "2026-11-16", "holidayDates": []string{"2026-11-17"}}
	result := h.send(b, "workspace", stats, 200)
	for k, v := range map[string]int{"workMinutes": 540, "workDays": 1, "restDays": 1, "nightShifts": 1, "holidayMinutes": 540, "overtimeMinutes": 60, "daysUntilRest": 3} {
		if result[k] != float64(v) {
			t.Fatal(result)
		}
	}
	stats["from"] = "2026-12-01"
	h.send(b, "workspace", stats, 400)
	h.manage(a, "calendar.delete", obj{"target": cal}, 200)
	bin := h.send(a, "manage", obj{"op": "calendar.trash"}, 200)["items"].([]any)[0].(obj)
	h.manage(a, "calendar.restore", obj{"target": cal, "revision": bin["revision"]}, 200)
	list := obj{"op": "shift.list", "calendarId": cal}
	if len(h.send(a, "workspace", list, 200)["items"].([]any)) != 1 {
		t.Fatal("template lost")
	}
	h.send(b, "workspace", list, 403)
	h.send(a, "workspace", obj{"op": "shift.delete", "calendarId": cal, "operationId": "remove", "id": "n", "baseVersion": 1}, 200)
	h.send(a, "workspace", save, 409)
}
