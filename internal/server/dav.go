package server

import (
	"bytes"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"regexp"
	"strings"
	"timepin/calendar"
)

const (
	davRoot      = "/dav/"
	davPrincipal = davRoot + "principals/timepin/"
	davHome      = davRoot + "calendars/"
	davMethods   = "OPTIONS, PROPFIND, REPORT, GET, HEAD, PUT, DELETE"
	davType      = "text/calendar; charset=utf-8"
)

var davName = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.:@+-]{0,239}\.ics$`)
var davID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)

func davRedirect(w http.ResponseWriter, r *http.Request) {
	http.Redirect(w, r, davRoot, http.StatusPermanentRedirect)
}

type davResult struct {
	code                    int
	contentType, etag, body string
}

func (a *App) dav(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("DAV", "1, calendar-access")
	w.Header().Set("Allow", davMethods)
	switch r.Method {
	case "OPTIONS":
		w.WriteHeader(204)
		return
	case "GET", "HEAD", "PROPFIND", "REPORT", "PUT", "DELETE":
	default:
		http.Error(w, "Method not supported", 405)
		return
	}
	// Accept only an API token. In particular, never fall through to identity's
	// browser-cookie path if the Basic credentials are absent or malformed.
	user, key, basic := r.BasicAuth()
	if basic && user == "timepin" {
		r.Header.Set("Authorization", "Bearer "+key)
	}
	if _, ok := bearer(r); !ok {
		davError(w, noSession)
		return
	}
	var body []byte
	if r.Method == "PUT" || r.Method == "REPORT" || r.Method == "PROPFIND" {
		raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1<<20))
		if err != nil {
			http.Error(w, "Request body too large or incomplete", 413)
			return
		}
		body = raw
	}
	value, err := transaction(r.Context(), a.DB, func(tx *sql.Tx) (any, error) {
		s, err := identity(tx, r)
		if err != nil {
			return nil, err
		}
		return serveDAV(tx, s, r, body)
	})
	if err != nil {
		davError(w, err)
		return
	}
	out := value.(davResult)
	if r.Method == "PUT" || r.Method == "DELETE" {
		a.wakeAutomations()
	}
	if out.etag != "" {
		w.Header().Set("ETag", out.etag)
	}
	if out.contentType != "" {
		w.Header().Set("Content-Type", out.contentType)
	}
	w.WriteHeader(out.code)
	if r.Method != "HEAD" && out.body != "" {
		io.WriteString(w, out.body)
	}
}

func davError(w http.ResponseWriter, err error) {
	var p problem
	if !errors.As(err, &p) {
		p = problem{500, "CalDAV request failed"}
	}
	if p.status == 401 {
		w.Header().Set("WWW-Authenticate", `Basic realm="TimePin CalDAV", charset="UTF-8"`)
	}
	http.Error(w, p.message, p.status)
}

func serveDAV(tx *sql.Tx, s access, r *http.Request, body []byte) (davResult, error) {
	path := r.URL.Path
	var c calendarView
	var name string
	var err error
	if strings.HasPrefix(path, davHome) && path != davHome {
		cal, resource, _ := strings.Cut(path[len(davHome):], "/")
		if !davID.MatchString(cal) || (resource != "" && !davName.MatchString(resource)) {
			return davResult{}, missing
		}
		c, err = s.calendar(tx, cal)
		if err != nil {
			return davResult{}, err
		}
		name = resource
	} else {
		switch path {
		case davRoot, davRoot + "principals/", davPrincipal, davHome:
		default:
			return davResult{}, missing
		}
	}
	if r.Method == "PROPFIND" || r.Method == "REPORT" {
		return davProperties(tx, s, c, name, r, body)
	}
	if name == "" {
		return davResult{}, problem{405, "An .ics resource is required"}
	}
	old, err := readDAVObject(tx, c.ID, name)
	if err != nil && !errors.Is(err, missing) {
		return davResult{}, err
	}
	if r.Method == "GET" || r.Method == "HEAD" {
		if err != nil || old.record.Deleted {
			return davResult{}, missing
		}
		tag := old.tag()
		if match := r.Header.Get("If-None-Match"); match == tag || match == "*" {
			return davResult{code: 304, etag: tag}, nil
		}
		text, err := old.ics()
		return davResult{code: 200, contentType: davType, etag: tag, body: text}, err
	}
	return writeDAVObject(tx, s, c, name, old, r, body)
}

type davObject struct {
	name, uid string
	record    calendar.Record
}

func (o davObject) tag() string {
	// Include the internal version even for changes to fields omitted from ICS.
	digest := sha256.Sum256([]byte(fmt.Sprintf("ics-v1\x00%s\x00%s\x00%d\x00%s", o.record.CalendarID, o.record.ID, o.record.Version, o.uid)))
	return fmt.Sprintf(`"%x"`, digest[:16])
}
func (o davObject) ics() (string, error) {
	return calendar.EncodeICS([]calendar.ICSEntry{{UID: o.uid, Event: o.record.Event}})
}

const davSelect = `SELECT coalesce(d.resource,e.event_id||'.ics'),coalesce(d.uid,e.event_id||'@timepin'),e.record
 FROM events e LEFT JOIN dav_objects d USING(calendar_id,event_id)
 WHERE e.calendar_id=?`

func scanDAVObject(row interface{ Scan(...any) error }) (davObject, error) {
	var o davObject
	var raw []byte
	if err := row.Scan(&o.name, &o.uid, &raw); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return o, missing
		}
		return o, err
	}
	err := json.Unmarshal(raw, &o.record)
	return o, err
}

func readDAVObject(tx *sql.Tx, cal, name string) (davObject, error) {
	return scanDAVObject(tx.QueryRow(davSelect+` AND e.event_id=coalesce(
  (SELECT event_id FROM dav_objects WHERE calendar_id=? AND resource=?),?)
  AND (d.resource IS NULL OR d.resource=?)`, cal, cal, name, strings.TrimSuffix(name, ".ics"), name))
}

func davMayWrite(s access, c calendarView, creator string) bool {
	return rank(c.Role) >= 3 || c.Role == "contributor" && (creator == "" || creator == s.user.ID)
}

func writeDAVObject(tx *sql.Tx, s access, c calendarView, name string, old davObject, r *http.Request, body []byte) (davResult, error) {
	if !davMayWrite(s, c, old.record.CreatorID) {
		return davResult{}, denied
	}
	match, none := r.Header.Get("If-Match"), r.Header.Get("If-None-Match")
	create := old.record.ID == "" || old.record.Deleted
	if match == "" && none == "" {
		return davResult{}, problem{428, "Use If-None-Match: * to create or If-Match with the current ETag to edit or delete"}
	}
	if (create && (match != "" || none != "*" || r.Method != "PUT")) || (!create && (none != "" || match != old.tag())) {
		return davResult{}, problem{412, "The resource has changed. GET it before retrying."}
	}
	if r.Method == "DELETE" {
		_, err := writeWorkspaceEvent(r.Context(), tx, c, s.user, map[string]any{"op": "event.delete", "eventId": old.record.ID, "baseVersion": old.record.Version})
		return davResult{code: 204}, err
	}
	if content := r.Header.Get("Content-Type"); content != "" {
		if t, _, err := mime.ParseMediaType(content); err != nil || t != "text/calendar" {
			return davResult{}, problem{415, "Expected text/calendar"}
		}
	}
	entries, err := calendar.ParseICS(string(body), "UTC")
	if err != nil || len(entries) != 1 || entries[0].UID == "" {
		return davResult{}, invalid("Expected one VEVENT series with a UID")
	}
	entry := entries[0]
	code := 204
	cmd := map[string]any{"eventId": old.record.ID, "op": "event.replace", "baseVersion": old.record.Version}
	if create {
		if old.record.Deleted {
			return davResult{}, problem{409, "Deleted resource name is reserved for recovery"}
		}
		key, err := bindDAVObject(tx, c.ID, name, entry.UID)
		if err != nil {
			return davResult{}, err
		}
		code, cmd = 201, map[string]any{"eventId": key, "op": "event.create"}
	} else if entry.UID != old.uid {
		return davResult{}, problem{409, "The UID cannot change"}
	}
	// A standard calendar editor may omit all X-* properties. Keep private
	// TimePin fields and participant identities intact on round trip.
	prev := old.record.Event
	e := entry.Event
	e.Participants, e.LabelID = prev.Participants, prev.LabelID
	if !create {
		e.ReminderMinutes, e.Checklist, e.Countdown, e.Pinned = prev.ReminderMinutes, prev.Checklist, prev.Countdown, prev.Pinned
		if e.Color == "" {
			e.Color = prev.Color
		}
		if e.Shift == nil {
			e.ShiftVersion = 0
		}
	}
	e.DetailsVersion = 1
	cmd["event"] = e
	saved, err := writeWorkspaceEvent(r.Context(), tx, c, s.user, cmd)
	if err != nil {
		return davResult{}, err
	}
	o := davObject{name: name, uid: entry.UID, record: saved}
	stored, err := o.ics()
	if err != nil {
		return davResult{}, err
	}
	out := davResult{code: code}
	// RFC 4791 5.3.4 forbids a strong PUT ETag after normalization.
	if bytes.Equal(body, []byte(stored)) {
		out.etag = o.tag()
	}
	return out, nil
}

func bindDAVObject(tx *sql.Tx, cal, name, uid string) (string, error) {
	// A URL or UID reserved for a future native/import record must not
	// shadow it in PROPFIND. Other clients may use independent UIDs.
	key := strings.TrimSuffix(name, ".ics")
	if strings.HasPrefix(key, "imp-") {
		return "", problem{409, "Resource name reserved for imports"}
	}
	if native, ok := strings.CutSuffix(uid, "@timepin"); ok && davID.MatchString(native) && native != key {
		return "", problem{409, "TimePin UIDs must match their native resource name"}
	}
	var taken bool
	err := tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM dav_objects WHERE calendar_id=? AND uid=?)
 OR EXISTS(SELECT 1 FROM events e WHERE e.calendar_id=? AND e.event_id=? AND e.event_id||'@timepin'=? AND NOT EXISTS
  (SELECT 1 FROM dav_objects d WHERE d.calendar_id=e.calendar_id AND d.event_id=e.event_id))`, cal, uid, cal, strings.TrimSuffix(uid, "@timepin"), uid).Scan(&taken)
	if err != nil {
		return "", err
	}
	if taken {
		return "", problem{409, "UID already in use"}
	}
	if !davID.MatchString(key) {
		key = id("dav")
	}
	_, err = tx.Exec("INSERT INTO dav_objects VALUES(?,?,?,?)", cal, key, name, uid)
	return key, err
}
