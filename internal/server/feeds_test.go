package server

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestFeedSubscriptions(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	app := NewApp(db, true, false)
	srv := httptest.NewServer(app.Handler())
	defer srv.Close()
	h := apiTest{srv.URL, t}
	a, b := newClient(), newClient()
	for name, c := range map[string]*http.Client{"Writer": a, "Member": b} {
		h.send(c, "register", obj{"name": name, "password": "only-for-test"}, 200)
	}
	cal := h.send(a, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	grant := obj{"target": cal, "subjectKind": "user", "subject": "Member", "role": "editor"}
	h.manage(a, "calendar.grant", grant, 200)
	sub := obj{"op": "subscription.add", "operationId": "feed-1", "calendarId": cal, "url": "https://public.invalid/feed.ics?private=123", "timeZone": "Asia/Shanghai", "name": "班表"}
	for _, raw := range []string{"https://127.0.0.1/", "https://[::1]/", "https://[::ffff:10.1.1.1]/", "http://host.invalid/", "https://user:pwd@host.invalid", "https://192.168.0.1/"} {
		if _, e := feedURL(raw); e == nil {
			t.Fatal(raw)
		}
	}
	for range 2 {
		h.send(b, "workspace", sub, 200)
	}
	list := func(c *http.Client) []any {
		return h.send(c, "workspace", obj{"op": "subscription.list", "calendarId": cal}, 200)["items"].([]any)
	}
	if len(list(a)) != 0 || len(list(b)) != 1 {
		t.Fatal("scope")
	}
	now := time.Now().Add(time.Minute)
	calls := 0
	title := "原班"
	get := func(_ context.Context, _ string) ([]byte, error) {
		calls++
		if calls == 1 {
			return nil, errors.New("offline")
		}
		return []byte("BEGIN:VCALENDAR\nVERSION:2.0\nBEGIN:VEVENT\nUID:one\nDTSTART;VALUE=DATE:20270101\nSUMMARY:" + title + "\nEND:VEVENT\nEND:VCALENDAR"), nil
	}
	dataDemo := "BEGIN:VCALENDAR\nVERSION:2.0\nBEGIN:VEVENT\nUID:one\nDTSTART;VALUE=DATE:20270101\nSUMMARY:hello\nEND:VEVENT\nEND:VCALENDAR"
	if _, e := parseCalendarFile(dataDemo, "Asia/Shanghai", "ics", cal.(string)); e != nil {
		t.Fatal(e)
	}
	tick := func() {
		t.Helper()
		if err := app.processFeed(context.Background(), now, get); err != nil {
			t.Fatal(err)
		}
	}
	tick()
	tick()
	if calls != 1 || list(b)[0].(obj)["error"] == "" {
		t.Fatal("retry", calls, list(b))
	}
	now = now.Add(10 * time.Minute)
	tick()
	export := func() string {
		return h.send(a, "workspace", obj{"op": "ics.export", "calendarId": cal}, 200)["content"].(string)
	}
	if !strings.Contains(export(), "原班") {
		t.Fatal(export(), list(b))
	}
	now = now.Add(7 * time.Hour)
	tick()
	var n int
	var event string
	if err = db.QueryRow("SELECT count(*) FROM import_batches WHERE calendar_id=?", cal).Scan(&n); err != nil || n != 1 {
		t.Fatal(n, err)
	}
	if err = db.QueryRow("SELECT event_id FROM events WHERE calendar_id=?", cal).Scan(&event); err != nil {
		t.Fatal(err)
	}
	h.send(a, "commands", obj{"op": "event.replace", "v": 1, "calendarId": cal, "eventId": event, "operationId": "manual", "baseVersion": 1, "event": obj{"span": obj{"kind": "date", "start": "2027-01-01", "end": "2027-01-02"}, "title": "手改"}}, 200)
	title = "新班"
	now = now.Add(7 * time.Hour)
	tick()
	if !strings.Contains(export(), "手改") || !strings.Contains(list(b)[0].(obj)["error"].(string), "手改") {
		t.Fatal(export(), list(b))
	}
	now = now.Add(7 * time.Hour)
	if err = app.processFeed(context.Background(), now, func(ctx context.Context, url string) ([]byte, error) {
		delete(grant, "operationId")
		grant["role"] = "reader"
		h.manage(a, "calendar.grant", grant, 200)
		data, e := get(ctx, url)
		return []byte(strings.Replace(string(data), "UID:one", "UID:two", 1)), e
	}); err != nil {
		t.Fatal(err)
	}
	delete(grant, "operationId")
	grant["role"] = "editor"
	h.manage(a, "calendar.grant", grant, 200)
	if len(list(b)) != 0 || strings.Contains(export(), "新班") {
		t.Fatal("revocation", export(), list(b))
	}
}
