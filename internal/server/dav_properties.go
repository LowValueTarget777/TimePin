package server

import (
	"bytes"
	"database/sql"
	"encoding/xml"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const davNS = "DAV:"
const calNS = "urn:ietf:params:xml:ns:caldav"
const appleNS = "http://apple.com/ns/ical/"
const csNS = "http://calendarserver.org/ns/"

type davProperty struct {
	XMLName xml.Name
}
type davTimeRange struct {
	Start string `xml:"start,attr"`
	End   string `xml:"end,attr"`
}
type davComponent struct {
	Name  string         `xml:"name,attr"`
	Range []davTimeRange `xml:"time-range"`
	Other []davProperty  `xml:",any"`
}
type davFilter struct {
	Roots []struct {
		Name       string         `xml:"name,attr"`
		Components []davComponent `xml:"comp-filter"`
		Other      []davProperty  `xml:",any"`
	} `xml:"comp-filter"`
	Other []davProperty `xml:",any"`
}
type davDocument struct {
	XMLName xml.Name
	Prop    struct {
		Items []davProperty `xml:",any"`
	} `xml:"prop"`
	Hrefs    []string   `xml:"href"`
	Filter   *davFilter `xml:"filter"`
	PropName *struct{}  `xml:"propname"`
}

func davProperties(tx *sql.Tx, s access, c calendarView, name string, r *http.Request, body []byte) (davResult, error) {
	var doc davDocument
	if depth := r.Header.Get("Depth"); depth != "" && depth != "0" && depth != "1" {
		return davResult{}, problem{403, "Only Depth 0 or 1 is supported"}
	}
	if r.Method == "PROPFIND" && len(bytes.TrimSpace(body)) == 0 {
		doc.XMLName = xml.Name{Space: davNS, Local: "propfind"}
	} else if err := xml.Unmarshal(body, &doc); err != nil {
		return davResult{}, invalid("Invalid DAV XML")
	}
	if len(doc.Prop.Items) > 64 || len(doc.Hrefs) > 5000 {
		return davResult{}, problem{413, "Too many properties or resources"}
	}
	seen := make(map[xml.Name]bool, len(doc.Prop.Items))
	for _, prop := range doc.Prop.Items {
		n := prop.XMLName
		if len(n.Space) > 256 || len(n.Local) > 128 || seen[n] {
			return davResult{}, invalid("Invalid or repeated property")
		}
		seen[n] = true
	}
	var out strings.Builder
	out.WriteString(`<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:cs="http://calendarserver.org/ns/" xmlns:a="http://apple.com/ns/ical/">`)
	add := func(path string, book calendarView, o *davObject) error {
		props, err := davFields(tx, s, path, book, o, doc)
		if err != nil {
			return err
		}
		out.WriteString("<d:response><d:href>" + davEscape(path) + "</d:href>" + props + "</d:response>")
		if out.Len() > 16<<20 {
			return problem{507, "Narrow the requested data"}
		}
		return nil
	}
	collection := davHome + c.ID + "/"
	report := r.Method == "REPORT"
	if report {
		if c.ID == "" || name != "" || doc.XMLName.Space != calNS {
			return davResult{}, invalid("REPORT requires a calendar collection")
		}
		switch doc.XMLName.Local {
		case "calendar-multiget":
			for _, ref := range doc.Hrefs {
				u, err := url.Parse(strings.TrimSpace(ref))
				if err != nil || (u.Host != "" && !strings.EqualFold(u.Host, r.Host)) || !strings.HasPrefix(u.Path, collection) || !davName.MatchString(u.Path[len(collection):]) {
					return davResult{}, invalid("Expected a resource of this calendar")
				}
				o, err := readDAVObject(tx, c.ID, u.Path[len(collection):])
				if errors.Is(err, missing) || o.record.Deleted {
					out.WriteString("<d:response><d:href>" + davEscape(u.Path) + "</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>")
					continue
				}
				if err != nil {
					return davResult{}, err
				}
				if err = add(u.Path, c, &o); err != nil {
					return davResult{}, err
				}
			}
		case "calendar-query":
			if err := davQuery(tx, c, doc.Filter, add); err != nil {
				return davResult{}, err
			}
		default:
			return davResult{}, problem{403, "Unsupported REPORT"}
		}
	} else {
		if doc.XMLName.Space != davNS || doc.XMLName.Local != "propfind" {
			return davResult{}, invalid("Expected DAV:propfind")
		}
		if name != "" {
			o, err := readDAVObject(tx, c.ID, name)
			if err != nil {
				return davResult{}, err
			}
			if o.record.Deleted {
				return davResult{}, missing
			}
			if err = add(collection+name, c, &o); err != nil {
				return davResult{}, err
			}
		} else {
			path := strings.TrimSuffix(r.URL.Path, "/") + "/"
			if err := add(path, c, nil); err != nil {
				return davResult{}, err
			}
			if r.Header.Get("Depth") == "1" {
				switch path {
				case davRoot:
					for _, child := range []string{davRoot + "principals/", davHome} {
						if err := add(child, c, nil); err != nil {
							return davResult{}, err
						}
					}
				case davRoot + "principals/":
					if err := add(davPrincipal, c, nil); err != nil {
						return davResult{}, err
					}
				case davHome:
					books, err := s.tokenCalendars(tx)
					if err != nil {
						return davResult{}, err
					}
					for _, book := range books {
						if err := add(davHome+book.ID+"/", book, nil); err != nil {
							return davResult{}, err
						}
					}
				case collection:
					if err := davQuery(tx, c, nil, add); err != nil {
						return davResult{}, err
					}
				}
			}
		}
	}
	out.WriteString("</d:multistatus>")
	return davResult{code: 207, contentType: "application/xml; charset=utf-8", body: out.String()}, nil
}

func davQuery(tx *sql.Tx, c calendarView, filter *davFilter, add func(string, calendarView, *davObject) error) error {
	var start, end time.Time
	if filter != nil {
		if len(filter.Other) != 0 || len(filter.Roots) != 1 {
			return invalid("Expected VCALENDAR filter")
		}
		root := filter.Roots[0]
		if root.Name != "VCALENDAR" || len(root.Components) > 1 || len(root.Other) != 0 {
			return invalid("Expected VCALENDAR filter")
		}
		if len(root.Components) > 0 {
			component := root.Components[0]
			if component.Name != "VEVENT" {
				return nil
			}
			if len(component.Other) > 0 || len(component.Range) > 1 {
				return invalid("Only a VEVENT time-range is supported")
			}
			if len(component.Range) == 1 {
				interval := component.Range[0]
				var err error
				if interval.Start != "" {
					start, err = time.Parse("20060102T150405Z", interval.Start)
				}
				if err == nil && interval.End != "" {
					end, err = time.Parse("20060102T150405Z", interval.End)
				}
				if err != nil || start.IsZero() && end.IsZero() || !end.IsZero() && !end.After(start) {
					return invalid("Expected a UTC time range")
				}
			}
		}
	}
	low, high := "0001-01-01", "9999-12-31"
	if start.Year() > 1 {
		low = start.AddDate(0, 0, -2).Format(time.DateOnly)
	}
	if !end.IsZero() && end.Year() < 9999 {
		high = end.AddDate(0, 0, 2).Format(time.DateOnly)
	}
	rows, err := tx.Query(davSelect+" AND e.live=1 AND e.last_day>=? AND e.first_day<=?", c.ID, low, high)
	if err != nil {
		return err
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		o, err := scanDAVObject(rows)
		if err != nil {
			return err
		}
		if (!start.IsZero() || !end.IsZero()) && !o.record.Event.IntersectsUTC(start, end) {
			continue
		}
		count++
		if count > 5000 {
			return problem{507, "Narrow the requested date range"}
		}
		if err := add(davHome+c.ID+"/"+o.name, c, &o); err != nil {
			return err
		}
	}
	return rows.Err()
}

func davEscape(s string) string {
	var b strings.Builder
	xml.EscapeText(&b, []byte(s))
	return b.String()
}

func davFields(tx *sql.Tx, s access, path string, c calendarView, o *davObject, doc davDocument) (string, error) {
	owner := "<d:href>" + davPrincipal + "</d:href>"
	home := "<d:href>" + davHome + "</d:href>"
	kind := "<d:collection/>"
	label := "TimePin"
	privileges := "<d:privilege><d:read/></d:privilege>"
	values := map[string]string{"d:current-user-principal": owner, "d:owner": owner, "c:calendar-home-set": home}
	if path == davPrincipal {
		kind += "<d:principal/>"
		label = s.user.Name
		values["d:principal-URL"] = owner
	}
	if c.ID != "" {
		creator := ""
		if o != nil {
			creator = o.record.CreatorID
		}
		if davMayWrite(s, c, creator) {
			privileges += "<d:privilege><d:write/></d:privilege><d:privilege><d:write-content/></d:privilege>"
			if o == nil {
				privileges += "<d:privilege><d:bind/></d:privilege><d:privilege><d:unbind/></d:privilege>"
			}
		}
		if o == nil {
			label = c.Name
			kind += "<c:calendar/>"
			values["a:calendar-color"] = davEscape(c.Color) + "FF"
			values["c:supported-calendar-component-set"] = `<c:comp name="VEVENT"/>`
			values["c:supported-calendar-data"] = `<c:calendar-data content-type="text/calendar" version="2.0"/>`
			values["d:supported-report-set"] = `<d:supported-report><d:report><c:calendar-query/></d:report></d:supported-report><d:supported-report><d:report><c:calendar-multiget/></d:report></d:supported-report>`
			var seq int64
			if err := tx.QueryRow("SELECT coalesce(max(sync_seq),0) FROM events WHERE calendar_id=?", c.ID).Scan(&seq); err != nil {
				return "", err
			}
			values["cs:getctag"] = fmt.Sprint(seq)
		} else {
			label, kind = o.name, ""
			values["d:getetag"] = davEscape(o.tag())
			values["d:getcontenttype"] = "text/calendar; charset=utf-8"
		}
	}
	values["d:resourcetype"], values["d:displayname"], values["d:current-user-privilege-set"] = kind, davEscape(label), privileges
	var yes, no strings.Builder
	write := func(key, content string) {
		if content == "" || doc.PropName != nil {
			yes.WriteString("<" + key + "/>")
			return
		}
		yes.WriteString("<" + key + ">" + content + "</" + key + ">")
	}
	if len(doc.Prop.Items) == 0 {
		for key, content := range values {
			write(key, content)
		}
	} else {
		for _, prop := range doc.Prop.Items {
			n := prop.XMLName
			prefix := map[string]string{davNS: "d:", calNS: "c:", appleNS: "a:", csNS: "cs:"}[n.Space]
			key := prefix + n.Local
			if content, ok := values[key]; ok {
				write(key, content)
				continue
			}
			if key == "c:calendar-data" && o != nil {
				data, err := o.ics()
				if err != nil {
					return "", err
				}
				write(key, davEscape(data))
				continue
			}
			no.WriteString("<" + n.Local + ` xmlns="` + davEscape(n.Space) + `"/>`)
		}
	}
	var out string
	if yes.Len() > 0 {
		out += "<d:propstat><d:prop>" + yes.String() + "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
	}
	if no.Len() > 0 {
		out += "<d:propstat><d:prop>" + no.String() + "</d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>"
	}
	return out, nil
}
