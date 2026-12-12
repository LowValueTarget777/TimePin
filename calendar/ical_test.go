package calendar

import (
	"reflect"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestICSCodec(t *testing.T) {
	n := 1
	items := []ICSEntry{
		{"timed", Event{Title: strings.Repeat("团队,会议;\\\n", 18), Location: "上海", Color: "#00FF00", Span: Span{"timed", "2026-03-02T19:00:00-05:00", "2026-03-02T20:00:00-05:00", "America/New_York"}, Repeat: &Repeat{Frequency: "monthly", Interval: 1, WeekOrdinal: &n, Until: "2026-12-31"}, Exceptions: []Exception{{On: "2026-04-06", Cancel: true}, {On: "2026-05-04", Move: &Span{"timed", "2026-05-05T19:00:00-04:00", "2026-05-05T20:00:00-04:00", "America/New_York"}}}}},
		{"holiday", Event{Title: "假期", Span: Span{"date", "2026-12-30", "2027-01-02", ""}, Pinned: true, Notes: "a,b\nc;d"}},
	}
	text, err := EncodeICS(items)
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range strings.Split(text, "\r\n") {
		if len(line) > 75 || !utf8.ValidString(line) {
			t.Fatal("fold", line)
		}
	}
	out, err := ParseICS(text, "Asia/Shanghai")
	if err != nil || !reflect.DeepEqual(items, out) {
		t.Fatal(err, out)
	}
	src := "BEGIN:VCALENDAR\nVERSION:2.0\nBEGIN:VEVENT\nUID:u\nDTSTART:20260301T230000Z\nDTEND:20260302T010000Z\nRRULE:FREQ=WEEKLY;COUNT=3;BYDAY=SU\nEND:VEVENT\nEND:VCALENDAR"
	result, err := ParseICS(src, "UTC")
	if err != nil || result[0].Event.Repeat.Until != "2026-03-15" {
		t.Fatal(result, err)
	}
	for _, bad := range []string{"BYDAY=MO,WE", "BYDAY=2SU", "UNTIL=20260531", "BYHOUR=2", "INTERVAL=0"} {
		if _, err := ParseICS(strings.Replace(src, "BYDAY=SU", bad, 1), "UTC"); err == nil {
			t.Fatal("lossy rule", bad)
		}
	}
}
