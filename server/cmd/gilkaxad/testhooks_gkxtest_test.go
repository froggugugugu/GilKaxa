//go:build gkxtest

package main

import (
	"crypto/tls"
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
	if _, mods := testHooks(base, log, []string{"GILKAXA_PUBLIC_HOST=h.example", testClockEnv + "=0"}); len(mods) != 0 {
		t.Fatal("環境変数が無いのに口が付いた")
	}
	// プロセスの環境ではなく、渡された environ だけを見る
	t.Setenv(testClockEnv, "1")
	if _, mods := testHooks(base, log, nil); len(mods) != 0 {
		t.Fatal("渡していない環境変数で口が付いた")
	}
	clock, mods := testHooks(base, log, []string{testClockEnv + "=1"})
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

// 実際の入口(run)から起動する: テスト用ビルドは GILKAXA_TEST_CLOCK=1 で起動でき、口が TLS 越しに応える。
// (以前は config.Load が先に「未知の環境変数」として拒み、テスト用ビルドでも起動できなかった)
func TestTestClockHookStartsFromRun(t *testing.T) {
	post := func(addr string) (int, string) {
		c := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS13}}}
		req, _ := http.NewRequest("POST", "https://"+addr+testClockPath, strings.NewReader(`{"seconds":172800}`))
		req.Header.Set("X-GK-Proto", "2")
		res, err := c.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res.StatusCode, string(b)
	}
	in := start(t, t.TempDir(), testClockEnv+"=1")
	code, body := post(in.addr)
	in.stop()
	if code != 200 || !strings.Contains(body, `"offset_seconds":172800`) {
		t.Fatalf("口が応えない: %d %s", code, body)
	}
	if !strings.Contains(in.log.String(), "時計を進める口が有効です") {
		t.Fatal("口が有効であることの警告がログに無い")
	}
	// 変数が無ければ、テスト用ビルドでも口は無い
	off := start(t, t.TempDir())
	code, body = post(off.addr)
	off.stop()
	if code != 404 {
		t.Fatalf("変数なしで口が応えた: %d %s", code, body)
	}
}
