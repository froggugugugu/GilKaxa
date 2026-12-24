//go:build gkxtest

package main

import (
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/store"
)

// テスト用ビルド: 環境変数があるときだけ口が付き、時計を進められる(戻せない)。
func TestTestClockHook(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	base := store.ClockFunc(func() time.Time { return time.Unix(1_800_000_000, 0) })
	if _, mods := testHooks(base, log); len(mods) != 0 {
		t.Fatal("環境変数が無いのに口が付いた")
	}
	t.Setenv(testClockEnv, "1")
	clock, mods := testHooks(base, log)
	if len(mods) != 1 {
		t.Fatalf("modules = %d", len(mods))
	}
	h := api.NewRouter(api.Deps{Proto: 2, MinProto: 1}, mods...)
	post := func(body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", testClockPath, strings.NewReader(body))
		req.Header.Set("X-GK-Proto", "2")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}
	for _, bad := range []string{`{}`, `{"seconds":0}`, `{"seconds":-5}`, `{"seconds":2592001}`, `x`} {
		if rec := post(bad); rec.Code != http.StatusBadRequest {
			t.Fatalf("%s: %d", bad, rec.Code)
		}
	}
	if rec := post(`{"seconds":172800}`); rec.Code != 200 || !strings.Contains(rec.Body.String(), `"now":1800172800`) {
		t.Fatalf("進める: %d %s", rec.Code, rec.Body.String())
	}
	if got := clock.Now().Unix(); got != 1_800_172_800 {
		t.Fatalf("now = %d", got)
	}
	post(`{"seconds":10}`)
	if got := clock.Now().Unix(); got != 1_800_172_810 {
		t.Fatalf("累計 now = %d", got)
	}
}
