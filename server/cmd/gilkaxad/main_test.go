package main

import (
	"bytes"
	"context"
	"strings"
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
