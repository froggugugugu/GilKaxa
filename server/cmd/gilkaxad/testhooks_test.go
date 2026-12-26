//go:build !gkxtest

package main

import (
	"io"
	"log/slog"
	"os"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

type fixedClock struct{}

func (*fixedClock) Now() time.Time { return time.Unix(1_800_000_000, 0) }

// 通常のビルドには、時計を進める口が無い(時計はそのまま・足すルートなし)。環境変数を付けても変わらない。
func TestNoTestHooksInDefaultBuild(t *testing.T) {
	t.Setenv("GILKAXA_TEST_CLOCK", "1")
	base := &fixedClock{}
	clock, mods := testHooks(base, slog.New(slog.NewTextHandler(io.Discard, nil)), []string{"GILKAXA_TEST_CLOCK=1"})
	if clock != store.Clock(base) || len(mods) != 0 || len(testHookEnvKeys) != 0 {
		t.Fatalf("通常のビルドにテスト用の口が入っている: modules = %d", len(mods))
	}
}

// 通常のビルドは、GILKAXA_TEST_CLOCK を未知の環境変数として起動を拒む(実際の入口 run を通して確かめる)。
func TestDefaultBuildRefusesTestClockEnv(t *testing.T) {
	err := runMustFail(t, "未知の環境変数 GILKAXA_TEST_CLOCK", "GILKAXA_TEST_CLOCK=1")
	if err == nil {
		t.Fatal("起動してしまった")
	}
}

// 口の実装は、ビルドタグ gkxtest のファイルにだけ書く(タグなしのファイルに口のパスが紛れ込んでいない)。
func TestTestClockOnlyInTaggedFile(t *testing.T) {
	entries, err := os.ReadDir(".")
	if err != nil {
		t.Fatal(err)
	}
	tagged := 0
	for _, e := range entries {
		name := e.Name()
		if !strings.HasSuffix(name, ".go") || strings.HasSuffix(name, "_test.go") {
			continue
		}
		raw, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		src := string(raw)
		if !strings.Contains(src, "advance-clock") {
			continue
		}
		if !strings.HasPrefix(src, "//go:build gkxtest\n") {
			t.Errorf("%s: ビルドタグ gkxtest の無いファイルに時計を進める口がある", name)
		}
		tagged++
	}
	if tagged != 1 {
		t.Errorf("時計を進める口のファイルが %d 個(期待 1)", tagged)
	}
}
