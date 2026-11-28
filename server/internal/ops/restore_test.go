package ops

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"filippo.io/age"

	"gilkaxa/server/internal/store"
	"gilkaxa/server/migrations"
)

// 確認コードが protocol/vectors/restore_declaration.json の confirm_code と一致する(13 件すべて)。
func TestRestoreConfirmCodeMatchesVectors(t *testing.T) {
	b, err := os.ReadFile("../../../protocol/vectors/restore_declaration.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				ServerID      string `json:"server_id"`
				RestoreID     string `json:"restore_id"`
				BaseRestoreID string `json:"base_restore_id"`
				HeadSeq       int64  `json:"head_seq"`
			} `json:"input"`
			Expected struct {
				ConfirmCode string `json:"confirm_code"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(b, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) != 13 {
		t.Fatalf("ベクタ件数 = %d", len(f.Vectors))
	}
	for _, v := range f.Vectors {
		got := RestoreConfirmCode(v.Input.ServerID, v.Input.RestoreID, v.Input.BaseRestoreID, v.Input.HeadSeq)
		if got != v.Expected.ConfirmCode {
			t.Errorf("%s: %s, want %s", v.ID, got, v.Expected.ConfirmCode)
		}
	}
}

// seqRand は決定論の乱数(1, 2, 3 ... で埋めたバイト列)。
type seqRand struct{ n byte }

func (r *seqRand) Read(p []byte) (int, error) {
	for i := range p {
		r.n++
		p[i] = r.n
	}
	return len(p), nil
}

func TestEnsureServerIDCreatesRestoreIDDeterministically(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	sid, err := EnsureServerIDWith(ctx, st, 1, &seqRand{})
	if err != nil {
		t.Fatal(err)
	}
	m, _ := st.R.GetMeta(ctx)
	if sid != "0102030405060708090a0b0c0d0e0f10" || m.RestoreID != "1112131415161718191a1b1c1d1e1f20" {
		t.Fatalf("server_id=%s restore_id=%s", sid, m.RestoreID)
	}
	if m.RestoreEpoch != 0 || m.RestoreBaseID != nil || m.RestoreHeadSeq != nil || m.RestoredAt != nil {
		t.Fatalf("復元していないのに記録がある: %+v", m)
	}
	// 2 回目は何も変えない(別の乱数でも)
	if _, err := EnsureServerIDWith(ctx, st, 1, &seqRand{n: 100}); err != nil {
		t.Fatal(err)
	}
	if m2, _ := st.R.GetMeta(ctx); m2.RestoreID != m.RestoreID || m2.ServerID != sid {
		t.Fatal("2 回目で変わった")
	}
}

func TestMarkRestored(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	if _, err := MarkRestored(ctx, st, nil, nil); err == nil {
		t.Fatal("meta が無い DB で成功した")
	}
	sid, _ := EnsureServerIDWith(ctx, st, 1, &seqRand{})
	m0, _ := st.R.GetMeta(ctx)
	st.Update(ctx, func(q *store.Queries) error {
		_, err := q.InsertVault(ctx, store.Vault{ID: "v", Kind: "personal", MetaBlob: []byte{1}, CreatedAt: 1})
		return err
	})
	head, _ := st.R.MaxSeq(ctx)
	clk := store.ClockFunc(func() time.Time { return time.Unix(1_800_000_000, 0) })
	res, err := MarkRestored(ctx, st, clk, &seqRand{n: 50})
	if err != nil {
		t.Fatal(err)
	}
	m, _ := st.R.GetMeta(ctx)
	if res.RestoreID != m.RestoreID || res.BaseID != m0.RestoreID || *m.RestoreBaseID != m0.RestoreID {
		t.Fatalf("base: %+v %+v", res, m)
	}
	if m.RestoreID != "333435363738393a3b3c3d3e3f404142" || res.RestoreEpoch != 1 || m.RestoreEpoch != 1 {
		t.Fatalf("id/epoch: %+v", m)
	}
	if res.HeadSeq != head || *m.RestoreHeadSeq != head || head < 1 || *m.RestoredAt != 1_800_000_000 {
		t.Fatalf("head/at: %+v %+v", res, m)
	}
	if res.ConfirmCode != RestoreConfirmCode(sid, m.RestoreID, m0.RestoreID, head) || res.ServerID != sid {
		t.Fatalf("確認コード: %+v", res)
	}
	if res2, _ := MarkRestored(ctx, st, clk, &seqRand{n: 90}); res2.RestoreEpoch != 2 || res2.BaseID != res.RestoreID {
		t.Fatalf("2 回目: %+v", res2)
	}
}

// 同じバックアップを 2 回復元すると、restore_id は毎回違い、epoch / base / head_seq は同じ。
func TestRestoreTwiceFromSameBackup(t *testing.T) {
	ctx := context.Background()
	clk := &stepClock{}
	clk.now.Store(time.Date(2026, 6, 1, 3, 0, 0, 0, time.UTC).Unix())
	st := newBackupStore(t, clk)
	rcpt, identity := newIdentity(t, t.TempDir())
	res, err := RunBackup(ctx, st, clk, BackupConfig{Dir: t.TempDir(), Retention: RetentionConfig{Daily: 1}}, rcpt)
	if err != nil {
		t.Fatal(err)
	}
	orig, _ := st.R.GetMeta(ctx)
	headWant, _ := st.R.MaxSeq(ctx)

	var out [2]RestoreResult
	for i := range out {
		dst := t.TempDir()
		out[i], err = Restore(ctx, identity, res.Path, dst, RestoreOptions{Clock: clk})
		if err != nil {
			t.Fatal(err)
		}
		st2, err := store.Open(ctx, filepath.Join(dst, DBFileName), store.Options{Clock: clk})
		if err != nil {
			t.Fatal(err)
		}
		m, _ := st2.R.GetMeta(ctx)
		st2.Close()
		if m.RestoreID != out[i].RestoreID || !isHex32T(m.RestoreID) || m.RestoreID == orig.RestoreID {
			t.Fatalf("restore_id: %+v", m)
		}
		if m.RestoreEpoch != 1 || *m.RestoreBaseID != orig.RestoreID || *m.RestoreHeadSeq != headWant || *m.RestoredAt != clk.now.Load() {
			t.Fatalf("meta: %+v", m)
		}
		if ents, _ := os.ReadDir(dst); len(ents) != 4 { // gilkaxa.db / cert.pem / key.pem / server_secret だけ(.restore-* の一時物は残らない)
			t.Fatalf("dataDir に余計なファイルが残った: %v", ents)
		}
	}
	if out[0].RestoreID == out[1].RestoreID {
		t.Fatal("2 回の復元で restore_id が同じ")
	}
	if out[0].RestoreEpoch != out[1].RestoreEpoch || out[0].BaseID != out[1].BaseID || out[0].HeadSeq != out[1].HeadSeq {
		t.Fatalf("epoch / base / head_seq が違う: %+v %+v", out[0], out[1])
	}
	// 注入した乱数なら決定論
	a, _ := Restore(ctx, identity, res.Path, t.TempDir(), RestoreOptions{Clock: clk, Rand: &seqRand{}})
	b, _ := Restore(ctx, identity, res.Path, t.TempDir(), RestoreOptions{Clock: clk, Rand: &seqRand{}})
	if a.RestoreID != "0102030405060708090a0b0c0d0e0f10" || a != b {
		t.Fatalf("決定論でない: %+v %+v", a, b)
	}
}

func isHex32T(s string) bool {
	if len(s) != 32 {
		return false
	}
	return strings.Trim(s, "0123456789abcdef") == ""
}

// 古いスキーマ(0001 のみ)のバックアップを復元でき、0002 が適用される。
func TestRestoreFromV1OnlyBackup(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	path := filepath.Join(dir, "old.db")
	db, err := sql.Open("sqlite", "file:"+path)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := migrations.FS.ReadFile("0001_init.sql")
	for _, q := range []string{string(body), "PRAGMA user_version = 1",
		"INSERT INTO meta (id, schema_version, server_id, proto_version) VALUES (1, 1, 'srv-old', 1)"} {
		if _, err := db.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	db.Close()
	raw, _ := os.ReadFile(path)
	rcpt, identity := newIdentity(t, t.TempDir())
	enc := filepath.Join(dir, "old.tar.age")
	encryptTo(t, rcpt, raw, enc)

	dst := t.TempDir()
	res, err := Restore(ctx, identity, enc, dst, RestoreOptions{})
	if err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(ctx, filepath.Join(dst, DBFileName), store.Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	m, _ := st.R.GetMeta(ctx)
	if m.SchemaVersion != 2 || m.ServerID != "srv-old" || m.RestoreEpoch != 1 || m.RestoreID != res.RestoreID || m.RestoreBaseID == nil || !isHex32T(*m.RestoreBaseID) || *m.RestoreHeadSeq != 0 {
		t.Fatalf("meta = %+v", m)
	}
}

// 更新の途中で失敗したら DB を配置しない(meta が無い DB は系統を更新できない)。
func TestRestoreFailureLeavesNoDB(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	st := openStore(t) // meta 行なし
	snap := filepath.Join(dir, "nometa.db")
	if err := st.Backup(ctx, snap); err != nil {
		t.Fatal(err)
	}
	raw, _ := os.ReadFile(snap)
	rcpt, identity := newIdentity(t, t.TempDir())
	enc := filepath.Join(dir, "nometa.tar.age")
	encryptTo(t, rcpt, raw, enc)
	dst := t.TempDir()
	if _, err := Restore(ctx, identity, enc, dst, RestoreOptions{}); err == nil {
		t.Fatal("meta の無い DB を復元できてしまった")
	}
	if ents, _ := os.ReadDir(dst); len(ents) != 0 {
		t.Fatalf("失敗したのにファイルが残った: %v", ents)
	}
}

// 出力に使う値に秘密(age 秘密鍵)が混ざらない。
func TestRestoreResultHasNoSecret(t *testing.T) {
	r := RestoreResult{ServerID: "s", RestoreID: "r", BaseID: "b", RestoreEpoch: 1, HeadSeq: 2, ConfirmCode: RestoreConfirmCode("s", "r", "b", 2)}
	var b bytes.Buffer
	json.NewEncoder(&b).Encode(r)
	if strings.Contains(b.String(), "AGE-SECRET-KEY-") {
		t.Fatal("秘密が混ざった")
	}
}

// encryptTo は plain(SQLite の DB)を、新しく作った証明書・鍵・server_secret と一緒にバックアップの形式(tar を age で暗号化)にして dest に書く。
func encryptTo(t *testing.T, recipient string, plain []byte, dest string) {
	t.Helper()
	r, err := age.ParseX25519Recipient(recipient)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	seedDataDir(t, dir)
	dbPath := filepath.Join(dir, "in.db")
	if err := os.WriteFile(dbPath, plain, 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(dest)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	srcs := map[string]string{archiveDB: dbPath, archiveCert: filepath.Join(dir, certFile),
		archiveKey: filepath.Join(dir, keyFile), archiveSecret: filepath.Join(dir, ServerSecretFile)}
	if err := writeArchive(f, srcs, r, time.Unix(0, 0)); err != nil {
		t.Fatal(err)
	}
}

// encryptRaw は plain をそのまま age で暗号化する(旧形式の再現用)。
func encryptRaw(t *testing.T, recipient string, plain []byte, dest string) {
	t.Helper()
	r, err := age.ParseX25519Recipient(recipient)
	if err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(dest)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	w, err := age.Encrypt(f, r)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(plain); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
}
