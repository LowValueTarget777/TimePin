package server

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

type availabilityFixture struct {
	apiTest
	db                         *sql.DB
	a, b                       *http.Client
	owner, peer, cal, personal string
}

func newAvailability(t *testing.T) availabilityFixture {
	db, err := Open(filepath.Join(t.TempDir(), "consent.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	srv := httptest.NewServer(NewApp(db, true, false).Handler())
	t.Cleanup(srv.Close)
	f := availabilityFixture{apiTest: apiTest{srv.URL, t}, db: db, a: newClient(), b: newClient()}
	f.owner = f.send(f.a, "register", obj{"name": "Owner", "password": "availability-local-qa"}, 200)["id"].(string)
	f.peer = f.send(f.b, "register", obj{"name": "Peer", "password": "availability-local-qa"}, 200)["id"].(string)
	f.cal = f.send(f.a, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"].(string)
	f.personal = f.send(f.b, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"].(string)
	f.grant("reader")
	return f
}

func (f availabilityFixture) grant(role string) {
	f.manage(f.a, "calendar.grant", obj{"target": f.cal, "subjectKind": "user", "subject": "Peer", "role": role}, 200)
}

func (f availabilityFixture) ws(c *http.Client, op string, data obj, status int) obj {
	f.t.Helper()
	data["op"], data["calendarId"] = op, f.cal
	switch op {
	case "availability.share", "poll.create", "poll.close", "poll.vote":
		if data["operationId"] == nil {
			data["operationId"] = id("op")
		}
	}
	return f.send(c, "workspace", data, status)
}

func TestAvailabilityPrivacyAndSlots(t *testing.T) {
	f := newAvailability(t)
	private := f.manage(f.a, "calendar.create", obj{"name": "My calendar", "color": "#33bbcc"}, 200)["id"]
	event := func(c *http.Client, cal any, data obj) {
		t.Helper()
		data["title"] = "private"
		if res := f.send(c, "commands", obj{"op": "event.create", "v": 1, "operationId": id("op"), "calendarId": cal, "eventId": id("private"), "event": data}, 200); res["code"] != "ok" {
			t.Fatal(res)
		}
	}
	event(f.b, f.personal, obj{"span": obj{"kind": "date", "start": "2026-11-16", "end": "2026-11-17"}, "shift": obj{"kind": "work", "start": "22:00", "end": "06:00", "zone": "Asia/Shanghai", "breakMinutes": 30}})
	event(f.b, f.personal, obj{"span": obj{"kind": "date", "start": "2026-11-17", "end": "2026-11-18"}, "shift": obj{"kind": "rest"}})
	event(f.a, private, obj{"span": obj{"kind": "timed", "zone": "Asia/Shanghai", "start": "2026-11-17T09:10:00+08:00", "end": "2026-11-17T10:00:00+08:00"}})
	event(f.a, private, obj{"span": obj{"kind": "date", "start": "2026-11-18", "end": "2026-11-19"}})
	q := obj{"memberIds": []string{f.owner, f.peer}, "date": "2026-11-17", "timeZone": "Asia/Shanghai"}
	f.ws(f.a, "availability.query", q, 403)
	f.ws(f.a, "availability.share", obj{"calendarIds": []string{f.personal}, "baseVersion": 0}, 403)
	f.ws(f.a, "availability.share", obj{"calendarIds": []any{private}, "baseVersion": 0}, 200)
	set := obj{"calendarIds": []string{f.personal}, "baseVersion": 0}
	for range 2 {
		if r := f.ws(f.b, "availability.share", set, 200); r["version"] != 1.0 {
			t.Fatal(r)
		}
	}
	set["operationId"] = id("stale")
	f.ws(f.b, "availability.share", set, 409)
	m := f.ws(f.a, "collab.members", obj{}, 200)
	if !reflect.DeepEqual(m["calendarIds"], []any{private}) || len(m["items"].([]any)) != 2 {
		t.Fatal(m)
	}
	for _, item := range m["items"].([]any) {
		if len(item.(obj)) != 3 || item.(obj)["sharing"] != true {
			t.Fatal(item)
		}
	}
	check := func(want ...any) {
		t.Helper()
		got := f.ws(f.a, "availability.query", q, 200)
		if !reflect.DeepEqual(got, obj{"slots": append([]any{}, want...)}) {
			t.Fatalf("got %v want %v", got, want)
		}
	}
	check(obj{"start": "06:00", "end": "09:00"}, obj{"start": "10:00", "end": "24:00"})
	q["timeZone"] = "UTC"
	check(obj{"start": "00:00", "end": "01:00"}, obj{"start": "02:00", "end": "24:00"})
	q["timeZone"] = "no/such_zone"
	f.ws(f.a, "availability.query", q, 400)
	q["timeZone"], q["date"] = "Asia/Shanghai", "2026-11-18"
	check()
	f.ws(f.b, "availability.share", obj{"calendarIds": []string{}, "baseVersion": 1}, 200)
	f.ws(f.a, "availability.query", q, 403)
}

func TestAvailabilityRevokeAndRejoin(t *testing.T) {
	f := newAvailability(t)
	team := f.manage(f.a, "group.create", obj{"name": "Support"}, 200)["id"]
	member := func(role string) {
		f.manage(f.a, "group.member", obj{"target": team, "subject": "Peer", "role": role}, 200)
	}
	member("member")
	f.manage(f.a, "calendar.grant", obj{"target": f.cal, "subjectKind": "group", "subject": team, "role": "reader"}, 200)
	share := func(version int, sources ...string) {
		f.ws(f.b, "availability.share", obj{"calendarIds": sources, "baseVersion": version}, 200)
	}
	check := func(version int, count int) {
		t.Helper()
		got := f.ws(f.b, "collab.members", obj{}, 200)
		if got["version"] != float64(version) || len(got["calendarIds"].([]any)) != count {
			t.Fatal(got)
		}
	}
	share(0, f.personal)
	f.grant("remove")
	member("admin")
	member("member")
	check(1, 1)
	member("remove")
	f.ws(f.a, "availability.query", obj{"memberIds": []string{f.peer}, "date": "2026-11-17", "timeZone": "UTC"}, 403)
	member("member")
	check(2, 0)
	member("remove")
	f.grant("reader")
	share(2, f.personal)
	f.grant("remove")
	f.grant("reader")
	check(4, 0)
	src := f.manage(f.a, "calendar.create", obj{"name": "Other", "color": "#336699"}, 200)["id"].(string)
	grantSource := func(role string) {
		f.manage(f.a, "calendar.grant", obj{"target": src, "subjectKind": "user", "subject": "Peer", "role": role}, 200)
	}
	grantSource("reader")
	share(4, src, f.personal)
	grantSource("remove")
	grantSource("reader")
	check(6, 1)
	if _, err := f.db.Exec("INSERT INTO disabled_users VALUES(?)", f.peer); err != nil {
		t.Fatal(err)
	}
	if _, err := f.db.Exec("DELETE FROM disabled_users WHERE user_id=?", f.peer); err != nil {
		t.Fatal(err)
	}
	check(7, 0)
}

func TestCalendarPoll(t *testing.T) {
	f := newAvailability(t)
	dates := []string{"2026-12-01", "2026-12-02"}
	f.ws(f.b, "poll.create", obj{"title": "Invalid", "dates": []string{dates[0], dates[0]}}, 400)
	create := obj{"title": "Weekend", "dates": dates}
	poll := f.ws(f.b, "poll.create", create, 200)["id"]
	if f.ws(f.b, "poll.create", create, 200)["id"] != poll {
		t.Fatal("creation repeated")
	}
	vote := func(days []string, status int) { f.ws(f.a, "poll.vote", obj{"id": poll, "dates": days}, status) }
	vote([]string{"2026-12-08"}, 400)
	vote(dates, 200)
	current := func() obj { return f.ws(f.b, "poll.list", obj{}, 200)["items"].([]any)[0].(obj) }
	if cur := current(); !reflect.DeepEqual(cur["votes"], []any{obj{"userId": f.owner, "dates": []any{dates[0], dates[1]}}}) {
		t.Fatal(cur)
	}
	vote([]string{}, 200)
	if len(current()["votes"].([]any)) != 0 {
		t.Fatal("withdrawal failed")
	}
	vote(dates[1:], 200)
	f.ws(f.a, "poll.close", obj{"id": poll, "baseVersion": 1}, 403)
	f.ws(f.b, "poll.close", obj{"id": poll, "baseVersion": 2}, 409)
	closePoll := obj{"id": poll, "baseVersion": 1}
	for range 2 {
		f.ws(f.b, "poll.close", closePoll, 200)
	}
	vote(dates, 409)
	if cur := current(); cur["closed"] != true || cur["version"] != 2.0 || cur["creatorId"] != f.peer {
		t.Fatal(cur)
	}
	for range 20 {
		f.ws(f.a, "poll.create", obj{"title": "Travel", "dates": dates}, 200)
	}
	p := f.ws(f.a, "poll.list", obj{}, 200)
	if p["more"] != true || len(p["items"].([]any)) != 20 {
		t.Fatal(p)
	}
	p = f.ws(f.a, "poll.list", obj{"before": p["nextBefore"]}, 200)
	if p["more"] != false || len(p["items"].([]any)) != 1 || p["items"].([]any)[0].(obj)["id"] != poll {
		t.Fatal(p)
	}
	f.manage(f.a, "calendar.delete", obj{"target": f.cal}, 200)
	var n int
	if err := f.db.QueryRow("SELECT (SELECT count(*) FROM calendar_polls)+(SELECT count(*) FROM calendar_votes)").Scan(&n); err != nil || n != 0 {
		t.Fatalf("delete left %d rows: %v", n, err)
	}
}

func TestWallIntervals(t *testing.T) {
	loc, err := time.LoadLocation("America/New_York")
	if err != nil {
		t.Fatal(err)
	}
	intervals, free := wallIntervals(time.Date(2026, 3, 8, 0, 0, 0, 0, time.UTC), loc)
	if len(intervals) != 46 || free[4] || free[5] {
		t.Fatal("DST gap")
	}
	intervals, _ = wallIntervals(time.Date(2026, 11, 1, 0, 0, 0, 0, time.UTC), loc)
	if len(intervals) != 50 {
		t.Fatal("DST fold")
	}
}
