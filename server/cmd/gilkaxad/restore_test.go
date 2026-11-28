package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"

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
	if !strings.Contains(out.String(), "復元しました") {
		t.Fatal(out.String())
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
