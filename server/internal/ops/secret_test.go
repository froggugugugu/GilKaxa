package ops

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestLoadOrCreateServerSecret(t *testing.T) {
	dir := t.TempDir()
	a, err := LoadOrCreateServerSecret(dir)
	if err != nil || len(a) != ServerSecretLen {
		t.Fatalf("作成: %v len=%d", err, len(a))
	}
	fi, err := os.Stat(filepath.Join(dir, ServerSecretFile))
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("権限: %v %v", err, fi)
	}
	b, err := LoadOrCreateServerSecret(dir)
	if err != nil || !bytes.Equal(a, b) {
		t.Fatalf("2 回目は同じ値: %v", err)
	}
	if bytes.Equal(a, make([]byte, ServerSecretLen)) {
		t.Fatal("乱数でない")
	}
	// 壊れたファイルは作り直さずエラー
	if err := os.WriteFile(filepath.Join(dir, ServerSecretFile), []byte("short"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadOrCreateServerSecret(dir); err == nil {
		t.Fatal("長さ不正を受理した")
	}
	// 別のディレクトリでは別の値
	c, _ := LoadOrCreateServerSecret(t.TempDir())
	if bytes.Equal(a, c) {
		t.Fatal("同じ秘密")
	}
}
