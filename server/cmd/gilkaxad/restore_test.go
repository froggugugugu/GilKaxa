package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

func TestRunRestore(t *testing.T) {
	ctx := context.Background()
	st := openTestStore(t, store.SystemClock)
	id, _ := age.GenerateX25519Identity()
	keyDir := t.TempDir()
	identity := filepath.Join(keyDir, "id.txt")
	if err := os.WriteFile(identity, []byte(id.String()+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	res, err := ops.RunBackup(ctx, st, store.SystemClock, ops.BackupConfig{Dir: t.TempDir(), Retention: ops.RetentionConfig{Daily: 1}}, id.Recipient().String())
	if err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(t.TempDir(), "restored")
	var out bytes.Buffer
	if err := runRestore([]string{"--identity", identity, "--in", res.Path, "--data-dir", dst}, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "復元しました") || !strings.Contains(out.String(), "確認コード") || !strings.Contains(out.String(), "restore_epoch : 1") {
		t.Fatal(out.String())
	}
	if strings.Contains(out.String(), "AGE-SECRET-KEY-") {
		t.Fatal("出力に秘密が含まれる")
	}
	st2, err := store.Open(ctx, filepath.Join(dst, ops.DBFileName), store.Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	m, err := st2.R.GetMeta(ctx)
	if err != nil {
		t.Fatal(err)
	}
	want, _ := st.R.GetMeta(ctx)
	if m.ServerID != want.ServerID {
		t.Fatal("server_id が復元されていない")
	}
	// 2 回目は既存 DB があるので拒否
	if err := runRestore([]string{"--identity", identity, "--in", res.Path, "--data-dir", dst}, &out); err == nil {
		t.Fatal("上書きできてしまった")
	}
	// 引数不足
	for _, args := range [][]string{nil, {"--identity", identity}, {"--bogus"}} {
		if err := runRestore(args, &out); err == nil {
			t.Errorf("%v でエラーにならない", args)
		}
	}
}

// 標準出力の確認コードが DB の値(meta)から求めた値と一致し、mark-restored も同じ形式で更新する。
func TestRunRestoreAndMarkRestoredOutput(t *testing.T) {
	ctx := context.Background()
	st := openTestStore(t, store.SystemClock)
	orig, _ := st.R.GetMeta(ctx)
	id, _ := age.GenerateX25519Identity()
	identity := filepath.Join(t.TempDir(), "id.txt")
	os.WriteFile(identity, []byte(id.String()+"\n"), 0o600)
	res, err := ops.RunBackup(ctx, st, store.SystemClock, ops.BackupConfig{Dir: t.TempDir(), Retention: ops.RetentionConfig{Daily: 1}}, id.Recipient().String())
	if err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(t.TempDir(), "r")
	clk := store.ClockFunc(func() time.Time { return time.Unix(1_800_000_000, 0) })
	var out bytes.Buffer
	if err := runRestoreWith([]string{"--identity", identity, "--in", res.Path, "--data-dir", dst}, &out, ops.RestoreOptions{Clock: clk}); err != nil {
		t.Fatal(err)
	}
	st2, _ := store.Open(ctx, filepath.Join(dst, ops.DBFileName), store.Options{})
	m, _ := st2.R.GetMeta(ctx)
	st2.Close()
	code := ops.RestoreConfirmCode(m.ServerID, m.RestoreID, orig.RestoreID, *m.RestoreHeadSeq)
	if !strings.Contains(out.String(), code) || !strings.Contains(out.String(), m.RestoreID) {
		t.Fatalf("出力に確認コード %s / restore_id が無い:\n%s", code, out.String())
	}

	// mark-restored: 既存の DB に同じ更新だけを行う(epoch 2、base は直前の restore_id)
	out.Reset()
	if err := runMarkRestoredWith([]string{"--data-dir", dst}, &out, ops.RestoreOptions{Clock: clk}); err != nil {
		t.Fatal(err)
	}
	st3, _ := store.Open(ctx, filepath.Join(dst, ops.DBFileName), store.Options{})
	defer st3.Close()
	m3, _ := st3.R.GetMeta(ctx)
	if m3.RestoreEpoch != 2 || *m3.RestoreBaseID != m.RestoreID || m3.RestoreID == m.RestoreID {
		t.Fatalf("meta = %+v", m3)
	}
	if !strings.Contains(out.String(), ops.RestoreConfirmCode(m3.ServerID, m3.RestoreID, m.RestoreID, *m3.RestoreHeadSeq)) {
		t.Fatalf("mark-restored の確認コード:\n%s", out.String())
	}
	// 引数不足・DB なし
	for _, args := range [][]string{nil, {"--data-dir", ""}, {"--bogus"}, {"--data-dir", t.TempDir(), "extra"}} {
		if err := runMarkRestored(args, &out); err == nil {
			t.Errorf("%v でエラーにならない", args)
		}
	}
	empty := t.TempDir()
	if err := runMarkRestored([]string{"--data-dir", empty}, &out); err == nil {
		t.Error("meta の無い DB で成功した")
	}
}
