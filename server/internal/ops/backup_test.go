package ops

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/store"
)

const canary = "PLAINTEXT-CANARY-member-0d3f9a"

type stepClock struct{ now atomic.Int64 }

func (c *stepClock) Now() time.Time { return time.Unix(c.now.Load(), 0).UTC() }

// seedDataDir は DATA_DIR に証明書・鍵・server_secret を作る(起動時に作られるものの代わり)。
func seedDataDir(t *testing.T, dir string) {
	t.Helper()
	if _, _, err := LoadOrCreateCert(dir, "192.0.2.10", time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadOrCreateServerSecret(dir); err != nil {
		t.Fatal(err)
	}
}

func newBackupStore(t *testing.T, clk store.Clock) *store.Store {
	t.Helper()
	ctx := context.Background()
	dataDir := t.TempDir()
	seedDataDir(t, dataDir)
	st, err := store.Open(ctx, filepath.Join(dataDir, "gilkaxa.db"), store.Options{Clock: clk})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.EnsureMeta(ctx, "ssssssssssssssssssssssssssssssss", "rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr", 1); err != nil {
			return err
		}
		if err := q.InsertMember(ctx, store.Member{ID: "m1", DisplayName: canary, Role: "member", PersonalPK: []byte{1}, AccountAuthPK: []byte{2},
			KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, CreatedAt: 1, Status: "active"}); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, store.Vault{ID: "v1", Kind: "personal", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
			return err
		}
		if _, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: "v1", MemberID: "m1", KeyGeneration: 1, WrappedVK: []byte("wrapped-vk-bytes")}); err != nil {
			return err
		}
		_, err := q.AppendItemVersion(ctx, store.ItemVersion{VaultID: "v1", ItemID: "i1", Version: 1, Blob: []byte("item-blob-bytes"), AuthorMember: "m1", CreatedAt: 1})
		return err
	}); err != nil {
		t.Fatal(err)
	}
	return st
}

