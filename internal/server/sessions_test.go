package server

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestLoginDevices(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "sessions.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	site := httptest.NewServer(NewApp(db, true, false).Handler())
	defer site.Close()
	h := apiTest{site.URL, t}
	a, b, c := newClient(), newClient(), newClient()
	creds := obj{"name": "owner", "password": "test-only-login"}
	h.send(a, "register", creds, 200)
	h.send(b, "login", creds, 200)
	h.send(c, "register", obj{"name": "other", "password": "test-other-login"}, 200)
	get := func(c *http.Client) []any {
		return h.send(c, "manage", obj{"op": "session.detail"}, 200)["devices"].([]any)
	}
	current := func(c *http.Client) string { return get(c)[0].(obj)["id"].(string) }
	first, second, other := current(a), current(b), current(c)
	list := get(a)
	if len(list) != 2 || first == second || list[0].(obj)["current"] != true || list[1].(obj)["id"] != second || list[1].(obj)["current"] != false || len(list[0].(obj)) != 6 {
		t.Fatal("device isolation")
	}
	for _, target := range []string{first, other} {
		h.manage(a, "session.revoke", obj{"target": target}, 404)
	}
	h.send(a, "manage", obj{"op": "session.revoke", "target": second}, 400)
	h.send(a, "manage", obj{"op": "session.detail", "target": other}, 400)
	h.send(newClient(), "manage", obj{"op": "session.detail"}, 401)
	token := strings.Repeat("a", 64)
	h.manage(a, "token.create", obj{"name": "bot", "target": "*", "role": "manager", "token": token}, 200)
	for _, body := range []string{`{"op":"session.detail"}`, `{"op":"session.refresh"}`, `{"op":"session.revoke","target":"*","operationId":"unsafe"}`} {
		req, _ := http.NewRequest("POST", site.URL+"/api/v1/manage", strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		res, err := a.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != 403 {
			t.Fatal("token could access session operations", res.StatusCode)
		}
	}
	once := obj{"operationId": "once", "target": second}
	for i := 0; i < 2; i++ {
		if h.manage(a, "session.revoke", once, 200)["revoked"] != float64(1) {
			t.Fatal("retry")
		}
	}
	h.send(b, "manage", obj{"op": "session.refresh"}, 401)
	h.send(b, "changes", nil, 401)
	h.send(b, "login", creds, 200)
	h.send(newClient(), "login", creds, 200)
	all := obj{"operationId": "others", "target": "*"}
	if h.manage(a, "session.revoke", all, 200)["revoked"] != float64(2) {
		t.Fatal("bulk count")
	}
	h.send(b, "changes", nil, 401)
	h.send(b, "login", creds, 200)
	h.manage(a, "session.revoke", all, 200)
	h.manage(a, "session.revoke", obj{"operationId": "others", "target": second}, 409)
	if len(get(a)) != 2 || current(c) != other || current(a) != first {
		t.Fatal("bulk retry affected new or unrelated login")
	}
	h.send(a, "password", obj{"old": creds["password"], "new": "test-only-new-password"}, 200)
	if current(a) == first || len(get(a)) != 1 {
		t.Fatal("password rotation")
	}
	h.send(b, "changes", nil, 401)
	h.send(a, "logout", obj{}, 200)
	var n int
	if err = db.QueryRow("SELECT count(*) FROM session_devices").Scan(&n); err != nil || n != 1 {
		t.Fatal("device metadata not removed", n, err)
	}
}

func TestSessionUpgradeAndIdleLimit(t *testing.T) {
	path := filepath.Join(t.TempDir(), "session.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().Unix()
	if _, err = db.Exec(`DROP TABLE session_devices;
 INSERT INTO users VALUES('u','old',x'00',x'00');
 INSERT INTO sessions VALUES(?,'u',?),(?,'u',?);
 PRAGMA user_version=20`, digest("old"), now+3600, digest("expired"), now-1); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	site := httptest.NewServer(NewApp(db, true, false).Handler())
	defer site.Close()
	h := apiTest{site.URL, t}
	c := newClient()
	base, _ := url.Parse(site.URL)
	use := func(token string) {
		c.Jar.SetCookies(base, []*http.Cookie{{Name: "timepin_session", Value: token, Path: "/"}})
	}
	use("expired")
	h.send(c, "manage", obj{"op": "session.refresh"}, 401)
	use("old")
	h.send(c, "changes", nil, 200)
	h.send(c, "state", nil, 200)
	before := h.send(c, "manage", obj{"op": "session.detail"}, 200)["devices"].([]any)[0].(obj)
	if int64(before["expires"].(float64)) != now+3600+60*86400 || before["created"] != before["lastUsed"] {
		t.Fatal("migration or idle polling changed expiry", before)
	}
	doRefresh := func() *http.Response {
		req, _ := http.NewRequest("POST", site.URL+"/api/v1/manage", strings.NewReader(`{"op":"session.refresh"}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-TimePin-Android", "Test Phone")
		res, err := c.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		return res
	}
	res := doRefresh()
	if res.StatusCode != 200 || len(res.Cookies()) != 1 {
		t.Fatal("missing browser renewal")
	}
	cookie := res.Cookies()[0]
	if cookie.Value != "old" || cookie.MaxAge != 90*86400 || !cookie.HttpOnly || cookie.SameSite != http.SameSiteLaxMode {
		t.Fatal("cookie attributes")
	}
	after := h.send(c, "manage", obj{"op": "session.detail"}, 200)["devices"].([]any)[0].(obj)
	if after["name"] != "Android · Test Phone" || after["id"] != before["id"] || after["created"] != before["created"] || after["lastUsed"].(float64) < float64(now) || after["expires"].(float64)-after["lastUsed"].(float64) != 90*86400 {
		t.Fatal("unexpected refresh", after)
	}
	if _, err = db.Exec("UPDATE sessions SET expires=unixepoch()"); err != nil {
		t.Fatal(err)
	}
	res = doRefresh()
	if res.StatusCode != 401 || len(res.Cookies()) != 0 {
		t.Fatal("renewed expired session")
	}
	res, err = c.Get(site.URL + "/api/v1/changes")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	if res.StatusCode != 401 || res.Header.Get("X-TimePin-Session") != "invalid" {
		t.Fatal("missing revocation signal")
	}
}
