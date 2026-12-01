package server

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"image"
	"image/png"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
)

func TestImageScanIsAuthorizedPreview(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "scan.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var modelCalls atomic.Int32
	const draft = `{"events":[{"title":"夜班","span":{"kind":"timed","start":"2026-12-01T21:00:00+08:00","end":"2026-12-02T06:00:00+08:00","zone":"Asia/Shanghai"}}]}`
	var reply atomic.Value
	reply.Store(draft)
	vision := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		modelCalls.Add(1)
		var call struct {
			Messages []struct{ Content []json.RawMessage }
		}
		if json.NewDecoder(r.Body).Decode(&call) != nil || len(call.Messages) != 1 || len(call.Messages[0].Content) != 2 || !bytes.Contains(call.Messages[0].Content[1], []byte("data:image/png;base64,")) {
			t.Error("missing selected image")
		}
		json.NewEncoder(w).Encode(obj{"choices": []any{obj{"message": obj{"role": "assistant", "content": reply.Load()}}}})
	}))
	defer vision.Close()
	app := NewApp(db, true, false)
	app.Model = ModelConfig{BaseURL: vision.URL, Name: "vision-test", active: true}
	service := httptest.NewServer(app.Handler())
	defer service.Close()
	h := apiTest{service.URL, t}
	owner, other := newClient(), newClient()
	for name, client := range map[string]*http.Client{"owner": owner, "guest": other} {
		h.send(client, "register", obj{"name": name, "password": "scan-fixture-only"}, 200)
	}
	cal := h.send(owner, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"]
	var photo bytes.Buffer
	if err := png.Encode(&photo, image.NewRGBA(image.Rect(0, 0, 4, 4))); err != nil {
		t.Fatal(err)
	}
	payload := obj{"calendarId": cal, "image": "data:image/png;base64," + base64.StdEncoding.EncodeToString(photo.Bytes()), "date": "2026-12-01", "timeZone": "Asia/Shanghai"}
	h.send(newClient(), "ai/scan", payload, 401)
	h.manage(owner, "calendar.grant", obj{"target": cal, "subjectKind": "user", "subject": "guest", "role": "reader"}, 200)
	h.send(other, "ai/scan", payload, 403)
	if modelCalls.Load() != 0 {
		t.Fatal("read-only member consumed a model call")
	}
	got := h.send(owner, "ai/scan", payload, 200)
	if len(got["events"].([]any)) != 1 {
		t.Fatal("missing draft")
	}
	var count int
	if err := db.QueryRow("SELECT count(*) FROM events WHERE calendar_id=?", cal).Scan(&count); err != nil || count != 0 {
		t.Fatalf("scan wrote calendar: %d %v", count, err)
	}
	reply.Store(`{"events":[{"title":"日期错误","span":{"kind":"date","start":"2026-02-31","end":"2026-03-04"}}]}`)
	h.send(owner, "ai/scan", payload, 502)
	payload["image"] = "data:image/png;base64,dGVzdA=="
	h.send(owner, "ai/scan", payload, 400)
	if modelCalls.Load() != 2 {
		t.Fatal("invalid image reached model")
	}
}
