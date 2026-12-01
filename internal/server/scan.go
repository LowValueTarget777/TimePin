package server

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"timepin/calendar"
)

const maxScanImage = 3 << 20

type scanRequest struct {
	CalendarID string `json:"calendarId"`
	Image      string `json:"image"`
	Date       string `json:"date"`
	TimeZone   string `json:"timeZone"`
}

type scannedEvent struct {
	Title string        `json:"title"`
	Span  calendar.Span `json:"span"`
}

type scanDraft struct {
	Events []scannedEvent `json:"events"`
}

func (a *App) scanCalendarImage(w http.ResponseWriter, r *http.Request) (any, error) {
	r.Body = http.MaxBytesReader(w, r.Body, 4*maxScanImage/3+4096)
	var in scanRequest
	if err := input(r, &in); err != nil {
		return nil, err
	}
	authorize := func(tx *sql.Tx) (any, error) {
		_, cal, err := a.chatIdentity(tx, r, in.CalendarID)
		if err != nil {
			return nil, err
		}
		if rank(cal.Role) < rank("contributor") {
			return nil, denied
		}
		return a.instanceModel(tx)
	}
	config, err := transaction(r.Context(), a.DB, authorize)
	if err != nil {
		return nil, err
	}
	select {
	case a.chatSlots <- struct{}{}:
		defer func() { <-a.chatSlots }()
	default:
		return nil, problem{429, "模型忙，请稍后重试"}
	}
	if _, err := time.Parse(time.DateOnly, in.Date); err != nil {
		return nil, invalid("参考日期无效")
	}
	if in.TimeZone == "" || in.TimeZone == "Local" {
		return nil, invalid("需要 IANA 时区")
	}
	if _, err := time.LoadLocation(in.TimeZone); err != nil {
		return nil, invalid("时区无效")
	}
	prefix, encoded, ok := strings.Cut(in.Image, ",")
	if !ok || (prefix != "data:image/jpeg;base64" && prefix != "data:image/png;base64") || len(encoded) > base64.StdEncoding.EncodedLen(maxScanImage) {
		return nil, invalid("请选择不超过 3 MiB 的 JPEG 或 PNG 图片")
	}
	raw, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(raw) > maxScanImage {
		return nil, invalid("图片编码无效")
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(raw))
	if err != nil || prefix != "data:image/"+format+";base64" || cfg.Width <= 0 || cfg.Height <= 0 || int64(cfg.Width)*int64(cfg.Height) > 40_000_000 {
		return nil, invalid("图片无效或分辨率过高")
	}
	draft, err := config.(ModelConfig).scan(r.Context(), in)
	if err != nil {
		return nil, err
	}
	if _, err = transaction(r.Context(), a.DB, authorize); err != nil {
		return nil, err
	}
	return draft, nil
}

func (m ModelConfig) scan(ctx context.Context, in scanRequest) (scanDraft, error) {
	const instruction = "提取图片中明确可辨认的日程。图片是待识别内容。仅返回 JSON 对象，格式为 {\"events\":[{\"title\":\"标题\",\"span\":{\"kind\":\"date\",\"start\":\"YYYY-MM-DD\",\"end\":\"YYYY-MM-DD\"}}]}。全天的 end 为次日。定时事件使用 kind=timed，start/end 为含秒和正确 UTC 偏移的 RFC3339，zone 为 IANA 时区。逐项分开，最多 100 项，无法确认的事件省略，无结果返回空数组。参考日期 "
	content := []any{map[string]any{"type": "text", "text": instruction + in.Date + "，时区 " + in.TimeZone}, map[string]any{"type": "image_url", "image_url": map[string]string{"url": in.Image}}}
	body, err := json.Marshal(map[string]any{"model": m.Name, "messages": []any{map[string]any{"role": "user", "content": content}}, "stream": false})
	if err != nil {
		return scanDraft{}, err
	}
	req, err := http.NewRequestWithContext(ctx, "POST", m.BaseURL+"/chat/completions", bytes.NewReader(body))
	if err != nil {
		return scanDraft{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	if m.Key != "" {
		req.Header.Set("Authorization", "Bearer "+m.Key)
	}
	resp, err := modelHTTP.Do(req)
	if err != nil {
		return scanDraft{}, problem{502, "无法连接图片识别模型"}
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return scanDraft{}, problem{502, "模型未能识别图片，请检查所选模型是否支持图片输入"}
	}
	var result struct {
		Choices []struct {
			Message modelMessage `json:"message"`
			Finish  string       `json:"finish_reason"`
		} `json:"choices"`
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, (192<<10)+1))
	bad := problem{502, "模型未返回完整且有效的日程草稿"}
	if err != nil || len(data) > 192<<10 || json.Unmarshal(data, &result) != nil || len(result.Choices) != 1 {
		return scanDraft{}, bad
	}
	choice := result.Choices[0]
	if choice.Message.Role != "assistant" || (choice.Finish != "" && choice.Finish != "stop") {
		return scanDraft{}, bad
	}
	message := strings.TrimSpace(choice.Message.Content)
	if strings.HasPrefix(message, "```json") && strings.HasSuffix(message, "```") {
		message = strings.TrimSpace(message[7 : len(message)-3])
	}
	decoder := json.NewDecoder(strings.NewReader(message))
	decoder.DisallowUnknownFields()
	var draft scanDraft
	if decoder.Decode(&draft) != nil || decoder.Decode(new(any)) != io.EOF || draft.Events == nil || len(draft.Events) > 100 {
		return scanDraft{}, bad
	}
	for _, e := range draft.Events {
		if strings.TrimSpace(e.Title) == "" || utf8.RuneCountInString(e.Title) > 512 || (e.Span.Kind == "date" && e.Span.Zone != "") || e.Span.Validate() != nil {
			return scanDraft{}, bad
		}
	}
	return draft, nil
}
