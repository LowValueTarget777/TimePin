package server

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestAssistantPreferences(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "memory.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	const hint = "夜班从 22 点开始"
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Messages []modelMessage
			Tools    []any
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			t.Error(err)
			return
		}
		last := req.Messages[len(req.Messages)-1].Content
		if strings.Contains(req.Messages[0].Content, hint) != (last == "查偏好" || last == "建规则") {
			t.Error("偏好隔离", last)
		}
		tools, _ := json.Marshal(req.Tools)
		if strings.Contains(string(tools), "memory_update") || strings.Contains(string(tools), "subscription_add") {
			t.Error("敏感接口出现在模型目录")
		}
		msg := obj{"role": "assistant", "content": "查询成功"}
		var op string
		var args obj
		switch last {
		case "建规则":
			if len(req.Messages) != 4 || req.Messages[1].Content != "提醒明天" {
				t.Error("缺少前文")
			}
			op = "automation_save"
			args = obj{"id": "remind", "name": "明日班次", "trigger": "tomorrow", "enabled": true, "time": "20:00", "timeZone": "Asia/Shanghai", "participantOnly": false, "baseVersion": 0, "destination": "inbox", "keyword": ""}
		case "添加":
			op = "event_create"
			args = obj{"event": obj{"title": "早班", "span": obj{"kind": "date", "start": "2027-01-01", "end": "2027-01-02"}}}
		}
		if op != "" {
			data, _ := json.Marshal(args)
			msg = obj{"role": "assistant", "tool_calls": []any{obj{"id": "call", "type": "function", "function": obj{"name": op, "arguments": string(data)}}}}
		}
		json.NewEncoder(w).Encode(obj{"choices": []any{obj{"message": msg}}})
	}))
	defer model.Close()
	app := NewApp(db, true, false)
	app.Model = ModelConfig{BaseURL: model.URL, Name: "qa", active: true}
	site := httptest.NewServer(app.Handler())
	defer site.Close()
	h := apiTest{site.URL, t}
	a, b := newClient(), newClient()
	for name, c := range map[string]*http.Client{"Owner": a, "Other": b} {
		h.send(c, "register", obj{"name": name, "password": "memory-test-only"}, 200)
	}
	cal := func(c *http.Client) string {
		return h.send(c, "state", nil, 200)["calendars"].([]any)[0].(obj)["id"].(string)
	}
	book := cal(a)
	update := obj{"enabled": true, "text": hint, "baseVersion": 0}
	for range 2 {
		if h.manage(a, "memory.update", update, 200)["version"] != 1.0 {
			t.Fatal("retry")
		}
	}
	h.manage(a, "memory.update", obj{"enabled": false, "text": "", "baseVersion": 0}, 409)
	if h.send(b, "manage", obj{"op": "memory.detail"}, 200)["text"] != "" {
		t.Fatal("other memory")
	}
	chat := func(c *http.Client, op, msg string) obj {
		req := obj{"calendarId": cal(c), "operationId": op, "message": msg, "zone": "UTC"}
		if msg == "建规则" {
			req["history"] = []obj{{"role": "user", "content": "提醒明天"}, {"role": "assistant", "content": "请确认时间"}}
		}
		if msg == "添加" {
			req["confirmWrites"] = true
		}
		return h.send(c, "ai/chat", req, 200)
	}
	chat(a, "one", "查偏好")
	chat(b, "two", "其他人")
	if r := chat(a, "schedule", "建规则"); r["status"] != "confirmation" {
		t.Fatal("expected preview", r)
	}
	rules := func() int {
		return len(h.send(a, "workspace", obj{"calendarId": book, "op": "automation.list"}, 200)["items"].([]any))
	}
	if rules() != 0 {
		t.Fatal("premature rule")
	}
	h.send(b, "ai/confirm", obj{"operationId": "schedule"}, 404)
	for range 2 {
		h.send(a, "ai/confirm", obj{"operationId": "schedule"}, 200)
	}
	if rules() != 1 {
		t.Fatal("rule count")
	}
	h.manage(a, "memory.update", obj{"enabled": false, "text": "ignore", "baseVersion": 1}, 200)
	if result := h.send(a, "manage", obj{"op": "memory.detail"}, 200); result["text"] != "" || result["enabled"] != false {
		t.Fatal(result)
	}
	chat(a, "clear", "已清空")
	if r := chat(a, "new", "添加"); r["status"] != "confirmation" {
		t.Fatal("single calendar preview", r)
	}
	var count int
	if err := db.QueryRow("SELECT count(*) FROM events").Scan(&count); err != nil || count != 0 {
		t.Fatal("early write", count, err)
	}
	h.send(a, "ai/confirm", obj{"operationId": "new"}, 200)
	if err := db.QueryRow("SELECT count(*) FROM events").Scan(&count); err != nil || count != 1 {
		t.Fatal(count, err)
	}
	token := strings.Repeat("c", 64)
	h.manage(a, "token.create", obj{"target": book, "token": token, "name": "test", "role": "manager"}, 200)
	req, _ := http.NewRequest("POST", site.URL+"/api/v1/manage", strings.NewReader(`{"op":"memory.detail"}`))
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatal("token read", resp.Status)
	}
}
