package server

import (
	"database/sql"
	"net/http"
	"strings"
	"time"
)

const sessionDays = 90
const sessionSeconds = sessionDays * 86400

// Labels are hints only. Keep neither the raw User-Agent nor an IP address.
func deviceName(r *http.Request) string {
	if model := r.Header.Get("X-TimePin-Android"); model != "" {
		model = strings.Map(func(c rune) rune {
			if c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.ContainsRune(" ._-", c) {
				return c
			}
			return -1
		}, model[:min(len(model), 48)])
		if model = strings.TrimSpace(model); model != "" {
			return "Android · " + model
		}
	}
	ua := r.UserAgent()
	contains := func(s string) bool { return strings.Contains(ua, s) }
	if contains("Dalvik/") {
		return "Android"
	}
	browser := "浏览器"
	switch {
	case contains("Edg/") || contains("EdgA/"):
		browser = "Edge"
	case contains("Firefox/") || contains("FxiOS/"):
		browser = "Firefox"
	case contains("Chrome/") || contains("CriOS/"):
		browser = "Chrome"
	case contains("Safari/"):
		browser = "Safari"
	case !contains("Mozilla/"):
		return "接口客户端"
	}
	for _, os := range []string{"Android", "iPhone", "iPad", "Windows", "Macintosh", "Linux"} {
		if contains(os) {
			if os == "Macintosh" {
				os = "macOS"
			}
			return browser + " · " + os
		}
	}
	return browser
}

type loginDevice struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Created  int64  `json:"created"`
	LastUsed int64  `json:"lastUsed"`
	Expires  int64  `json:"expires"`
	Current  bool   `json:"current"`
}

func loginDevices(tx *sql.Tx, user string, current []byte) (any, error) {
	rows, err := tx.Query(`SELECT d.id,d.name,d.created,d.last_used,s.expires,s.digest=? AS here
 FROM sessions s JOIN session_devices d USING(digest)
 WHERE s.user_id=? AND s.expires>? ORDER BY here DESC,d.last_used DESC,d.id`, current, user, time.Now().Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	devices := []loginDevice{}
	for rows.Next() {
		var d loginDevice
		if err = rows.Scan(&d.ID, &d.Name, &d.Created, &d.LastUsed, &d.Expires, &d.Current); err != nil {
			return nil, err
		}
		devices = append(devices, d)
	}
	return map[string]any{"devices": devices}, rows.Err()
}

// Only an explicit foreground activity renews a session. Background changes,
// sync and model calls must not keep an abandoned device signed in.
func renewSession(tx *sql.Tx, user string, m management) (any, error) {
	now := time.Now().Unix()
	expires := now + sessionSeconds
	res, err := tx.Exec("UPDATE sessions SET expires=? WHERE digest=? AND user_id=? AND expires>?", expires, m.currentDigest, user, now)
	if err != nil {
		return nil, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return nil, err
	}
	if n != 1 {
		return nil, noSession
	}
	if _, err = tx.Exec("UPDATE session_devices SET last_used=?,name=? WHERE digest=?", now, m.deviceName, m.currentDigest); err != nil {
		return nil, err
	}
	return map[string]any{"expires": expires}, nil
}

func revokeDevices(tx *sql.Tx, user string, m management) (any, error) {
	res, err := tx.Exec(`DELETE FROM sessions WHERE user_id=? AND digest<>? AND expires>?
 AND (?='*' OR digest=(SELECT digest FROM session_devices WHERE id=?))`,
		user, m.currentDigest, time.Now().Unix(), m.Target, m.Target)
	if err != nil {
		return nil, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return nil, err
	}
	if n == 0 && m.Target != "*" {
		return nil, problem{404, "没有找到可退出的其他设备"}
	}
	return map[string]int64{"revoked": n}, nil
}
