package calendar

import (
	"errors"
	"fmt"
	"slices"
	"time"
)

var ErrSeriesExceptions = errors.New("新规则不能保留原来后续的例外，请先核对这些日期")

// SplitAt cuts a recurring event on an original, live occurrence date. A nil
// past means the split starts on the first occurrence. A nil next removes
// the rest. Moved occurrences retain their original identity in this test.
func (e Event) SplitAt(on string, replacement *Event) (past, next *Event, err error) {
	if e.Repeat == nil {
		return nil, nil, fmt.Errorf("需要重复日程")
	}
	day, err := date(on)
	if err != nil {
		return nil, nil, err
	}
	b, err := e.Span.bounds()
	if err != nil {
		return nil, nil, err
	}
	slot, ok := e.Repeat.slot(b.first, e.Repeat.index(b.first, day))
	if !ok || day.Before(b.first) || !day.Equal(slot) || (e.Repeat.Until != "" && on > e.Repeat.Until) {
		return nil, nil, fmt.Errorf("不是此系列的发生日期")
	}
	if _, ok = e.Span.at(b, day); !ok {
		return nil, nil, fmt.Errorf("该日不存在对应的本地时刻")
	}
	earlier := []Exception{}
	future := []Exception{}
	for _, x := range e.Exceptions {
		switch {
		case x.On < on:
			earlier = append(earlier, x)
		case x.On > on:
			future = append(future, x)
		case x.Cancel:
			return nil, nil, fmt.Errorf("该次日程已取消")
		}
	}
	if day.After(b.first) {
		prior := e
		rule := *e.Repeat
		rule.Until = day.AddDate(0, 0, -1).Format(time.DateOnly)
		prior.Repeat = &rule
		prior.Exceptions = earlier
		past = &prior
	}
	if replacement != nil {
		n := *replacement
		n.preserveLegacyDetails(e)
		n.Exceptions = slices.Clone(replacement.Exceptions)
		if err = n.normalize(); err != nil {
			return nil, nil, err
		}
		for _, x := range future {
			// An explicitly provided edit to the same occurrence wins.
			if !slices.ContainsFunc(n.Exceptions, func(entry Exception) bool { return entry.On == x.On }) {
				n.Exceptions = append(n.Exceptions, x)
			}
		}
		if err = n.normalize(); err != nil {
			return nil, nil, ErrSeriesExceptions
		}
		next = &n
	}
	return past, next, nil
}
