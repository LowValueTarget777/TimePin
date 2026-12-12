package server

import (
	"encoding/xml"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

type davFixture struct {
	apiTest
	owner                         *http.Client
	cal, key, tokenID, collection string
}

func newDAV(t *testing.T) davFixture {
	t.Helper()
	db, err := Open(filepath.Join(t.TempDir(), "dav.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	app := NewApp(db, true, false)
	srv := httptest.NewServer(app.Handler())
	t.Cleanup(srv.Close)
	f := davFixture{apiTest: apiTest{srv.URL, t}, owner: newClient(), key: strings.Repeat("a", 64)}
	f.send(f.owner, "register", obj{"name": "Owner", "password": "qa-dav-local"}, 200)
	f.cal = f.send(f.owner, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"].(string)
	f.collection = davHome + f.cal + "/"
	f.tokenID = f.manage(f.owner, "token.create", obj{"name": "DAV", "target": f.cal, "token": f.key, "role": "editor"}, 200)["id"].(string)
	return f
}

func (f davFixture) request(op, path, body, condition string, expected int) (string, string) {
	f.t.Helper()
	req, err := http.NewRequest(op, f.url+path, strings.NewReader(body))
	if err != nil {
		f.t.Fatal(err)
	}
	if f.key != "" {
		if strings.HasPrefix(f.key, "Bearer ") {
			req.Header.Set("Authorization", f.key)
		} else {
			req.SetBasicAuth("timepin", f.key)
		}
	}
	if op == "PUT" {
		req.Header.Set("Content-Type", "text/calendar; charset=UTF-8")
	}
	if op == "PROPFIND" || op == "REPORT" {
		req.Header.Set("Content-Type", "application/xml")
	}
	if condition != "" {
		k, v, _ := strings.Cut(condition, ":")
		req.Header.Set(k, v)
	}
	res, err := f.owner.Do(req)
	if err != nil {
		f.t.Fatal(err)
	}
	defer res.Body.Close()
	data, err := io.ReadAll(res.Body)
	if err != nil || res.StatusCode != expected {
		f.t.Fatalf("%s %s got %d expected %d: %s %v", op, path, res.StatusCode, expected, data, err)
	}
	if expected == 207 {
		var doc struct {
			XMLName xml.Name `xml:"DAV: multistatus"`
		}
		if err := xml.Unmarshal(data, &doc); err != nil {
			f.t.Fatal(err)
		}
	}
	if expected == 401 && !strings.HasPrefix(res.Header.Get("WWW-Authenticate"), "Basic ") {
		f.t.Fatal("missing challenge")
	}
	if op == "OPTIONS" && !strings.Contains(res.Header.Get("DAV"), "calendar-access") {
		f.t.Fatal("missing capabilities")
	}
	return string(data), res.Header.Get("ETag")
}

const davSample = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//TimePin Tests//EN\r\nBEGIN:VEVENT\r\n" +
	"UID:series-one@example.invalid\r\nDTSTAMP:20261201T000000Z\r\nSUMMARY:Meet & Go\r\n" +
	"DTSTART;TZID=Asia/Shanghai:20261203T220000\r\nDTEND;TZID=Asia/Shanghai:20261204T060000\r\n" +
	"RRULE:FREQ=WEEKLY;COUNT=3\r\nEXDATE;TZID=Asia/Shanghai:20261210T220000\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"

func TestCalDAVRoundTrip(t *testing.T) {
	f := newDAV(t)
	f.request("OPTIONS", davRoot, "", "", 204)
	for _, step := range []struct{ path, body, depth, expect string }{
		{"/.well-known/caldav", "<d:current-user-principal/>", "0", davPrincipal},
		{davPrincipal, "<c:calendar-home-set/>", "0", davHome},
		{davHome, "<d:displayname/><d:resourcetype/><d:current-user-privilege-set/>", "1", f.collection},
		{f.collection, "<c:supported-calendar-component-set/><d:supported-report-set/>", "0", "calendar-multiget"},
	} {
		data, _ := f.request("PROPFIND", step.path, `<d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop>`+step.body+`</d:prop></d:propfind>`, "Depth:"+step.depth, 207)
		if !strings.Contains(data, step.expect) {
			t.Fatal(data)
		}
	}
	href := f.collection + "one@client.ics"
	f.request("PUT", href, davSample, "", 428)
	f.request("PUT", href, davSample, "If-None-Match:*", 201)
	f.request("PUT", href, davSample, "If-None-Match:*", 412)
	f.request("PUT", f.collection+"new.ics", davSample, "If-None-Match:*", 409)
	got, tag := f.request("GET", href, "", "", 200)
	if tag == "" || !strings.Contains(got, "UID:series-one@example.invalid") || !strings.Contains(got, "EXDATE") || !strings.Contains(got, "Asia/Shanghai") {
		t.Fatal(got, tag)
	}
	f.request("GET", href, "", "If-None-Match:"+tag, 304)
	if head, tg := f.request("HEAD", href, "", "", 200); head != "" || tg != tag {
		t.Fatal(tg, head)
	}
	list, _ := f.request("PROPFIND", f.collection, "", "Depth:1", 207)
	if !strings.Contains(list, href) || !strings.Contains(list, davEscape(tag)) {
		t.Fatal(list)
	}
	query := func(start, end string, expect bool) {
		t.Helper()
		bounds := ""
		if start != "" {
			bounds += ` start="` + start + `"`
		}
		if end != "" {
			bounds += ` end="` + end + `"`
		}
		reply, _ := f.request("REPORT", f.collection, `<c:calendar-query xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:d="DAV:"><d:prop><d:getetag/><c:calendar-data/></d:prop><c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"><c:time-range`+bounds+`/></c:comp-filter></c:comp-filter></c:filter></c:calendar-query>`, "Depth:1", 207)
		if strings.Contains(reply, "Meet &amp; Go") != expect || strings.Contains(reply, href) != expect {
			t.Fatal(reply)
		}
	}
	query("20261203T215959Z", "20261204T000000Z", true)
	query("20261203T220000Z", "20261210T220000Z", false)
	query("20261217T140000Z", "", true)
	query("20261217T220000Z", "", false)
	query("", "20261203T140000Z", false)
	multi := `<calendar-multiget xmlns="urn:ietf:params:xml:ns:caldav" xmlns:d="DAV:"><d:prop><d:getetag/><calendar-data/></d:prop><d:href>` + href + `</d:href><d:href>` + f.collection + `missing.ics</d:href></calendar-multiget>`
	reply, _ := f.request("REPORT", f.collection, multi, "", 207)
	if !strings.Contains(reply, "404 Not Found") || !strings.Contains(reply, "Meet &amp; Go") {
		t.Fatal(reply)
	}
	f.request("REPORT", f.collection, strings.Replace(multi, href, davHome+"other/file.ics", 1), "", 400)
	f.request("PUT", href, strings.Replace(got, "series-one", "changed", 1), "If-Match:"+tag, 409)
	edit := strings.Replace(got, "Meet & Go", "Updated", 1)
	f.request("PUT", href, edit, "If-Match:"+tag, 204)
	f.request("PUT", href, edit, "If-Match:"+tag, 412)
	f.request("DELETE", href, "", "If-Match:"+tag, 412)
	again, next := f.request("GET", href, "", "", 200)
	if !strings.Contains(again, "Updated") || next == tag {
		t.Fatal(again, next)
	}
	f.request("DELETE", href, "", "If-Match:"+next, 204)
	f.request("GET", href, "", "", 404)
	f.request("DELETE", href, "", "If-Match:"+next, 412)
	f.request("PUT", href, davSample, "If-None-Match:*", 409)
}

func TestCalDAVAuthorizationAndMetadata(t *testing.T) {
	f := newDAV(t)
	// The same client has an active member cookie for all negative cases.
	invalid := f
	invalid.key = ""
	invalid.request("PROPFIND", davHome, "", "Depth:1", 401)
	invalid.key = "qa-dav-local"
	invalid.request("PROPFIND", davHome, "", "Depth:1", 401)
	other := f.manage(f.owner, "calendar.create", obj{"name": "Hidden", "color": "#4488CC"}, 200)["id"].(string)
	f.request("PROPFIND", davHome+other+"/", "", "", 403)
	if reply, _ := f.request("PROPFIND", davHome, "", "Depth:1", 207); strings.Contains(reply, other) {
		t.Fatal(reply)
	}
	entry := obj{"title": "Native", "participants": []string{"guest"}, "shift": obj{"kind": "rest"}, "pinned": true, "color": "#123456", "span": obj{"kind": "date", "start": "2026-12-02", "end": "2026-12-03"}}
	cmd := obj{"v": 1, "op": "event.create", "event": entry, "calendarId": f.cal, "eventId": "native", "operationId": id("create")}
	if result := f.send(f.owner, "commands", cmd, 200); result["code"] != "ok" {
		t.Fatal(result)
	}
	href := f.collection + "native.ics"
	got, tag := f.request("GET", href, "", "", 200)
	if !strings.Contains(got, "UID:native@timepin") {
		t.Fatal(got)
	}
	peer := f
	peer.owner, peer.key = newClient(), strings.Repeat("b", 64)
	peer.send(peer.owner, "register", obj{"name": "Peer", "password": "qa-dav-local"}, 200)
	grant := func(role string) {
		f.manage(f.owner, "calendar.grant", obj{"target": f.cal, "subjectKind": "user", "subject": "Peer", "role": role}, 200)
	}
	grant("editor")
	peer.manage(peer.owner, "token.create", obj{"name": "External", "target": "*", "token": peer.key, "role": "editor"}, 200)
	peer.key = "Bearer " + peer.key
	peer.request("GET", href, "", "", 200)
	grant("contributor")
	peer.request("DELETE", href, "", "If-Match:"+tag, 403)
	peer.request("PUT", f.collection+"new.ics", davSample, "If-None-Match:*", 201)
	grant("reader")
	peer.request("PUT", f.collection+"more.ics", davSample, "If-None-Match:*", 403)
	grant("remove")
	peer.request("GET", href, "", "", 403)
	if reply, _ := peer.request("PROPFIND", davHome, "", "Depth:1", 207); strings.Contains(reply, f.cal) {
		t.Fatal(reply)
	}
	// Standard clients may remove extension properties.
	plain := "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:native@timepin\r\nSUMMARY:Updated\r\nDTSTART;VALUE=DATE:20261203\r\nDTEND;VALUE=DATE:20261204\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
	f.request("PUT", href, plain, "If-Match:"+tag, 204)
	result := f.send(f.owner, "commands", obj{"op": "event.get", "v": 1, "calendarId": f.cal, "eventId": "native"}, 200)["record"].(obj)
	event := result["event"].(obj)
	if result["version"] != 2.0 || event["shift"].(obj)["kind"] != "rest" || event["title"] != "Updated" || event["color"] != "#123456" || event["pinned"] != true || event["participants"].([]any)[0] != "guest" {
		t.Fatal(result)
	}
	_, tag = f.request("GET", href, "", "", 200)
	cmd["op"], cmd["baseVersion"], cmd["operationId"] = "event.replace", 2, id("update")
	if r := f.send(f.owner, "commands", cmd, 200); r["code"] != "ok" {
		t.Fatal(r)
	}
	f.request("PUT", href, plain, "If-Match:"+tag, 412)
	f.manage(f.owner, "token.revoke", obj{"target": f.tokenID}, 200)
	f.request("GET", href, "", "", 401)
}
