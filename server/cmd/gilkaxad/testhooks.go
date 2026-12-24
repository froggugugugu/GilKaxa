//go:build !gkxtest

package main

import (
	"log/slog"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/store"
)

// testHooks は通常のビルドでは何もしない(時計はそのまま、足すルートは無い)。
// テスト用ビルド(ビルドタグ gkxtest。testhooks_gkxtest.go)だけが、時計を進める口を足す。
// 配布するバイナリにその口が入っていないことは scripts/check-testhooks.sh が確かめる。
func testHooks(clock store.Clock, _ *slog.Logger) (store.Clock, []api.Module) { return clock, nil }
