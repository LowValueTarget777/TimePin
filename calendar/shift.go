package calendar

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"time"
)

type Shift struct {
	Kind         string `json:"kind"`
	Start        string `json:"start,omitempty"`
	End          string `json:"end,omitempty"`
	Zone         string `json:"zone,omitempty"`
	BreakMinutes int    `json:"breakMinutes,omitempty"`
}

// Distinguish an explicit zero-minute break from a rest day on the wire.
func (s Shift) MarshalJSON() ([]byte, error) {
	if s.Kind == "rest" {
		return []byte(`{"kind":"rest"}`), nil
	}
	type alias Shift
	return json.Marshal(struct {
		alias
		BreakMinutes int `json:"breakMinutes"`
	}{alias(s), s.BreakMinutes})
}

func singleDay(span Span) bool {
	if span.Kind != "date" {
		return false
	}
	d, err := date(span.Start)
	return err == nil && d.AddDate(0, 0, 1).Format(time.DateOnly) == span.End
}

// Minutes uses elapsed time, including DST changes, assigning overnight work to its start day.
func (s Shift) Minutes(day string) (int, error) {
	if s.Kind == "rest" {
		return 0, nil
	}
	a, b, err := s.Bounds(day)
	if err != nil {
		return 0, err
	}
	return max(0, int(b.Sub(a)/time.Minute)-s.BreakMinutes), nil
}

// Bounds returns the full work interval, including breaks with no fixed placement.
// The calendar day denotes the day the shift begins in its own time zone.
func (s Shift) Bounds(day string) (time.Time, time.Time, error) {
	loc, err := location(s.Zone)
	if err != nil {
		return time.Time{}, time.Time{}, err
	}
	d, err := date(day)
	if err != nil {
		return time.Time{}, time.Time{}, err
	}
	if s.Kind != "work" || s.Start == s.End || s.BreakMinutes < 0 {
		return time.Time{}, time.Time{}, fmt.Errorf("invalid shift")
	}
	start, err := time.Parse("15:04", s.Start)
	if err != nil {
		return time.Time{}, time.Time{}, err
	}
	end, err := time.Parse("15:04", s.End)
	if err != nil {
		return time.Time{}, time.Time{}, err
	}
	nominal := (int(end.Sub(start)/time.Minute) + 1440) % 1440
	if nominal <= s.BreakMinutes {
		return time.Time{}, time.Time{}, fmt.Errorf("break must be shorter than the shift")
	}
	a := shiftWall(d, start, loc)
	if s.End < s.Start {
		d = d.AddDate(0, 0, 1)
	}
	b := shiftWall(d, end, loc)
	return a, b, nil
}

// Like LocalDateTime.atZone, use the earlier instant in a fold and
// advance a nonexistent wall time by the size of a spring-forward gap.
func shiftWall(day, clock time.Time, loc *time.Location) time.Time {
	wall := day.Add(time.Duration(clock.Hour()*60+clock.Minute()) * time.Minute)
	_, old := wall.Add(-24 * time.Hour).In(loc).Zone()
	_, next := wall.Add(24 * time.Hour).In(loc).Zone()
	a := wall.Add(-time.Duration(old) * time.Second).In(loc)
	if _, actual := a.Zone(); actual == old {
		return a
	}
	b := wall.Add(-time.Duration(next) * time.Second).In(loc)
	if _, actual := b.Zone(); actual == next {
		return b
	}
	return a
}

// ShiftOccurrences uses the same recurrence and exception engine as event.query.
// Calendar authorization is checked by the workspace before entering this read.
func ShiftOccurrences(ctx context.Context, tx *sql.Tx, info Calendar, w Window) ([]Occurrence, error) {
	if _, err := w.parse(); err != nil {
		return nil, err
	}
	rows, err := tx.QueryContext(ctx, windowCandidates+" AND json_type(CAST(record AS TEXT),'$.event.shift')='object'", info.ID, w.Start, w.End)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	r, err := queryRows(rows, w, info.Color)
	if err != nil {
		return nil, err
	}
	if r.Occurrences == nil {
		return nil, fmt.Errorf("too many shifts in this interval")
	}
	return *r.Occurrences, nil
}
