package server

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"
	"timepin/calendar"
	contract "timepin/contract/v1"
)

func parseCalendarFile(content, zone, source, book string) (map[string]any, error) {
	if len(content) > 1<<20 {
		return nil, invalid("日历文件上限 1 MiB")
	}
	items, err := calendar.ParseICS(content, zone)
	if err != nil {
		return nil, invalid(err.Error())
	}
	if len(items) == 0 {
		return nil, invalid("文件中没有可导入的事件")
	}
	rows := make([]any, 0, len(items))
	for _, it := range items {
		rows = append(rows, map[string]any{"externalId": fmt.Sprintf("uid-%x", digest(it.UID)[:16]), "event": it.Event})
	}
	batch := map[string]any{"source": source, "rows": rows}
	data, _ := json.Marshal(map[string]any{"v": 1, "calendarId": book, "op": "import.preview", "operationId": "check", "batch": batch})
	if err = contract.ValidateRequest(data); err != nil {
		return nil, invalid("日程字段不符合导入格式，请检查标题、网址、颜色和例外")
	}
	return batch, nil
}

func exportICS(tx *sql.Tx, book string) (any, error) {
	rows, err := tx.Query(`SELECT e.record,coalesce(d.uid,e.event_id||'@timepin') FROM events e LEFT JOIN dav_objects d ON e.calendar_id=d.calendar_id AND e.event_id=d.event_id WHERE e.calendar_id=? AND e.live=1 ORDER BY e.event_id LIMIT 5001`, book)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var items []calendar.ICSEntry
	size := 0
	for rows.Next() {
		var data []byte
		var uid string
		var r calendar.Record
		if err = rows.Scan(&data, &uid); err != nil {
			return nil, err
		}
		size += len(data)
		if len(items) == 5000 || size > 16<<20 {
			return nil, invalid("整本导出最多 5000 项、16 MiB，请使用 CalDAV 分次同步")
		}
		if err = json.Unmarshal(data, &r); err != nil {
			return nil, err
		}
		items = append(items, calendar.ICSEntry{UID: uid, Event: r.Event})
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	content, err := calendar.EncodeICS(items)
	if err != nil {
		return nil, invalid(err.Error())
	}
	return map[string]any{"count": len(items), "content": content}, nil
}

func feedOperation(tx *sql.Tx, user string, w workspaceCommand) (any, error) {
	switch w.Op {
	case "subscription.list":
		rows, err := consoleRows(tx, "SELECT id,name,host,zone AS timeZone,last_at AS lastAt,next_at AS nextAt,error,version FROM ical_feeds WHERE calendar_id=? AND user_id=? ORDER BY name,id", w.CalendarID, user)
		return map[string]any{"items": rows}, err
	case "subscription.add":
		u, err := feedURL(w.URL)
		if err != nil {
			return nil, err
		}
		if _, err = time.LoadLocation(w.TimeZone); err != nil || w.TimeZone == "Local" || strings.TrimSpace(w.Name) == "" {
			return nil, invalid("请填写名称和有效时区")
		}
		var count int
		if err = tx.QueryRow("SELECT count(*) FROM ical_feeds WHERE user_id=?", user).Scan(&count); err != nil {
			return nil, err
		}
		if count >= 20 {
			return nil, invalid("每个账号最多 20 个订阅")
		}
		key := id("feed")
		r, err := tx.Exec("INSERT INTO ical_feeds(id,calendar_id,user_id,name,url,host,zone,next_at) VALUES(?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", key, w.CalendarID, user, w.Name, w.URL, u.Hostname(), w.TimeZone, time.Now().Unix()+15)
		if err != nil {
			return nil, err
		}
		if n, _ := r.RowsAffected(); n == 0 {
			return nil, workspaceConflict
		}
		return map[string]any{"id": key}, nil
	default:
		q := "DELETE FROM ical_feeds"
		if w.Op == "subscription.refresh" {
			q = "UPDATE ical_feeds SET next_at=unixepoch()+5,version=version+1"
		}
		r, err := tx.Exec(q+" WHERE id=? AND calendar_id=? AND user_id=? AND version=?", w.ID, w.CalendarID, user, w.BaseVersion)
		if err != nil {
			return nil, err
		}
		if n, _ := r.RowsAffected(); n == 0 {
			return nil, workspaceConflict
		}
		return map[string]bool{"ok": true}, nil
	}
}

func publicFeedIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Zone() != "" {
		return false
	}
	if ip.Is6() && !netip.MustParsePrefix("2000::/3").Contains(ip) {
		return false
	}
	for _, prefix := range []string{"0.0.0.0/8", "100.64.0.0/10", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "240.0.0.0/4", "2001::/23", "2001:db8::/32", "2002::/16"} {
		if netip.MustParsePrefix(prefix).Contains(ip) {
			return false
		}
	}
	return true
}
func feedURL(raw string) (*url.URL, error) {
	u, e := url.Parse(raw)
	if e != nil || u.Scheme != "https" || u.User != nil || u.Hostname() == "" || u.Fragment != "" || u.Port() != "" && u.Port() != "443" {
		return nil, invalid("仅支持公网 HTTPS 订阅地址（443）")
	}
	if ip, e := netip.ParseAddr(u.Hostname()); e == nil && !publicFeedIP(ip) {
		return nil, invalid("不允许访问非公网地址")
	}
	return u, nil
}

