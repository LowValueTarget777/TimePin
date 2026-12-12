package server

import (
	"context"
	"database/sql"
	"errors"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"time"
)

type backupSchedule struct {
	Enabled   bool   `json:"enabled"`
	Time      string `json:"time"`
	TimeZone  string `json:"timeZone"`
	Retention int    `json:"retention"`
	NextAt    int64  `json:"nextAt"`
	LastAt    int64  `json:"lastAt"`
	LastFile  string `json:"lastFile"`
	LastError string `json:"lastError"`
	slot      string
}

const backupScheduleSQL = `SELECT enabled,clock,zone,retention,next_at,last_at,last_file,last_error,slot
	FROM backup_schedule WHERE singleton=1`
const backupRetry = 15 * time.Minute

func readBackupSchedule(row *sql.Row) (backupSchedule, error) {
	var s backupSchedule
	err := row.Scan(&s.Enabled, &s.Time, &s.TimeZone, &s.Retention, &s.NextAt, &s.LastAt, &s.LastFile, &s.LastError, &s.slot)
	return s, err
}

// Resolve each date separately. A day can be shorter or longer than 24 hours.
func nextBackup(now time.Time, clock, zone string) (int64, error) {
	loc, err := time.LoadLocation(zone)
	if err != nil || zone == "Local" || zone == "" {
		return 0, invalid("请选择有效的 IANA 时区")
	}
	at, err := time.Parse("15:04", clock)
	if err != nil || at.Format("15:04") != clock {
		return 0, invalid("请按 HH:MM 填写每天的备份时间")
	}
	y, m, d := now.In(loc).Date()
	for {
		t := time.Date(y, m, d, at.Hour(), at.Minute(), 0, 0, loc)
		// For a spring-forward gap, move forward by the missing interval.
		if t.Format("15:04") < clock {
			_, before := t.Zone()
			_, after := t.Add(24 * time.Hour).Zone()
			if after > before {
				t = t.Add(time.Duration(after-before) * time.Second)
			}
		}
		if t.After(now) {
			return t.Unix(), nil
		}
		d++
	}
}

func saveBackupSchedule(tx *sql.Tx, m management, now time.Time) (backupSchedule, error) {
	next, err := nextBackup(now, m.Time, m.TimeZone)
	if err != nil {
		return backupSchedule{}, err
	}
	if !m.Enabled {
		next = 0
	}
	_, err = tx.Exec(`UPDATE backup_schedule SET enabled=?,clock=?,zone=?,retention=?,next_at=?,slot=? WHERE singleton=1`,
		m.Enabled, m.Time, m.TimeZone, m.Retention, next, id("auto"))
	if err != nil {
		return backupSchedule{}, err
	}
	return readBackupSchedule(tx.QueryRow(backupScheduleSQL))
}

// RunScheduledBackups is owned by the server process. A disabled schedule waits
// solely for a committed settings change or shutdown. No per-client workers.
func (a *App) RunScheduledBackups(ctx context.Context) {
	for ctx.Err() == nil {
		s, err := readBackupSchedule(a.DB.QueryRowContext(ctx, backupScheduleSQL))
		var wake <-chan time.Time
		switch {
		case err != nil:
			wake = time.After(backupRetry)
		case s.Enabled:
			wait := time.Until(time.Unix(s.NextAt, 0))
			if wait <= 0 {
				if err := a.runBackupIfDue(ctx, time.Now()); err == nil {
					continue
				} else if ctx.Err() == nil {
					log.Printf("scheduled backup: %v", err)
				}
				wait = backupRetry
			}
			wake = time.After(wait)
		}
		select {
		case <-ctx.Done():
			return
		case <-a.backupChanged:
		case <-wake:
		}
	}
}

