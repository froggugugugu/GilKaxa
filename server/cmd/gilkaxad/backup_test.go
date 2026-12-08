package main

import (
	"bytes"
	"context"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

func openTestStore(t *testing.T, clk store.Clock) *store.Store {
	t.Helper()
	ctx := context.Background()
	dataDir := t.TempDir()
	if _, _, err := ops.LoadOrCreateCert(dataDir, "192.0.2.10", time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, err := ops.LoadOrCreateServerSecret(dataDir); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(ctx, filepath.Join(dataDir, "gilkaxa.db"), store.Options{Clock: clk})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	if _, err := ops.EnsureServerID(ctx, st, 1); err != nil {
		t.Fatal(err)
	}
	return st
}

func TestBackupLoopLogsOnceWithoutRecipient(t *testing.T) {
	clk := store.SystemClock
	st := openTestStore(t, clk)
	var buf bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&buf, nil))
	dir := filepath.Join(t.TempDir(), "b")
	done := make(chan struct{})
	go func() {
		defer close(done)
		backupLoop(context.Background(), st, clk, log, ops.BackupConfig{Dir: dir}, time.Millisecond, time.Hour)
	}()
	select {
	case <-done: // 未設定なら即戻る
	case <-time.After(5 * time.Second):
		t.Fatal("age_recipient 未設定なのにループが続いている")
	}
	if n := strings.Count(buf.String(), "age_recipient が未設定"); n != 1 {
		t.Fatalf("ログは 1 回だけのはず: %d 回\n%s", n, buf.String())
	}
	if _, err := os.Stat(dir); err == nil {
		t.Fatal("未設定なのにバックアップ先ができた")
	}
}

func TestBackupLoopRunsDailyAndStops(t *testing.T) {
	st := openTestStore(t, store.SystemClock)
	id, _ := age.GenerateX25519Identity()
	if err := syncAgeRecipient(context.Background(), st, config.Config{AgeRecipient: id.Recipient().String()}); err != nil {
		t.Fatal(err)
	}
	if err := syncAgeRecipient(context.Background(), st, config.Config{AgeRecipient: "bogus"}); err == nil {
		t.Fatal("不正な公開鍵を受け付けた")
	}
	dir := filepath.Join(t.TempDir(), "b")
	// 時計を 1 日ずつ進める(注入時計)
	var now atomicTime
	now.set(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC))
	clk := store.ClockFunc(now.get)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		backupLoop(ctx, st, clk, slog.New(slog.NewJSONHandler(&bytes.Buffer{}, nil)),
			ops.BackupConfig{Dir: dir, Retention: ops.RetentionConfig{Daily: 7, Weekly: 4}}, 20*time.Millisecond, time.Hour)
	}()
	deadline := time.Now().Add(10 * time.Second)
	for {
		ents, _ := os.ReadDir(dir)
		if len(ents) >= 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("バックアップが作られない")
		}
		time.Sleep(10 * time.Millisecond)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("ctx の終了で止まらない")
	}
}

func TestBackupDelay(t *testing.T) {
	dir := t.TempDir()
	now := time.Date(2026, 6, 2, 0, 0, 0, 0, time.UTC)
	if d := backupDelay(dir, now, 24*time.Hour); d != 0 {
		t.Fatalf("バックアップが無ければ 0: %v", d)
	}
	_ = os.WriteFile(filepath.Join(dir, ops.BackupName(now.Add(-6*time.Hour))), nil, 0o600)
	if d := backupDelay(dir, now, 24*time.Hour); d != 18*time.Hour {
		t.Fatalf("残りは 18h: %v", d)
	}
	_ = os.WriteFile(filepath.Join(dir, ops.BackupName(now.Add(-30*time.Hour))), nil, 0o600)
	_ = os.Remove(filepath.Join(dir, ops.BackupName(now.Add(-6*time.Hour))))
	if d := backupDelay(dir, now, 24*time.Hour); d != 0 {
		t.Fatalf("24h 超過なら 0: %v", d)
	}
}

type atomicTime struct{ v atomic.Int64 }

func (a *atomicTime) set(t time.Time) { a.v.Store(t.Unix()) }
func (a *atomicTime) get() time.Time  { return time.Unix(a.v.Load(), 0).UTC() }

// 失敗したら日次(interval)ではなく retry の間隔で再試行する。interval は長く、retry は短くして区別する。
func TestBackupLoopRetriesSoonAfterFailure(t *testing.T) {
	st := openTestStore(t, store.SystemClock)
	id, _ := age.GenerateX25519Identity()
	if err := syncAgeRecipient(context.Background(), st, config.Config{AgeRecipient: id.Recipient().String()}); err != nil {
		t.Fatal(err)
	}
	// 保存先がファイルなので MkdirAll が失敗する
	blocker := filepath.Join(t.TempDir(), "file")
	if err := os.WriteFile(blocker, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	logs := &syncBuf{}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		backupLoop(ctx, st, store.SystemClock, slog.New(slog.NewJSONHandler(logs, nil)),
			ops.BackupConfig{Dir: filepath.Join(blocker, "b")}, 24*time.Hour, 20*time.Millisecond)
	}()
	deadline := time.Now().Add(5 * time.Second)
	for strings.Count(logs.String(), "バックアップに失敗") < 3 {
		if time.Now().After(deadline) {
			t.Fatalf("retry 間隔で再試行されない: %s", logs.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("ctx の終了で止まらない")
	}
}

// 起動時の run が、前回の異常終了で残った .tmp-*(平文)を消す。
func TestRunCleansStaleBackupTemp(t *testing.T) {
	dataDir := t.TempDir()
	stale := filepath.Join(dataDir, "backups", ".tmp-crashed")
	if err := os.MkdirAll(stale, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(stale, "snapshot.db"), []byte("plain"), 0o600); err != nil {
		t.Fatal(err)
	}
	in := start(t, dataDir)
	in.stop()
	if _, err := os.Stat(stale); !os.IsNotExist(err) {
		t.Fatalf("起動時に消えていない: %v", err)
	}
}
