package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRunStopsOnContextCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	var out bytes.Buffer
	done := make(chan error, 1)
	go func() {
		done <- run(ctx, []string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_LISTEN_ADDR=127.0.0.1:0", "TS_AUTHKEY=tskey-SECRET"}, &out)
	}()
	time.Sleep(200 * time.Millisecond)
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("正常終了のはずが %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("停止しない")
	}
	if strings.Contains(out.String(), "SECRET") {
		t.Fatal("ログに秘密値")
	}
}

func TestRunFailsOnBadConfig(t *testing.T) {
	err := run(context.Background(), []string{}, &bytes.Buffer{})
	if err == nil || !strings.Contains(err.Error(), "GILKAXA_PUBLIC_HOST") {
		t.Fatalf("設定エラーになるべき: %v", err)
	}
}

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

func TestRunServesHello(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	out := &syncBuf{}
	done := make(chan error, 1)
	go func() {
		done <- run(ctx, []string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_LISTEN_ADDR=127.0.0.1:0"}, out)
	}()
	defer func() { cancel(); <-done }()
	var addr string
	for i := 0; i < 100 && addr == ""; i++ {
		time.Sleep(50 * time.Millisecond)
		for _, line := range strings.Split(out.String(), "\n") {
			var m struct {
				Msg  string `json:"msg"`
				Addr string `json:"addr"`
			}
			if json.Unmarshal([]byte(line), &m) == nil && m.Msg == "待受を開始しました" {
				addr = m.Addr
			}
		}
	}
	if addr == "" {
		t.Fatal("待受アドレスがログに出ない")
	}
	resp, err := http.Get("http://" + addr + "/v1/hello")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var h map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&h); err != nil || resp.StatusCode != 200 || h["proto"] != 1.0 {
		t.Fatalf("hello: %d %v %v", resp.StatusCode, h, err)
	}
	resp2, err := http.Get("http://" + addr + "/")
	if err != nil {
		t.Fatal(err)
	}
	resp2.Body.Close()
	if resp2.StatusCode != 404 || resp2.Header.Get("Content-Type") != "application/json" {
		t.Fatalf("未知パス: %d %s", resp2.StatusCode, resp2.Header.Get("Content-Type"))
	}
}