func (a *App) runBackupIfDue(ctx context.Context, now time.Time) error {
	a.backupLock.Lock()
	defer a.backupLock.Unlock()
	s, err := readBackupSchedule(a.DB.QueryRowContext(ctx, backupScheduleSQL))
	if err != nil || !s.Enabled || s.NextAt > now.Unix() {
		return err
	}
	next, err := nextBackup(now, s.Time, s.TimeZone)
	if err != nil {
		return err
	}
	file, err := a.automaticSnapshot(ctx, s)
	if err != nil {
		// Never expose host paths or driver errors in the HTTP response.
		_, saveErr := a.DB.ExecContext(ctx, `UPDATE backup_schedule SET next_at=?,last_at=?,last_error=? WHERE singleton=1`,
			now.Add(backupRetry).Unix(), now.Unix(), "备份或清理失败，请检查磁盘空间、目录权限及服务日志")
		return errors.Join(err, saveErr)
	}
	_, err = transaction(ctx, a.DB, func(tx *sql.Tx) (any, error) {
		_, err := tx.Exec(`UPDATE backup_schedule SET next_at=?,last_at=?,last_file=?,last_error='',slot=? WHERE singleton=1`,
			next, now.Unix(), file, id("auto"))
		if err != nil {
			return nil, err
		}
		return nil, auditChange(tx, viewer{Name: "自动备份"}, management{Op: "instance.backupCreate", Target: file})
	})
	return err
}

var automaticSlot = regexp.MustCompile(`^auto-[a-f0-9]{24}$`)

func (a *App) automaticSnapshot(ctx context.Context, s backupSchedule) (string, error) {
	if !automaticSlot.MatchString(s.slot) {
		return "", errors.New("invalid automatic backup slot")
	}
	var source string
	if err := a.DB.QueryRowContext(ctx, "SELECT file FROM pragma_database_list WHERE name='main'").Scan(&source); err != nil {
		return "", err
	}
	dir := filepath.Join(filepath.Dir(source), "backups")
	if fi, err := os.Lstat(dir); err == nil && !fi.IsDir() {
		return "", errors.New("invalid automatic backup directory")
	} else if err != nil && !os.IsNotExist(err) {
		return "", err
	}
	name := "timepin-" + s.slot + ".db"
	dest := filepath.Join(dir, name)
	info, err := os.Lstat(dest)
	switch {
	case os.IsNotExist(err):
		if err = snapshot(ctx, source, dir, dest); err != nil {
			return "", err
		}
		info, err = os.Lstat(dest)
	case err == nil && info.Mode().IsRegular():
		// Crash after rename or retry after a cleanup failure.
		err = verifySnapshot(ctx, dest, s.slot)
	}
	if err != nil {
		return "", err
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("invalid automatic backup file")
	}
	// Commit the verified replacement before removing any older copies.
	_, err = a.DB.ExecContext(ctx, `INSERT INTO console_backups(id,file,at,bytes) VALUES(?,?,?,?) ON CONFLICT(id) DO NOTHING`,
		s.slot, name, info.ModTime().Unix(), info.Size())
	if err != nil {
		return "", err
	}
	return name, a.pruneAutomatic(ctx, dir, s.Retention)
}

func (a *App) pruneAutomatic(ctx context.Context, dir string, keep int) error {
	// Do not glob the filesystem. Only delete canonical files with matching
	// automatic IDs registered by this database, newest entries first in SQL.
	rows, err := a.DB.QueryContext(ctx, `SELECT id,file FROM console_backups WHERE id GLOB 'auto-*' ORDER BY rowid DESC`)
	if err != nil {
		return err
	}
	defer rows.Close()
	var expired []string
	for rows.Next() {
		var slot, file string
		if err := rows.Scan(&slot, &file); err != nil {
			return err
		}
		if automaticSlot.MatchString(slot) && file == "timepin-"+slot+".db" {
			keep--
			if keep < 0 {
				expired = append(expired, slot)
			}
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for _, slot := range expired {
		path := filepath.Join(dir, "timepin-"+slot+".db")
		fi, err := os.Lstat(path)
		if err == nil {
			if !fi.Mode().IsRegular() {
				return errors.New("refusing to prune a nonregular backup")
			}
			if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
				return err
			}
		} else if !os.IsNotExist(err) {
			return err
		}
		if _, err := a.DB.ExecContext(ctx, "DELETE FROM console_backups WHERE id=?", slot); err != nil {
			return err
		}
	}
	return nil
}
