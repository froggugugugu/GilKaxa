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
func testHooks(clock store.Clock, _ *slog.Logger, _ []string) (store.Clock, []api.Module) {
	return clock, nil
}

// testHookEnvKeys は、設定の読み込みで通すテスト用の環境変数。通常のビルドでは無い
// (GILKAXA_TEST_CLOCK を付けると、未知の環境変数として起動しない)。
var testHookEnvKeys []string
