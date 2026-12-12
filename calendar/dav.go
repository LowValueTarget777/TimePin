package calendar

import "time"

// IntersectsUTC matches a complete VEVENT series against a CalDAV time-range.
// Zero endpoints are open. All-day dates use the collection's UTC default.
// Seek to the first possible overlap, even for an unbounded recurring series.
func (e Event) IntersectsUTC(start, end time.Time) bool {
	matches := func(s Span) bool {
		b, err := s.bounds()
		return err == nil && (end.IsZero() || b.start.Before(end)) && (start.IsZero() || b.end.After(start))
	}
	if e.Repeat == nil {
		return matches(e.Span)
	}
	b, err := e.Span.bounds()
	if err != nil || e.Repeat.Interval <= 0 {
		return false
	}
	except := make(map[string]bool, len(e.Exceptions))
	for _, ex := range e.Exceptions {
		if ex.Move != nil && matches(*ex.Move) {
			return true
		}
		except[ex.On] = true
	}
	low := b.first
	if !start.IsZero() {
		low = civil(start.In(b.start.Location())).AddDate(0, 0, -days(b.first, b.last))
	}
	high := civil(end.In(b.start.Location()))
	for i := e.Repeat.index(b.first, low); ; i++ {
		day, exists := e.Repeat.slot(b.first, i)
		if day.Year() > 9999 || (!end.IsZero() && day.After(high)) {
			return false
		}
		on := day.Format(time.DateOnly)
		if e.Repeat.Until != "" && on > e.Repeat.Until {
			return false
		}
		if !exists || except[on] {
			continue
		}
		if span, ok := e.Span.at(b, day); ok && matches(span) {
			return true
		}
	}
}
