package server

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func webhookTestTarget() hookTarget {
	return hookTarget{ID: "roster", Name: "排班通知", URL: "https://receiver.example.invalid/post",
		Secret: strings.Repeat("xy", 16), Members: []string{"u-1", "u-2"}}
}

func TestWebhookConfig(t *testing.T) {
	if hooks, err := loadHooks(""); err != nil || len(hooks) != 0 {
		t.Fatal("unset file should disable outbound hooks")
	}
	file := filepath.Join(t.TempDir(), "targets.json")
	test := func(raw string, ok bool) {
		t.Helper()
		if err := os.WriteFile(file, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		got, err := loadHooks(file)
		if ok != (err == nil) {
			t.Fatalf("valid=%t, got %v", ok, err)
		}
		if ok && raw != "[]" && (len(got) != 1 || got[0].ID != "roster" || len(got[0].Members) != 2) {
			t.Fatal("target not loaded")
		}
		if err != nil && (strings.Contains(err.Error(), "private-location") || strings.Contains(err.Error(), "xyxy")) {
			t.Fatal("config data exposed in error")
		}
	}
	encode := func(targets ...hookTarget) string {
		b, err := json.Marshal(targets)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	test("[]", true)
	h := webhookTestTarget()
	test(encode(h), true)
	test(encode(h, h), false)
	for _, raw := range []string{"null", "{}", "[] {}", strings.Repeat(" ", hookFileLimit) + "[]",
		strings.Replace(encode(h), "members", "private-location", 1)} {
		test(raw, false)
	}
	for _, url := range []string{"http://127.0.0.1:19101/timepin", "http://[::1]/", "http://10.0.0.1/", "http://adapter:19101/"} {
		h.URL = url
		test(encode(h), true)
	}
	for _, url := range []string{"http://203.0.113.1/", "http://169.254.169.254/", "http://[::ffff:203.0.113.1]/",
		"file:///private-location", "https://private-location@host/", "https://host:70000/", "https://host:0/",
		"https://host/#private-location", "https://", "http://%xx"} {
		h.URL = url
		test(encode(h), false)
	}
	for _, change := range []func(*hookTarget){
		func(h *hookTarget) { h.ID = "inbox" },
		func(h *hookTarget) { h.ID = "!test" },
		func(h *hookTarget) { h.Name = "" },
		func(h *hookTarget) { h.Members = nil },
		func(h *hookTarget) { h.Members = []string{"*"} },
		func(h *hookTarget) { h.Members = []string{"u", "u"} },
		func(h *hookTarget) { h.Secret = strings.Repeat("x", 31) },
	} {
		h = webhookTestTarget()
		change(&h)
		test(encode(h), false)
	}
	for address, allowed := range map[string]bool{
		"127.0.0.1:80": true, "[::1]:80": true, "[fd00::42]:80": true, "172.20.0.20:80": true,
		"0.0.0.0:80": false, "169.254.169.254:80": false, "192.0.2.1:80": false, "[2001:db8::1]:80": false,
		"[::ffff:192.0.2.1]:80": false, "hostname:80": false,
	} {
		if (privateHookDial(t.Context(), "tcp", address, nil) == nil) != allowed {
			t.Errorf("private dial policy %s", address)
		}
	}
}

func TestWebhookSignedPost(t *testing.T) {
	h := webhookTestTarget()
	body := []byte(`{"id":"delivery-123","summary":"夜班\n明天"}`)
	var attempts atomic.Int32
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts.Add(1)
		if r.Method != http.MethodPost || r.Header.Get("Content-Type") != "application/json" || r.Header.Get("Authorization") != "" {
			t.Error("unexpected request envelope")
		}
		raw, err := io.ReadAll(r.Body)
		if err != nil || string(raw) != string(body) {
			t.Error("body changed")
		}
		stamp := r.Header.Get("X-TimePin-Timestamp")
		sec, err := strconv.ParseInt(stamp, 10, 64)
		if err != nil || time.Since(time.Unix(sec, 0)).Abs() > time.Minute {
			t.Error("timestamp out of range")
		}
		mac := hmac.New(sha256.New, []byte(h.Secret))
		mac.Write([]byte(stamp + ".delivery-123." + string(raw)))
		if r.Header.Get("X-TimePin-Delivery") != "delivery-123" ||
			r.Header.Get("X-TimePin-Signature") != "sha256="+hex.EncodeToString(mac.Sum(nil)) {
			t.Error("bad webhook signature")
		}
		switch r.URL.Path {
		case "/ok":
			w.WriteHeader(http.StatusNoContent)
		case "/redirect":
			http.Redirect(w, r, "/ok", http.StatusTemporaryRedirect)
		case "/large":
			io.WriteString(w, strings.Repeat("x", hookResponseLimit+1))
		case "/error":
			http.Error(w, "private-location", http.StatusBadGateway)
		default:
			t.Error("unexpected receiver path")
		}
	}))
	defer receiver.Close()
	for _, path := range []string{"/ok", "/redirect", "/large", "/error"} {
		h.URL = receiver.URL + path + "?opaque=private-location"
		err := h.send(t.Context(), "delivery-123", body)
		if (err == nil) != (path == "/ok") {
			t.Errorf("unexpected outcome for %s", path)
		}
		if err != nil && (strings.Contains(err.Error(), "private-location") || strings.Contains(err.Error(), receiver.URL)) {
			t.Error("URL or receiver data leaked")
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := h.send(ctx, "delivery-123", body); err == nil || strings.Contains(err.Error(), "private-location") {
		t.Error("cancellation not handled safely")
	}
	if h.send(t.Context(), "unsafe\nheader", body) == nil {
		t.Error("unsafe delivery ID accepted")
	}
	if attempts.Load() != 4 {
		t.Error("redirect followed or extra request sent")
	}
}

// Optional cross-language check. Both endpoints stay on loopback. The Python
// adapter gets a counting function instead of credentials or a real IM client.
func TestWebhookPythonRelay(t *testing.T) {
	python := os.Getenv("TIMEPIN_TEST_PYTHON")
	if python == "" {
		t.Skip("set TIMEPIN_TEST_PYTHON to the absolute path of a local Python 3.9+ binary")
	}
	if !filepath.IsAbs(python) {
		t.Fatal("TIMEPIN_TEST_PYTHON must be an absolute path")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	const script = `
import sys
sys.path.insert(0, "examples/astrbot")
from timepin_webhook import Handler, HTTPServer, Receiver
messages = []
def count(text):
    messages.append(text)
    return True
with HTTPServer(("127.0.0.1", 0), Handler) as server:
    server.receiver = Receiver("xy"*16, "m", "c", "r", sys.argv[1], count)
    print(server.server_port, flush=True)
    server.handle_request()
    server.handle_request()
assert len(messages) == 1 and messages[0].endswith("night")
`
	cmd := exec.CommandContext(ctx, python, "-I", "-B", "-c", script, filepath.Join(t.TempDir(), "relay.sqlite"))
	cmd.Dir = filepath.Join("..", "..")
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err = cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if cmd.ProcessState == nil {
			cancel()
			_ = cmd.Wait()
		}
	}()
	line, err := bufio.NewReader(out).ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.ParseUint(strings.TrimSpace(line), 10, 16)
	if err != nil || port == 0 {
		t.Fatal("could not bind test receiver")
	}
	h := webhookTestTarget()
	h.URL = fmt.Sprintf("http://127.0.0.1:%d/timepin", port)
	data := []byte(`{"id":"d","calendarId":"c","userId":"m","ruleId":"r","name":"明日","at":1,"trigger":"tomorrow","summary":"night","count":1}`)
	for range 2 {
		if err = h.send(ctx, "d", data); err != nil {
			t.Fatal(err)
		}
	}
	if err = cmd.Wait(); err != nil {
		t.Fatal(err)
	}
}
