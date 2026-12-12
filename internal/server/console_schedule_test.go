package server

import (
	"context"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestScheduledBackup(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "timepin.db")
	ctx := context.Background()
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	a := NewApp(db, true, false)
	if err := a.SetConsoleAccount(ctx, "operator", "test-console-password"); err != nil {
		t.Fatal(err)
	}
	s := httptest.NewServer(a.Handler())
	defer s.Close()
	h := apiTest{s.URL, t}
	admin, member := newClient(), newClient()
	h.send(admin, "admin/login", obj{"name": "operator", "password": "test-console-password"}, 200)
	h.send(member, "register", obj{"name": "reader", "password": "test-member-password"}, 200)
	read := func() obj {
		return h.send(admin, "admin/manage", obj{"op": "instance.backupSchedule"}, 200)
	}
	save := "instance.backupScheduleSave"
	h.send(member, "admin/manage", obj{"op": "instance.backupSchedule"}, 401)
	h.console(member, save, obj{}, 401)
	if s := read(); s["enabled"] != false || s["nextAt"] != 0.0 || s["retention"] != 7.0 {
		t.Fatal(s)
	}
	config := func() obj {
		return obj{"operationId": "schedule", "enabled": true, "time": "02:30", "timeZone": "Asia/Shanghai", "retention": 1}
	}
	h.manage(member, save, config(), 403)
	for k, v := range (obj{"time": "24:60", "timeZone": "No/SuchZone", "retention": 0, "enabled": "on"}) {
		m := config()
		m[k] = v
		h.console(admin, save, m, 400)
	}
	m := config()
	delete(m, "enabled")
	h.console(admin, save, m, 400)
	r := h.console(admin, save, config(), 200)
	due := time.Unix(int64(r["nextAt"].(float64)), 0)
	if due.In(time.FixedZone("CST", 8*3600)).Format("15:04") != "02:30" {
		t.Fatal(r)
	}
	if again := h.console(admin, save, config(), 200); again["nextAt"] != r["nextAt"] {
		t.Fatal(again)
	}
	m = config()
	m["retention"] = 3
	h.console(admin, save, m, 409)
	run := func(now time.Time) {
		t.Helper()
		if err := a.runBackupIfDue(ctx, now); err != nil {
			t.Fatal(err)
		}
	}
	run(due.Add(-time.Second))
	if read()["lastAt"] != 0.0 {
		t.Fatal("backed up too early")
	}
	backups := filepath.Join(dir, "backups")
	if err := os.WriteFile(backups, []byte("block output"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := a.runBackupIfDue(ctx, due); err == nil {
		t.Fatal("invalid backup directory accepted")
	}
	retry := due.Add(backupRetry)
	if s := read(); s["lastError"] == "" || strings.Contains(s["lastError"].(string), dir) || s["nextAt"] != float64(retry.Unix()) {
		t.Fatal(s)
	}
	if err := os.Remove(backups); err != nil {
		t.Fatal(err)
	}
	run(retry.Add(-time.Second))
	if read()["lastFile"] != "" {
		t.Fatal("retry throttle ignored")
	}
	run(retry)
	first := read()
	if first["lastError"] != "" || first["lastFile"] == "" {
		t.Fatal(first)
	}
	name := first["lastFile"].(string)
	if err := verifySnapshot(ctx, filepath.Join(backups, name), ""); err != nil {
		t.Fatal(err)
	}
	manual := h.console(admin, "instance.backupCreate", obj{"operationId": "keep-me"}, 200)["file"].(string)
	unmanaged := "timepin-" + id("auto") + ".db"
	if err := os.WriteFile(filepath.Join(backups, unmanaged), []byte("unmanaged"), 0600); err != nil {
		t.Fatal(err)
	}
	// Recreate a process stop between a verified rename and registration.
	schedule, err := readBackupSchedule(db.QueryRow(backupScheduleSQL))
	if err != nil {
		t.Fatal(err)
	}
	second := "timepin-" + schedule.slot + ".db"
	if err := snapshot(ctx, path, backups, filepath.Join(backups, second)); err != nil {
		t.Fatal(err)
	}
	late := due.Add(72 * time.Hour)
	run(late)
	run(late)
	if r := read(); r["lastFile"] != second || r["nextAt"].(float64) <= float64(late.Unix()) {
		t.Fatal(r)
	}
	for _, keep := range []string{second, manual, unmanaged} {
		if _, err := os.Stat(filepath.Join(backups, keep)); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := os.Stat(filepath.Join(backups, name)); !os.IsNotExist(err) {
		t.Fatal("old automatic snapshot not pruned")
	}
	list := h.send(admin, "admin/manage", obj{"op": "instance.backups"}, 200)
	if len(list["backups"].([]any)) != 2 {
		t.Fatal(list)
	}
	m = config()
	m["operationId"], m["enabled"] = "pause", false
	h.console(admin, save, m, 200)
	h.console(admin, save, config(), 200)
	run(late.Add(48 * time.Hour))
	if r := read(); r["enabled"] != false || r["nextAt"] != 0.0 || r["lastFile"] != second {
		t.Fatal(r)
	}
	var count int
	if err := db.QueryRow("SELECT count(*) FROM console_audit WHERE action='instance.backupScheduleSave'").Scan(&count); err != nil || count != 2 {
		t.Fatalf("audit rows = %d, %v", count, err)
	}
}

func TestScheduledBackupStartup(t *testing.T) {
	path := filepath.Join(t.TempDir(), "upgrade.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("DROP TABLE backup_schedule; PRAGMA user_version=13"); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if s, err := readBackupSchedule(db.QueryRow(backupScheduleSQL)); err != nil || s.Enabled {
		t.Fatal(s, err)
	}
	if _, err := db.Exec("UPDATE backup_schedule SET enabled=1,next_at=unixepoch()-1000,slot=?", id("auto")); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	a := NewApp(db, false, false)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		a.RunScheduledBackups(ctx)
	}()
	for ctx.Err() == nil {
		if s, err := readBackupSchedule(db.QueryRow(backupScheduleSQL)); err == nil && s.LastFile != "" {
			cancel()
			<-stopped
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	<-stopped
	t.Fatal("missed schedule was not recovered at startup")
}

func TestScheduledBackupClock(t *testing.T) {
	for _, tt := range []struct{ now, clock, want string }{
		{"2026-03-08T06:59:00Z", "02:30", "2026-03-08T07:30:00Z"},
		{"2026-11-01T05:30:00Z", "01:30", "2026-11-02T06:30:00Z"},
		{"2026-12-31T23:59:00Z", "00:00", "2027-01-01T05:00:00Z"},
	} {
		now, _ := time.Parse(time.RFC3339, tt.now)
		next, err := nextBackup(now, tt.clock, "America/New_York")
		if got := time.Unix(next, 0).UTC().Format(time.RFC3339); err != nil || got != tt.want {
			t.Errorf("%s got %v, %v, want %s", tt.now, got, err, tt.want)
		}
	}
}
