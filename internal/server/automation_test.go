package server

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestAutomationDelivery(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	app := NewApp(db, true, false)
	received := make(chan delivery, 4)
	bot := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var d delivery
		if json.NewDecoder(r.Body).Decode(&d) != nil || r.Header.Get("X-TimePin-Delivery") != d.ID || r.Header.Get("X-TimePin-Signature") == "" {
			t.Error("unsigned request")
		}
		received <- d
		if len(received) == 1 {
			w.WriteHeader(503)
		}
	}))
	defer bot.Close()
	srv := httptest.NewServer(app.Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	a, b := newClient(), newClient()
	register := func(c *http.Client, name string) string {
		return h.send(c, "register", obj{"name": name, "password": "test-notify-only"}, 200)["id"].(string)
	}
	register(a, "Owner")
	uid := register(b, "Peer")
	app.hooks = []hookTarget{{ID: "bot", Name: "模拟接收", URL: bot.URL, Secret: secret(), Members: []string{uid}}}
	cal := h.send(a, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := obj{"target": cal, "subjectKind": "user", "subject": "Peer", "role": "reader"}
	h.manage(a, "calendar.grant", grant, 200)
	rule := obj{"op": "automation.save", "calendarId": cal, "id": "rule", "baseVersion": 0, "operationId": "begin", "name": "改班", "enabled": true, "trigger": "change", "time": "18:00", "timeZone": "Asia/Shanghai", "participantOnly": true, "keyword": "班", "destination": "bot"}
	h.send(a, "workspace", rule, 403)
	for range 2 {
		h.send(b, "workspace", rule, 200)
	}
	row := func(title string, attendee bool) obj {
		e := obj{"span": obj{"kind": "date", "start": "2026-11-03", "end": "2026-11-04"}, "title": title, "notes": "PRIVATE"}
		if attendee {
			e["participants"] = []string{uid}
		}
		return obj{"event": e}
	}
	batch := obj{"v": 1, "calendarId": cal, "op": "import.commit", "operationId": "one", "batch": obj{"source": "rota", "rows": []obj{row("早班", true), row("休息", true), row("夜班", true), row("其他班次", false)}}}
	for range 2 {
		if res := h.send(a, "commands", batch, 200); res["code"] != "ok" {
			t.Fatal(res)
		}
	}
	history := obj{"op": "automation.log", "calendarId": cal}
	if len(h.send(a, "workspace", history, 200)["items"].([]any)) != 0 {
		t.Fatal("cross-account log")
	}
	now := time.Now()
	dispatch := func() {
		if err := app.processAutomation(context.Background(), now); err != nil {
			t.Fatal(err)
		}
	}
	dispatch()
	dispatch()
	if len(received) != 1 {
		t.Fatalf("expected one batch, got %d", len(received))
	}
	now = now.Add(16 * time.Second)
	dispatch()
	if len(received) != 2 {
		t.Fatal("retry missing")
	}
	first, second := <-received, <-received
	if first != second || first.Count != 2 || first.ID == "" || !strings.Contains(first.Summary, "夜班") || strings.Contains(first.Summary, "其他") || strings.Contains(first.Summary, "PRIVATE") {
		t.Fatal(first, second)
	}
	rows := h.send(b, "workspace", history, 200)["items"].([]any)
	if len(rows) != 1 || rows[0].(obj)["attempts"] != 2.0 || rows[0].(obj)["status"] != "sent" {
		t.Fatal(rows)
	}
	batch["operationId"] = "two"
	h.send(a, "commands", batch, 200)
	if _, err := db.Exec("DELETE FROM grants WHERE calendar_id=?", cal); err != nil {
		t.Fatal(err)
	}
	h.send(b, "workspace", history, 403)
	grant["operationId"] = "again"
	h.manage(a, "calendar.grant", grant, 200)
	dispatch()
	if len(received) > 0 || len(h.send(b, "workspace", history, 200)["items"].([]any)) > 0 {
		t.Fatal("revoked subscription returned")
	}
}

func TestScheduledRules(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	app := NewApp(db, true, false)
	srv := httptest.NewServer(app.Handler())
	defer srv.Close()
	h, c := apiTest{srv.URL, t}, newClient()
	h.send(c, "register", obj{"name": "Owner", "password": "automation-qa-test"}, 200)
	cal := h.send(c, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	for _, kind := range []string{"weekly", "streak", "rest", "tomorrow"} {
		args := obj{"op": "automation.save", "calendarId": cal, "id": kind, "baseVersion": 0, "operationId": kind, "name": kind, "enabled": true, "trigger": kind, "time": "20:00", "timeZone": "Asia/Shanghai", "participantOnly": false, "keyword": "", "destination": "inbox"}
		h.send(c, "workspace", args, 200)
	}
	put := func(id, start, end string, shift obj, until string) {
		e := obj{"title": id, "span": obj{"kind": "date", "start": start, "end": end}, "shift": shift}
		if until != "" {
			e["repeat"] = obj{"frequency": "daily", "interval": 1, "until": until}
		}
		res := h.send(c, "commands", obj{"v": 1, "op": "event.create", "calendarId": cal, "eventId": id, "operationId": id, "event": e}, 200)
		if res["code"] != "ok" {
			t.Fatal(res)
		}
	}
	put("work", "2026-11-03", "2026-11-04", obj{"kind": "work", "start": "08:00", "end": "17:00", "zone": "Asia/Shanghai", "breakMinutes": 60}, "2026-11-08")
	put("rest", "2026-11-09", "2026-11-10", obj{"kind": "rest"}, "")
	at := time.Date(2026, 11, 8, 12, 0, 0, 0, time.UTC)
	if _, err = db.Exec("UPDATE automation_rules SET next_at=?", at.Unix()); err != nil {
		t.Fatal(err)
	}
	for range 10 {
		if err = app.processAutomation(context.Background(), at); err != nil {
			t.Fatal(err)
		}
	}
	rows := h.send(c, "workspace", obj{"op": "automation.log", "calendarId": cal}, 200)["items"].([]any)
	if len(rows) != 4 {
		t.Fatal(rows)
	}
	for _, r := range rows {
		item := r.(obj)
		if item["status"] != "sent" || item["ruleId"] == "weekly" && !strings.Contains(item["summary"].(string), "48 小时") {
			t.Fatal(item)
		}
	}
	var next int64
	if err = db.QueryRow("SELECT next_at FROM automation_rules WHERE id='weekly'").Scan(&next); err != nil || next != at.AddDate(0, 0, 7).Unix() {
		t.Fatal(next, err)
	}
}