// newIdentity はテスト中に鍵を生成し、秘密鍵ファイルを dir に置く。
func newIdentity(t *testing.T, dir string) (recipient, identityPath string) {
	t.Helper()
	id, err := age.GenerateX25519Identity()
	if err != nil {
		t.Fatal(err)
	}
	identityPath = filepath.Join(dir, "identity.txt")
	if err := os.WriteFile(identityPath, []byte(id.String()+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return id.Recipient().String(), identityPath
}

func TestRunBackupEncryptsAndRestores(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	keyDir := t.TempDir() // データディレクトリとは別の場所(人間の保管場所の代わり)
	rcpt, identity := newIdentity(t, keyDir)
	backupDir := filepath.Join(t.TempDir(), "backups")

	res, err := RunBackup(ctx, st, clk, BackupConfig{Dir: backupDir, Retention: RetentionConfig{Daily: 7, Weekly: 4}}, rcpt)
	if err != nil {
		t.Fatal(err)
	}
	if filepath.Base(res.Path) != "gilkaxa-20260601T030000Z.tar.age" {
		t.Fatalf("ファイル名 = %s", res.Path)
	}
	enc, err := os.ReadFile(res.Path)
	if err != nil {
		t.Fatal(err)
	}

	// 陽性対照: 暗号化前のスナップショットには canary が含まれる(検査が機能していることの証明)
	plain := filepath.Join(t.TempDir(), "plain.db")
	if err := st.Backup(ctx, plain); err != nil {
		t.Fatal(err)
	}
	pb, _ := os.ReadFile(plain)
	if !bytes.Contains(pb, []byte(canary)) || !bytes.Contains(pb, []byte("wrapped-vk-bytes")) {
		t.Fatal("陽性対照: 平文スナップショットに canary が無い。検査が無効")
	}
	// 陰性: 暗号化ファイルには平文の canary も SQLite ヘッダーも無い
	for _, s := range []string{canary, "wrapped-vk-bytes", "item-blob-bytes", "SQLite format 3"} {
		if bytes.Contains(enc, []byte(s)) {
			t.Errorf("暗号化ファイルに平文 %q が含まれる", s)
		}
	}
	if !bytes.HasPrefix(enc, []byte("age-encryption.org/v1")) {
		t.Error("age 形式ではない")
	}

	// 平文の一時ファイルが残っていない(Dir 内は暗号化ファイル 1 つだけ)
	ents, _ := os.ReadDir(backupDir)
	if len(ents) != 1 {
		t.Errorf("バックアップ先に余計なファイルがある: %v", ents)
	}
	if runtime.GOOS != "windows" {
		fi, _ := os.Stat(res.Path)
		if fi.Mode().Perm() != 0o600 {
			t.Errorf("権限 = %v, want 0600", fi.Mode().Perm())
		}
	}

	// 秘密鍵はデータディレクトリに存在しない(DB ファイルの隣・バックアップ先にも無い)
	for _, dir := range []string{filepath.Dir(st.Path()), backupDir} {
		_ = filepath.WalkDir(dir, func(p string, d os.DirEntry, err error) error {
			if err == nil && !d.IsDir() {
				b, _ := os.ReadFile(p)
				if bytes.Contains(b, []byte("AGE-SECRET-KEY-")) {
					t.Errorf("%s に age 秘密鍵がある", p)
				}
			}
			return nil
		})
	}
	// DB 内にも無い
	if bytes.Contains(pb, []byte("AGE-SECRET-KEY-")) {
		t.Error("DB に age 秘密鍵がある")
	}

	// ops_event に結果が残り、内容を含まない
	evs, _ := st.R.ListOpsEvents(ctx, 0, 10)
	if len(evs) != 1 || evs[0].Kind != "backup" || evs[0].Detail != "ok" {
		t.Fatalf("ops_event = %+v", evs)
	}

	// 空の DB へリストア → member / vault_key_wrap / item_version が復元される
	dst := t.TempDir()
	if _, err := Restore(ctx, identity, res.Path, dst, RestoreOptions{}); err != nil {
		t.Fatal(err)
	}
	st2, err := store.Open(ctx, filepath.Join(dst, DBFileName), store.Options{Clock: clk})
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	m, err := st2.R.GetMember(ctx, "m1")
	if err != nil || m.DisplayName != canary {
		t.Fatalf("member 復元: %+v %v", m, err)
	}
	kw, err := st2.R.ListKeyWraps(ctx, "m1", "v1")
	if err != nil || len(kw) != 1 || string(kw[0].WrappedVK) != "wrapped-vk-bytes" {
		t.Fatalf("vault_key_wrap 復元: %+v %v", kw, err)
	}
	iv, err := st2.R.GetLatestItemVersion(ctx, "v1", "i1")
	if err != nil || string(iv.Blob) != "item-blob-bytes" {
		t.Fatalf("item_version 復元: %+v %v", iv, err)
	}
}

func TestRestoreRefusesExistingDBAndWrongKey(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, identity := newIdentity(t, t.TempDir())
	_, otherIdentity := newIdentity(t, t.TempDir())
	res, err := RunBackup(ctx, st, clk, BackupConfig{Dir: t.TempDir(), Retention: RetentionConfig{Daily: 1}}, rcpt)
	if err != nil {
		t.Fatal(err)
	}

	// 既存 DB があれば拒否し、内容は変わらない
	dst := t.TempDir()
	existing := filepath.Join(dst, DBFileName)
	if err := os.WriteFile(existing, []byte("EXISTING"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Restore(ctx, identity, res.Path, dst, RestoreOptions{}); err == nil {
		t.Fatal("既存 DB があるのに復元できてしまった")
	}
	if b, _ := os.ReadFile(existing); string(b) != "EXISTING" {
		t.Fatal("既存 DB が書き換わった")
	}
	// -wal だけ残っている場合も拒否
	dst2 := t.TempDir()
	_ = os.WriteFile(filepath.Join(dst2, DBFileName+"-wal"), []byte("w"), 0o600)
	if _, err := Restore(ctx, identity, res.Path, dst2, RestoreOptions{}); err == nil {
		t.Fatal("wal があるのに復元できてしまった")
	}
	// 別の鍵では復号できず、DB ファイルも残らない
	dst3 := t.TempDir()
	if _, err := Restore(ctx, otherIdentity, res.Path, dst3, RestoreOptions{}); err == nil {
		t.Fatal("別の鍵で復号できてしまった")
	}
	if _, err := os.Stat(filepath.Join(dst3, DBFileName)); err == nil {
		t.Fatal("失敗したのに DB ファイルが残った")
	}
	if ents, _ := os.ReadDir(dst3); len(ents) != 0 {
		t.Fatalf("一時ファイルが残った: %v", ents)
	}
	// 改ざん(末尾切り詰め)も失敗
	b, _ := os.ReadFile(res.Path)
	trunc := filepath.Join(t.TempDir(), "t.tar.age")
	_ = os.WriteFile(trunc, b[:len(b)-20], 0o600)
	dst4 := t.TempDir()
	if _, err := Restore(ctx, identity, trunc, dst4, RestoreOptions{}); err == nil {
		t.Fatal("切り詰めたファイルを復元できてしまった")
	}
	if _, err := os.Stat(filepath.Join(dst4, DBFileName)); err == nil {
		t.Fatal("切り詰めで DB ファイルが残った")
	}
}

func TestRunBackupRetentionAcrossClock(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 1, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, _ := newIdentity(t, t.TempDir())
	dir := t.TempDir()
	cfg := BackupConfig{Dir: dir, Retention: RetentionConfig{Daily: 3, Weekly: 2}}
	var lastRemoved []string
	for i := 0; i < 30; i++ { // 30 日進める
		res, err := RunBackup(ctx, st, clk, cfg, rcpt)
		if err != nil {
			t.Fatal(err)
		}
		lastRemoved = res.Removed
		clk.now.Add(24 * 3600)
	}
	if len(lastRemoved) == 0 {
		t.Error("超過世代が削除されていない")
	}
	ents, _ := os.ReadDir(dir)
	var names []string
	for _, e := range ents {
		names = append(names, e.Name())
	}
	// 最終日は 2026-01-30(金)。日次: 1/30,29,28。週次: 最新週(1/26 週)= 1/30、前週(1/19 週)= 1/25(日)
	want := []string{"20260130", "20260129", "20260128", "20260125"}
	if len(names) != len(want) {
		t.Fatalf("残ったもの = %v", names)
	}
	for _, w := range want {
		found := false
		for _, n := range names {
			found = found || strings.Contains(n, w)
		}
		if !found {
			t.Errorf("%s が残っていない: %v", w, names)
		}
	}
	// 世代の切り替わり: もう 1 日進めると 1/28 が押し出される
	clk.now.Add(0)
	if _, err := RunBackup(ctx, st, clk, cfg, rcpt); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dir, "gilkaxa-20260128T030000Z.tar.age")); err == nil {
		// 1/31 を足すと日次は 1/31,30,29。1/28 は週次でも残らない(1/26 週の最新は 1/31 ではなく… 1/31 は日曜)
		t.Error("世代が切り替わっても 1/28 が残っている")
	}
}

func TestRunBackupCopyDirAndCmd(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, _ := newIdentity(t, t.TempDir())
	root := t.TempDir()
	copyDir := filepath.Join(root, "copy")
	cmdOut := filepath.Join(root, "cmd-out")
	if err := os.MkdirAll(cmdOut, 0o700); err != nil {
		t.Fatal(err)
	}
	// ダミーの外部コマンド: cp。シェルを経由しないので引数にメタ文字があっても解釈されない
	cfg := BackupConfig{
		Dir: filepath.Join(root, "b"), CopyDir: copyDir,
		CopyCmd:   []string{"cp", "{file}", cmdOut + "/{name}"},
		Retention: RetentionConfig{Daily: 7, Weekly: 4},
	}
	res, err := RunBackup(ctx, st, clk, cfg, rcpt)
	if err != nil {
		t.Fatal(err)
	}
	orig, _ := os.ReadFile(res.Path)
	for _, p := range []string{filepath.Join(copyDir, filepath.Base(res.Path)), filepath.Join(cmdOut, filepath.Base(res.Path))} {
		got, err := os.ReadFile(p)
		if err != nil || !bytes.Equal(got, orig) {
			t.Fatalf("コピー先 %s が無い / 内容が違う: %v", p, err)
		}
	}

	// 外部コマンドの失敗はエラーになるが、暗号化ファイルは残り、ops_event に失敗が残る
	cfg.CopyCmd = []string{"false"}
	clk.now.Add(24 * 3600)
	res, err = RunBackup(ctx, st, clk, cfg, rcpt)
	if err == nil {
		t.Fatal("コピーコマンドの失敗が報告されない")
	}
	if _, serr := os.Stat(res.Path); serr != nil {
		t.Fatal("コピー失敗でバックアップ本体が消えた")
	}
	evs, _ := st.R.ListOpsEvents(ctx, 0, 10)
	if evs[0].Kind != "backup_failed" {
		t.Fatalf("ops_event = %+v", evs)
	}
}

func TestExpandCopyCmdAndNoShell(t *testing.T) {
	got := expandCopyCmd([]string{"rclone", "copyto", "{file}", "r:x/{name}"}, "/b/f.age", "f.age")
	if strings.Join(got, "|") != "rclone|copyto|/b/f.age|r:x/f.age" {
		t.Fatal(got)
	}
	got = expandCopyCmd([]string{"scp"}, "/b/f.age", "f.age")
	if strings.Join(got, "|") != "scp|/b/f.age" {
		t.Fatalf("プレースホルダが無ければ末尾に追加: %v", got)
	}
	// シェルを経由しないので、メタ文字はそのまま 1 つの引数として渡る(副作用ファイルができない)
	dir := t.TempDir()
	marker := filepath.Join(dir, "pwned")
	err := runCopyCmd(context.Background(), BackupConfig{CopyCmd: []string{"echo", "; touch " + marker + " #"}}, "/x", "x")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("シェルが解釈された")
	}
}

func TestRunBackupRejectsBadRecipient(t *testing.T) {
	clk := &stepClock{}
	st := newBackupStore(t, clk)
	dir := t.TempDir()
	// 秘密鍵を公開鍵として渡しても受け付けない
	id, _ := age.GenerateX25519Identity()
	for _, bad := range []string{"", "not-a-key", id.String()} {
		if _, err := RunBackup(context.Background(), st, clk, BackupConfig{Dir: dir}, bad); err == nil {
			t.Errorf("%q を受け付けた", bad)
		}
	}
	if ents, _ := os.ReadDir(dir); len(ents) != 0 {
		t.Fatalf("失敗でファイルが残った: %v", ents)
	}
}

// 異常終了で残った .tmp-*(平文のスナップショット入り)は、バックアップ開始時と CleanupStaleTemp で消える。他のファイルは消さない。
func TestStaleTempCleanup(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, _ := newIdentity(t, t.TempDir())
	dir := filepath.Join(t.TempDir(), "backups")
	stale := func(name string) string {
		p := filepath.Join(dir, name)
		if err := os.MkdirAll(p, 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(p, "snapshot.db"), []byte(canary), 0o600); err != nil {
			t.Fatal(err)
		}
		return p
	}
	a := stale(".tmp-111")
	keep := filepath.Join(dir, "gilkaxa-20200101T000000Z.tar.age")
	if err := os.WriteFile(keep, []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if n := CleanupStaleTemp(dir); n != 1 {
		t.Fatalf("起動時の掃除 = %d, want 1", n)
	}
	if _, err := os.Stat(a); !os.IsNotExist(err) {
		t.Fatalf(".tmp-111 が残った: %v", err)
	}
	b := stale(".tmp-222")
	if _, err := RunBackup(ctx, st, clk, BackupConfig{Dir: dir, Retention: RetentionConfig{Daily: 7, Weekly: 4}}, rcpt); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(b); !os.IsNotExist(err) {
		t.Fatalf("バックアップ開始時に .tmp-222 が消えない: %v", err)
	}
	if _, err := os.Stat(keep); err != nil {
		t.Fatalf("過去のバックアップまで消えた: %v", err)
	}
	if n := CleanupStaleTemp(filepath.Join(dir, "none")); n != 0 {
		t.Fatalf("無いディレクトリ = %d", n)
	}
}
