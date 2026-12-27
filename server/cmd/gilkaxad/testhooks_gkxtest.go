//go:build gkxtest

package main

import (
	"encoding/json"
	"log/slog"
	"net/http"
	"slices"
	"sync/atomic"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/store"
)

// テスト用ビルドだけに入る「時計を進める口」(T130。家族リカバリーの 48 時間を結合テストで確かめる)。
// ビルドタグ gkxtest を付けたときだけコンパイルされる。配布するバイナリ(タグなし)には入らない。
// タグ付きのバイナリでも、環境変数 GILKAXA_TEST_CLOCK=1 が無ければ口は付かない。
//
//	POST /v1/test/advance-clock  {"seconds": 172800}  →  {"now": <進めた後の Unix 秒>, "offset_seconds": <累計>}
//
// 認証は無い(テスト用のコンテナだけで使う)。時計は進めるだけで、戻せない。

// testClockEnv は口を有効にする環境変数。testClockPath は口のパス(検査スクリプトがバイナリからこの文字列を探す)。
const (
	testClockEnv  = "GILKAXA_TEST_CLOCK"
	testClockPath = "/v1/test/advance-clock"
	// testClockMaxStep は 1 回に進められる上限(30 日)。
	testClockMaxStep = 30 * 24 * 3600
)

type offsetClock struct {
	base   store.Clock
	offset atomic.Int64 // 秒
}

func (c *offsetClock) Now() time.Time {
	return c.base.Now().Add(time.Duration(c.offset.Load()) * time.Second)
}

// testHookEnvKeys は、設定の読み込み(config.LoadAllowing)で通す変数。テスト用ビルドだけが持つ。
var testHookEnvKeys = []string{testClockEnv}

// testHooks は environ(run に渡された環境変数。プロセスの環境を直接は見ない)に GILKAXA_TEST_CLOCK=1 があるときだけ口を付ける。
func testHooks(clock store.Clock, log *slog.Logger, environ []string) (store.Clock, []api.Module) {
	if !slices.Contains(environ, testClockEnv+"=1") {
		return clock, nil
	}
	log.Warn("テスト用ビルド: 時計を進める口が有効です(本番で使ってはいけません)", "path", testClockPath)
	oc := &offsetClock{base: clock}
	return oc, []api.Module{func(mux *http.ServeMux, _ api.Deps) {
		mux.HandleFunc("POST "+testClockPath, func(w http.ResponseWriter, r *http.Request) {
			body, ok := api.ReadBody(w, r)
			if !ok {
				return
			}
			var req struct {
				Seconds int64 `json:"seconds"`
			}
			if err := json.Unmarshal(body, &req); err != nil || req.Seconds < 1 || req.Seconds > testClockMaxStep {
				api.WriteError(w, http.StatusBadRequest, "bad_request", "seconds must be 1..2592000")
				return
			}
			total := oc.offset.Add(req.Seconds)
			api.WriteJSON(w, http.StatusOK, map[string]any{"now": oc.Now().Unix(), "offset_seconds": total})
		})
	}}
}