// Resolve at dial time and connect only to a checked literal. Preserve TLS
// hostname verification, never inherit proxy settings and never follow redirects.
func downloadICS(ctx context.Context, raw string) ([]byte, error) {
	if _, err := feedURL(raw); err != nil {
		return nil, err
	}
	tr := &http.Transport{DisableKeepAlives: true, MaxResponseHeaderBytes: 32768, DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, e := net.SplitHostPort(addr)
		if e != nil || port != "443" {
			return nil, denied
		}
		ips, e := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		if e != nil {
			return nil, e
		}
		for _, ip := range ips {
			if !publicFeedIP(ip) {
				return nil, denied
			}
		}
		for _, ip := range ips {
			conn, err := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
			if err == nil {
				return conn, nil
			}
		}
		return nil, denied
	}}
	client := http.Client{Timeout: 10 * time.Second, Transport: tr, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	req, err := http.NewRequestWithContext(ctx, "GET", raw, nil)
	if err != nil {
		return nil, err
	}
	res, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, denied
	}
	return io.ReadAll(io.LimitReader(res.Body, (1<<20)+1))
}

func (a *App) processFeed(ctx context.Context, now time.Time, fetch func(context.Context, string) ([]byte, error)) error {
	var key, user, book, raw, zone string
	var version int64
	var attempt int
	var oldHash []byte
	err := a.DB.QueryRowContext(ctx, `SELECT id,user_id,calendar_id,url,zone,version,attempt,body_hash FROM ical_feeds WHERE next_at<=? AND id NOT IN (SELECT id FROM expired_ical) ORDER BY next_at LIMIT 1`, now.Unix()).Scan(&key, &user, &book, &raw, &zone, &version, &attempt, &oldHash)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	body, networkErr := fetch(ctx, raw)
	hash := digest(string(body))
	status := ""
	var batch map[string]any
	if networkErr != nil {
		status = "下载失败，稍后重试"
	} else if !bytes.Equal(hash, oldHash) {
		source := fmt.Sprintf("feed-%x", digest(user + "\x00" + raw)[:16])
		batch, err = parseCalendarFile(string(body), zone, source, book)
		if err != nil {
			status = "无法读取日历文件，检查内容与时区"
		}
	}
	_, err = transaction(ctx, a.DB, func(tx *sql.Tx) (any, error) {
		var current int64
		e := tx.QueryRow("SELECT version FROM ical_feeds WHERE id=?", key).Scan(&current)
		if errors.Is(e, sql.ErrNoRows) || e == nil && current != version {
			return nil, nil
		}
		if e != nil {
			return nil, e
		}
		c, e := automationAccess(tx, book, user)
		if errors.Is(e, denied) || e == nil && rank(c.Role) < 2 {
			return tx.Exec("DELETE FROM ical_feeds WHERE id=?", key)
		}
		if e != nil {
			return nil, e
		}
		if batch != nil && status == "" {
			msg, _ := json.Marshal(map[string]any{"op": "import.commit", "calendarId": book, "operationId": fmt.Sprintf("%s-%d", key, version), "v": 1, "batch": batch})
			result, e := execute(ctx, tx, access{user: viewer{ID: user}}, msg)
			if e != nil {
				return nil, e
			}
			var r struct {
				Code string
				Rows []struct{ Outcome string }
			}
			if json.Unmarshal(result, &r) != nil || r.Code != "ok" {
				status = "导入失败，检查日程格式和权限"
			} else {
				for _, row := range r.Rows {
					if row.Outcome == "forbidden" || row.Outcome == "conflict" {
						status = "有日程已手改或无法更新，已保留原内容"
						break
					}
				}
			}
		}
		next := now.Add(6 * time.Hour)
		if status != "" {
			hash = oldHash
			next = now.Add((5 * time.Minute) << min(attempt, 6))
			attempt++
		} else {
			attempt = 0
		}
		return tx.Exec("UPDATE ical_feeds SET body_hash=?,last_at=?,next_at=?,error=?,attempt=?,version=version+1 WHERE id=?", hash, now.Unix(), next.Unix(), status, attempt, key)
	})
	return err
}
