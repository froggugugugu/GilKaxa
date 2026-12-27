package ops

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func readFile(t *testing.T, p string) []byte {
	t.Helper()
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// バックアップ → 空の DATA_DIR へリストア → 同じ SPKI 指紋・同じ server_secret・鍵 0600。LoadOrCreateCert は既存を読む(作り直さない)。
func TestRestoreKeepsFingerprintAndServerSecret(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	srcDir := filepath.Dir(st.Path())
	origCert, created, err := LoadOrCreateCert(srcDir, "192.0.2.10", clk.Now())
	if err != nil || created {
		t.Fatalf("元の証明書: created=%v err=%v", created, err)
	}
	wantFP, _ := CertFingerprint(origCert)
	wantSecret, err := LoadOrCreateServerSecret(srcDir)
	if err != nil {
		t.Fatal(err)
	}
	rcpt, identity := newIdentity(t, t.TempDir())
	res, err := RunBackup(ctx, st, clk, BackupConfig{Dir: t.TempDir(), Retention: RetentionConfig{Daily: 1}}, rcpt)
	if err != nil {
		t.Fatal(err)
	}

	dst := t.TempDir() // DATA_DIR を失った後の空のディレクトリ
	if _, err := Restore(ctx, identity, res.Path, dst, RestoreOptions{Clock: clk}); err != nil {
		t.Fatal(err)
	}
	// 起動時と同じ呼び出し: 既存を読む(created=false)ので指紋は変わらない。ホスト名が違っても作り直さない。
	c, created, err := LoadOrCreateCert(dst, "other.example", clk.Now().Add(24*time.Hour))
	if err != nil || created {
		t.Fatalf("復元後の LoadOrCreateCert: created=%v err=%v", created, err)
	}
	if fp, _ := CertFingerprint(c); fp != wantFP {
		t.Fatalf("指紋が変わった: %s, want %s", fp, wantFP)
	}
	gotSecret, err := LoadOrCreateServerSecret(dst)
	if err != nil || !bytes.Equal(gotSecret, wantSecret) {
		t.Fatalf("server_secret が変わった: %v", err)
	}
	if runtime.GOOS != "windows" {
		for name, want := range map[string]os.FileMode{keyFile: 0o600, ServerSecretFile: 0o600, certFile: 0o644, DBFileName: 0o600} {
			fi, err := os.Stat(filepath.Join(dst, name))
			if err != nil || fi.Mode().Perm() != want {
				t.Errorf("%s の権限 = %v (%v), want %v", name, fi.Mode().Perm(), err, want)
			}
		}
	}
	if ents, _ := os.ReadDir(dst); len(ents) != 4 {
		t.Errorf("DATA_DIR に余計なファイルがある: %v", ents)
	}
}

// 既存の証明書・鍵・server_secret があれば、ForceKeys が無い限り何も置かずに拒否する。ForceKeys なら置き換える。
func TestRestoreRefusesExistingKeysUnlessForced(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, identity := newIdentity(t, t.TempDir())
	res, err := RunBackup(ctx, st, clk, BackupConfig{Dir: t.TempDir(), Retention: RetentionConfig{Daily: 1}}, rcpt)
	if err != nil {
		t.Fatal(err)
	}
	backupKey := readFile(t, filepath.Join(filepath.Dir(st.Path()), keyFile))

	for _, existing := range []string{certFile, keyFile, ServerSecretFile} {
		dst := t.TempDir()
		if err := os.WriteFile(filepath.Join(dst, existing), []byte("EXISTING"), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := Restore(ctx, identity, res.Path, dst, RestoreOptions{}); err == nil {
			t.Fatalf("%s があるのに復元できてしまった", existing)
		}
		if string(readFile(t, filepath.Join(dst, existing))) != "EXISTING" {
			t.Errorf("%s が書き換わった", existing)
		}
		if ents, _ := os.ReadDir(dst); len(ents) != 1 {
			t.Errorf("拒否したのにファイルが増えた: %v", ents)
		}
	}

	// ForceKeys: 既存の鍵・証明書・server_secret を置き換える(DB が既にあれば従来どおり拒否)
	dst := t.TempDir()
	seedDataDir(t, dst) // 別の証明書・鍵・server_secret
	if bytes.Equal(readFile(t, filepath.Join(dst, keyFile)), backupKey) {
		t.Fatal("前提: 別の鍵のはず")
	}
	if _, err := Restore(ctx, identity, res.Path, dst, RestoreOptions{Clock: clk, ForceKeys: true}); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(readFile(t, filepath.Join(dst, keyFile)), backupKey) {
		t.Error("ForceKeys で key.pem が置き換わっていない")
	}
	if _, err := os.Stat(filepath.Join(dst, DBFileName)); err != nil {
		t.Error("DB が無い")
	}
	dst2 := t.TempDir()
	if err := os.WriteFile(filepath.Join(dst2, DBFileName), []byte("EXISTING"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Restore(ctx, identity, res.Path, dst2, RestoreOptions{ForceKeys: true}); err == nil {
		t.Fatal("ForceKeys でも既存 DB は拒否するはず")
	}
}

// 中身が足りない・想定外のバックアップは、何も置かずに拒否する。
func TestRestoreRejectsIncompleteArchive(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	st := newBackupStore(t, clk)
	rcpt, identity := newIdentity(t, t.TempDir())
	// 旧形式(age で暗号化した DB だけ)
	snap := filepath.Join(t.TempDir(), "s.db")
	if err := st.Backup(ctx, snap); err != nil {
		t.Fatal(err)
	}
	old := filepath.Join(t.TempDir(), "gilkaxa-20260101T000000Z.db.age")
	encryptRaw(t, rcpt, readFile(t, snap), old)
	dst := t.TempDir()
	if _, err := Restore(ctx, identity, old, dst, RestoreOptions{}); err == nil {
		t.Fatal("旧形式を復元できてしまった")
	}
	if ents, _ := os.ReadDir(dst); len(ents) != 0 {
		t.Fatalf("失敗したのにファイルが残った: %v", ents)
	}
}

// 鍵 / server_secret が欠けたデータ領域ではバックアップを失敗させる(DB だけのバックアップを黙って作らない)。
func TestRunBackupFailsWithoutKeys(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	st := newBackupStore(t, clk)
	rcpt, _ := newIdentity(t, t.TempDir())
	empty := t.TempDir()
	dir := t.TempDir()
	if _, err := RunBackup(ctx, st, clk, BackupConfig{DataDir: empty, Dir: dir, Retention: RetentionConfig{Daily: 1}}, rcpt); err == nil {
		t.Fatal("鍵が無いのにバックアップできてしまった")
	}
	if ents, _ := os.ReadDir(dir); len(ents) != 0 {
		t.Fatalf("失敗したのにファイルが残った: %v", ents)
	}
}
