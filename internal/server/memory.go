package server

import (
	"database/sql"
	"errors"
	"strings"
	"unicode/utf8"
)

type assistantPreferences struct {
	Enabled bool   `json:"enabled"`
	Text    string `json:"text"`
	Version int64  `json:"version"`
}

func readPreferences(tx *sql.Tx, user string) (assistantPreferences, error) {
	var p assistantPreferences
	err := tx.QueryRow("SELECT enabled,text,version FROM assistant_preferences WHERE user_id=?", user).Scan(&p.Enabled, &p.Text, &p.Version)
	if errors.Is(err, sql.ErrNoRows) {
		err = nil
	}
	return p, err
}
func setPreferences(tx *sql.Tx, user string, m management) (any, error) {
	text := strings.TrimSpace(m.Text)
	if !m.Enabled {
		text = ""
	}
	if utf8.RuneCountInString(text) > 1000 || strings.ContainsRune(text, 0) {
		return nil, invalid("个人偏好最多 1000 字")
	}
	p, e := readPreferences(tx, user)
	if e != nil {
		return nil, e
	}
	if p.Version != m.BaseVersion {
		return nil, problem{409, "偏好已变更，请重新打开后核对"}
	}
	_, e = tx.Exec(`INSERT INTO assistant_preferences VALUES(?,?,?,?) ON CONFLICT(user_id) DO UPDATE SET enabled=excluded.enabled,text=excluded.text,version=excluded.version`, user, m.Enabled, text, p.Version+1)
	// Idempotency receipts never retain another copy of the private preference.
	return map[string]any{"ok": true, "version": p.Version + 1}, e
}
