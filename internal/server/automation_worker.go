package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"time"
)

// A writer may signal before commit. The worker uses the same single-connection
// database, so it sees only committed changes after the transaction finishes.
func (a *App) wakeAutomations() {
	select {
	case a.automationChanged <- struct{}{}:
	default:
	}
}

// One worker per instance. With no queued or scheduled work there is no timer.
func (a *App) RunAutomations(ctx context.Context) {
	for ctx.Err() == nil {
		var due sql.NullInt64
		err := a.DB.QueryRowContext(ctx, `SELECT min(t) FROM (
   SELECT min(next_at) t FROM automation_rules WHERE enabled=1 AND next_at>0
   UNION ALL SELECT min(next_at) FROM ical_feeds
   UNION ALL SELECT min(due) t FROM automation_log WHERE status='pending')`).Scan(&due)
		var wake <-chan time.Time
		if err == nil && due.Valid {
			wait := time.Until(time.Unix(due.Int64, 0))
			if wait <= 0 {
				now := time.Now()
				err = a.processAutomation(ctx, now)
				if err == nil {
					err = a.processFeed(ctx, now, downloadICS)
				}
				if err == nil {
					continue
				}
			} else {
				wake = time.After(wait)
			}
		}
		if err != nil && ctx.Err() == nil {
			log.Printf("automation queue: %T", err)
			wake = time.After(time.Minute)
		}
		select {
		case <-ctx.Done():
			return
		case <-wake:
		case <-a.automationChanged:
		}
	}
}

type delivery struct {
	ID         string `json:"id"`
	CalendarID string `json:"calendarId"`
	UserID     string `json:"userId"`
	RuleID     string `json:"ruleId"`
	Name       string `json:"name"`
	At         int64  `json:"at"`
	Trigger    string `json:"trigger"`
	Summary    string `json:"summary"`
	Count      int    `json:"count"`
}

func (a *App) processAutomation(ctx context.Context, now time.Time) error {
	var hook *hookTarget
	var d delivery
	var attempts int
	_, err := transaction(ctx, a.DB, func(tx *sql.Tx) (any, error) {
		var seq, version int64
		var payload []byte
		err := tx.QueryRow(`SELECT seq,user_id,calendar_id,payload,next_at FROM automation_rules
  WHERE enabled=1 AND next_at>0 AND next_at<=? ORDER BY next_at LIMIT 1`, now.Unix()).Scan(&seq, &d.UserID, &d.CalendarID, &payload, &d.At)
		scheduled := err == nil
		if errors.Is(err, sql.ErrNoRows) {
			err = tx.QueryRow(`SELECT r.seq,r.user_id,r.calendar_id,r.payload,l.delivery,l.at,l.summary,l.total,l.attempts,l.version
   FROM automation_log l JOIN automation_rules r ON r.seq=l.rule_seq
   WHERE l.status='pending' AND l.due<=? ORDER BY l.due,l.seq LIMIT 1`, now.Unix()).Scan(
				&seq, &d.UserID, &d.CalendarID, &payload, &d.ID, &d.At, &d.Summary, &d.Count, &attempts, &version)
			if errors.Is(err, sql.ErrNoRows) {
				return nil, nil
			}
		}
		if err != nil {
			return nil, err
		}
		var r automationRule
		if err = json.Unmarshal(payload, &r); err != nil {
			return nil, err
		}
		c, err := automationAccess(tx, d.CalendarID, d.UserID)
		if errors.Is(err, denied) {
			return tx.Exec("DELETE FROM automation_rules WHERE seq=?", seq)
		}
		if err != nil {
			return nil, err
		}
		if scheduled {
			next, err := r.next(now)
			if err != nil {
				return nil, err
			}
			if _, err = tx.Exec("UPDATE automation_rules SET next_at=? WHERE seq=?", next, seq); err != nil {
				return nil, err
			}
			summary, count, err := r.digest(ctx, tx, c, d.UserID, time.Unix(d.At, 0))
			status := "pending"
			if err != nil {
				summary, count, status = "汇总失败，请检查日程数量和时区", 1, "failed"
			}
			if count == 0 {
				return nil, nil
			}
			return tx.Exec(`INSERT INTO automation_log(rule_seq,version,batch,delivery,at,summary,total,due,status)
    VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING`, seq, r.Version, fmt.Sprintf("scheduled-%d", d.At), id("delivery"), d.At, summary, count, now.Unix(), status)
		}
		d.RuleID, d.Name, d.Trigger = r.ID, r.Name, r.Trigger
		if r.Enabled && r.Version == version {
			if r.Destination == "inbox" {
				return tx.Exec("UPDATE automation_log SET status='sent',attempts=1 WHERE delivery=?", d.ID)
			}
			hook = a.destination(d.UserID, r.Destination)
		}
		if hook == nil {
			return tx.Exec("UPDATE automation_log SET status='failed' WHERE delivery=?", d.ID)
		}
		return nil, nil
	})
	if err != nil || hook == nil {
		return err
	}
	// No database transaction is held across the network. An interrupted attempt
	// is replayed with the same ID so the receiver can suppress duplicates.
	data, err := json.Marshal(d)
	if err != nil {
		return err
	}
	status, due := "sent", int64(0)
	if err = hook.send(ctx, d.ID, data); err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		status = "failed"
		if attempts < 4 {
			status = "pending"
			due = now.Unix() + int64(15<<attempts)
		}
	}
	_, err = a.DB.ExecContext(ctx, "UPDATE automation_log SET attempts=attempts+1,status=?,due=? WHERE delivery=? AND status='pending'", status, due, d.ID)
	return err
}
