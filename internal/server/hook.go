package server

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

// Targets come only from the deployment file. Member-facing APIs project ID/Name.
type hookTarget struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	URL     string   `json:"url"`
	Secret  string   `json:"secret"`
	Members []string `json:"members"`
}

const (
	hookFileLimit     = 1 << 20
	hookResponseLimit = 8 << 10
	hookTimeout       = 8 * time.Second
)

var hookIdentifier = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)

func loadHooks(file string) ([]hookTarget, error) {
	if file == "" {
		return nil, nil
	}
	f, err := os.Open(file)
	if err != nil {
		return nil, errors.New("无法打开 Webhook 配置文件")
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, hookFileLimit+1))
	if err != nil || len(raw) > hookFileLimit || !utf8.Valid(raw) {
		return nil, errors.New("Webhook 配置不可读或超过 1 MiB")
	}
	var hooks []hookTarget
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if dec.Decode(&hooks) != nil || hooks == nil || dec.Decode(new(any)) != io.EOF {
		return nil, errors.New("Webhook 配置需要有效的 JSON 数组")
	}
	ids := make(map[string]bool)
	for i, h := range hooks {
		if !hookIdentifier.MatchString(h.ID) || h.ID == "inbox" || ids[h.ID] || !validName(h.Name) {
			return nil, fmt.Errorf("Webhook 第 %d 项名称或编号无效或重复", i+1)
		}
		ids[h.ID] = true
		if len(h.Secret) < 32 || strings.TrimSpace(h.Secret) != h.Secret || strings.ContainsAny(h.Secret, "\r\n\x00") {
			return nil, fmt.Errorf("Webhook 第 %d 项密钥至少需要 32 字节", i+1)
		}
		if _, err := hookEndpoint(h.URL); err != nil {
			return nil, fmt.Errorf("Webhook 第 %d 项地址无效", i+1)
		}
		if len(h.Members) == 0 {
			return nil, fmt.Errorf("Webhook 第 %d 项需要指定成员", i+1)
		}
		members := make(map[string]bool)
		for _, member := range h.Members {
			if !hookIdentifier.MatchString(member) || members[member] {
				return nil, fmt.Errorf("Webhook 第 %d 项成员编号无效或重复", i+1)
			}
			members[member] = true
		}
	}
	return hooks, nil
}

func hookEndpoint(raw string) (*url.URL, error) {
	u, err := url.Parse(raw)
	invalid := errors.New("Webhook 地址无效")
	if err != nil || u.Opaque != "" || u.User != nil || u.Hostname() == "" ||
		strings.Contains(raw, "#") || strings.Contains(u.Hostname(), "%") ||
		strings.HasSuffix(u.Host, ":") || (u.Scheme != "http" && u.Scheme != "https") {
		return nil, invalid
	}
	if u.Port() != "" {
		port, err := strconv.ParseUint(u.Port(), 10, 16)
		if err != nil || port == 0 {
			return nil, invalid
		}
	}
	if ip := net.ParseIP(u.Hostname()); u.Scheme == "http" && ip != nil && !privateHookIP(ip) {
		return nil, invalid
	}
	return u, nil
}

func privateHookIP(ip net.IP) bool {
	return ip.IsPrivate() || ip.IsLoopback()
}

// ControlContext receives the numeric address for each connection attempt,
// including retries after DNS changes. Never trust a hostname or proxy for HTTP.
func privateHookDial(_ context.Context, _, address string, _ syscall.RawConn) error {
	host, _, err := net.SplitHostPort(address)
	if err != nil || !privateHookIP(net.ParseIP(host)) {
		return errors.New("Webhook 明文连接仅允许私网地址")
	}
	return nil
}

func (h hookTarget) send(ctx context.Context, deliveryID string, body []byte) error {
	u, err := hookEndpoint(h.URL)
	if err != nil || !hookIdentifier.MatchString(deliveryID) || len(h.Secret) < 32 {
		return errors.New("Webhook 投递参数无效")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, h.URL, bytes.NewReader(body))
	if err != nil {
		return errors.New("Webhook 请求创建失败")
	}
	timestamp := strconv.FormatInt(time.Now().Unix(), 10)
	mac := hmac.New(sha256.New, []byte(h.Secret))
	io.WriteString(mac, timestamp+"."+deliveryID+".")
	mac.Write(body)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-TimePin-Timestamp", timestamp)
	req.Header.Set("X-TimePin-Delivery", deliveryID)
	req.Header.Set("X-TimePin-Signature", "sha256="+hex.EncodeToString(mac.Sum(nil)))

	dialer := &net.Dialer{Timeout: 4 * time.Second}
	if u.Scheme == "http" {
		dialer.ControlContext = privateHookDial
	}
	client := http.Client{
		Timeout:       hookTimeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Transport: &http.Transport{
			DialContext: dialer.DialContext, DisableCompression: true, DisableKeepAlives: true,
			MaxResponseHeaderBytes: 16 << 10, TLSHandshakeTimeout: 4 * time.Second,
		},
	}
	res, err := client.Do(req)
	if err != nil {
		// net/http errors may contain query credentials and internal host names.
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return errors.New("Webhook 连接失败或超时")
	}
	defer res.Body.Close()
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		return fmt.Errorf("Webhook HTTP %d", res.StatusCode)
	}
	n, err := io.Copy(io.Discard, io.LimitReader(res.Body, hookResponseLimit+1))
	if err != nil || n > hookResponseLimit {
		return errors.New("Webhook 回执无效或超过 8 KiB")
	}
	return nil
}
