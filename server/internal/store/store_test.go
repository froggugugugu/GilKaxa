package store

import (
	"context"
	"database/sql"
	"errors"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"testing/fstest"
	"time"

	"gilkaxa/server/migrations"

	_ "modernc.org/sqlite"
)

var fixedNow = time.Unix(1_800_000_000, 0)

func testClock() Clock { return ClockFunc(func() time.Time { return fixedNow }) }

func openTemp(t *testing.T) (*Store, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	s, err := Open(context.Background(), path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s, path
}

func mkMember(id, role string) Member {
	m := Member{ID: id, DisplayName: id, Role: role, PersonalPK: []byte{1}, AccountAuthPK: []byte{2}, KDFSalt: []byte{3},
		KDFParams: "{}", EWrapPersonalSK: []byte{4}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, CreatedAt: 1, Status: "active"}
	return m
}

// 付録 C どおりの列(主キー位置つき)。
var wantTables = map[string][]string{
	"meta": {"id*1", "schema_version", "server_id", "proto_version", "age_recipient", "restore_id", "restore_epoch", "restore_base_id", "restore_head_seq", "restored_at"},
	"member": {"id*1", "display_name", "role", "personal_pk", "account_auth_pk", "kdf_salt", "kdf_params", "e_wrap_personal_sk", "approval_sig", "admin_sign_wrap", "recovery_wrap", "recovery_auth_pk", "created_at", "status",
		"family_recovered_at", "family_recovery_undone_at"}, // 末尾の 2 つは 0004(家族リカバリー)
	"device":         {"id*1", "member_id", "sign_pk", "name", "status", "last_seen", "created_at", "revoked_at"},
	"invite":         {"token_hash*1", "role", "created_by", "expires_at", "used_at"},
	"vault":          {"id*1", "kind", "meta_blob", "created_at", "owner_member", "key_generation", "rotation_pending"},
	"membership":     {"vault_id*1", "member_id*2", "role", "key_generation"},
	"vault_key_wrap": {"vault_id*1", "member_id*2", "key_generation*3", "wrapped_vk", "wrapped_by"},
	"item_version": {"vault_id*1", "item_id*2", "version*3", "seq", "blob", "deleted", "author_member", "created_at", "key_generation", "resealed",
		"orig_author_member", "orig_created_at"}, // 末尾の 2 つは 0005(封じ直しの版の元の更新者・日時)
	"change_log":     {"seq*1", "vault_id", "kind", "ref"},
	"request_nonce":  {"device_id*1", "nonce*2", "ts"},
	"ops_event":      {"ts", "kind", "detail"},
	"auth_challenge": {"purpose*1", "challenge*2", "member_id", "expires_at"},
	// 0003_sharing(ADR-020)
	"member_roster":      {"id*1", "version", "members", "sig", "posted_by_device", "posted_at"},
	"membership_removed": {"vault_id*1", "member_id*2", "seq", "role", "key_generation", "removed_at"},
	"vault_rotation":     {"vault_id*1", "key_generation*2", "rotated_by", "removed_members", "rotated_at"},
	// 0004_family_recovery(ADR-004 改訂)
	"recovery_config": {"member_id*1", "version", "family_wrap", "family_auth_pk", "created_at"},
	"recovery_share":  {"member_id*1", "approver_member*2", "version", "share_srv_enc", "approver_share", "created_at"},
	"recovery_request": {"id*1", "member_id", "approver_member", "config_version", "ephemeral_pk", "handoff_share", "state", "requested_at", "updated_at", "updated_by_device",
		"started_by_device", "collected_at"},
	// 0005 で完了ごとに 1 行に作り直した(id は積んだ順)
	"recovery_undo": {"id*1", "member_id", "request_id", "completed_at", "new_device_id", "kdf_salt", "kdf_params", "account_auth_pk", "e_wrap_personal_sk",
		"admin_sign_wrap", "recovery_wrap", "recovery_auth_pk"},
}

func TestSchemaMatchesAppendixC(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	for table, want := range wantTables {
		rows, err := s.R.x.QueryContext(ctx, "SELECT name, pk FROM pragma_table_info(?)", table)
		if err != nil {
			t.Fatal(err)
		}
		var got []string
		for rows.Next() {
			var name string
			var pk int
			rows.Scan(&name, &pk)
			if pk > 0 {
				name += "*" + itoa(int64(pk))
			}
			got = append(got, name)
		}
		rows.Close()
		if strings.Join(got, ",") != strings.Join(want, ",") {
			t.Errorf("%s: got %v want %v", table, got, want)
		}
	}
	var ver int
	s.R.x.QueryRowContext(ctx, "PRAGMA user_version").Scan(&ver)
	if ver != 5 {
		t.Errorf("user_version=%d", ver)
	}
	var mode string
	s.R.x.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&mode)
	if mode != "wal" {
		t.Errorf("journal_mode=%s", mode)
	}
}

func TestReaderIsReadOnly(t *testing.T) {
	s, _ := openTemp(t)
	if err := s.R.InsertOpsEvent(context.Background(), "x", ""); err == nil {
		t.Fatal("reader accepted a write")
	}
}

func TestOpenIdempotentAndBackup(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	s, err := Open(ctx, path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, mkMember("a", "admin")) }); err != nil {
		t.Fatal(err)
	}
	s.Close()
	// 最新版の DB を開き直してもバックアップは作られず、データは残る。
	s, err = Open(ctx, path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.R.GetMember(ctx, "a"); err != nil {
		t.Fatal(err)
	}
	s.Close()
	if m, _ := filepath.Glob(path + ".pre-*"); len(m) != 0 {
		t.Fatalf("unexpected backups %v", m)
	}
}

func only0001(t *testing.T) fs.FS {
	t.Helper()
	body, err := migrations.FS.ReadFile("0001_init.sql")
	if err != nil {
		t.Fatal(err)
	}
	return fstest.MapFS{"0001_init.sql": {Data: body}}
}

func extraMigrations(t *testing.T) fs.FS {
	t.Helper()
	body, err := migrations.FS.ReadFile("0001_init.sql")
	if err != nil {
		t.Fatal(err)
	}
	body2, err := migrations.FS.ReadFile("0002_restore.sql")
	if err != nil {
		t.Fatal(err)
	}
	return fstest.MapFS{
		"0001_init.sql":    {Data: body},
		"0002_restore.sql": {Data: body2},
		"0003_extra.sql":   {Data: []byte("CREATE TABLE extra (x INTEGER) STRICT;")},
	}
}

func TestMigrateBackupBeforeApply(t *testing.T) {
	// 実マイグレーションは 0001 だけなので、0002 を足した FS で「版 1 の既存 DB へ適用」を検証する。
	ctx := context.Background()
	dir := t.TempDir()
	path := filepath.Join(dir, "gilkaxa.db")
	db, err := sql.Open("sqlite", dsn(path, false))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	if err := migrateWith(ctx, db, path, testClock(), only0001(t)); err != nil {
		t.Fatal(err)
	}
	// 0002 と 3 本目を足した FS を使って適用する(版 1 → 3)。
	if err := migrateWith(ctx, db, path, testClock(), extraMigrations(t)); err != nil {
		t.Fatal(err)
	}
	matches, _ := filepath.Glob(path + ".pre-v1-*")
	if len(matches) != 1 {
		t.Fatalf("backups=%v", matches)
	}
	var ver int
	db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&ver)
	if ver != 3 {
		t.Fatalf("ver=%d", ver)
	}
	// バックアップは版 1 のまま開ける。
	bdb, err := sql.Open("sqlite", "file:"+matches[0])
	if err != nil {
		t.Fatal(err)
	}
	defer bdb.Close()
	bdb.QueryRow("PRAGMA user_version").Scan(&ver)
	if ver != 1 {
		t.Fatalf("backup ver=%d", ver)
	}
	// 再実行は冪等(バックアップも増えない)。
	if err := migrateWith(ctx, db, path, testClock(), extraMigrations(t)); err != nil {
		t.Fatal(err)
	}
	matches, _ = filepath.Glob(path + ".pre-*")
	if len(matches) != 1 {
		t.Fatalf("backups after rerun=%v", matches)
	}
}

func TestRejectsNewerDB(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	db, _ := sql.Open("sqlite", dsn(path, false))
	if _, err := db.Exec("PRAGMA user_version = 99"); err != nil {
		t.Fatal(err)
	}
	db.Close()
	_, err := Open(ctx, path, Options{Clock: testClock()})
	if !errors.Is(err, ErrSchemaTooNew) {
		t.Fatalf("err=%v", err)
	}
}

func TestSingleAdmin(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, mkMember("a", "admin")); err != nil {
			return err
		}
		if err := q.InsertMember(ctx, mkMember("m", "member")); err != nil {
			return err
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	err = s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, mkMember("b", "admin")) })
	if !errors.Is(err, ErrAdminExists) || errors.Is(err, ErrAdminInviteOpen) || errors.Is(err, ErrAlreadyExists) {
		t.Fatalf("err=%v", err)
	}
	err = s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, mkMember("a", "member")) })
	if !errors.Is(err, ErrAlreadyExists) {
		t.Fatalf("dup pk err=%v", err)
	}
	if a, err := s.R.GetAdmin(ctx); err != nil || a.ID != "a" {
		t.Fatalf("%v %v", a, err)
	}
}

func TestSingleOpenAdminInvite(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	inv := func(h byte, role string) Invite {
		return Invite{TokenHash: []byte{h}, Role: role, ExpiresAt: fixedNow.Unix() + 100}
	}
	do := func(i Invite) error { return s.Update(ctx, func(q *Queries) error { return q.InsertInvite(ctx, i) }) }
	if err := do(inv(1, "admin")); err != nil {
		t.Fatal(err)
	}
	if err := do(inv(2, "member")); err != nil {
		t.Fatal(err)
	}
	if err := do(inv(3, "member")); err != nil {
		t.Fatal(err)
	}
	err := do(inv(4, "admin"))
	if !errors.Is(err, ErrAdminInviteOpen) || errors.Is(err, ErrAdminExists) {
		t.Fatalf("err=%v", err)
	}
	// 使用済みにすれば次の admin 招待を作れる。
	if err := s.Update(ctx, func(q *Queries) error { _, err := q.RedeemInvite(ctx, []byte{1}); return err }); err != nil {
		t.Fatal(err)
	}
	if err := do(inv(4, "admin")); err != nil {
		t.Fatal(err)
	}
}

func TestRedeemInvite(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	s.Update(ctx, func(q *Queries) error {
		q.InsertInvite(ctx, Invite{TokenHash: []byte{1}, Role: "member", ExpiresAt: fixedNow.Unix() + 10})
		q.InsertInvite(ctx, Invite{TokenHash: []byte{2}, Role: "member", ExpiresAt: fixedNow.Unix()}) // 期限ちょうどは切れ
		return nil
	})
	redeem := func(h byte) error {
		return s.Update(ctx, func(q *Queries) error { _, err := q.RedeemInvite(ctx, []byte{h}); return err })
	}
	if err := redeem(1); err != nil {
		t.Fatal(err)
	}
	for _, h := range []byte{1, 2, 9} {
		if err := redeem(h); !errors.Is(err, ErrInviteUnusable) {
			t.Fatalf("h=%d err=%v", h, err)
		}
	}
	in, _ := s.R.GetInvite(ctx, []byte{1})
	if in.UsedAt == nil || *in.UsedAt != fixedNow.Unix() {
		t.Fatalf("used_at=%v", in.UsedAt)
	}
}

func TestItemVersionAppendAndSeq(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, mkMember("a", "admin")); err != nil {
			return err
		}
		_, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "shared", MetaBlob: []byte{1}, CreatedAt: 1})
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	app := func(item string, ver int64, del bool) (ItemVersion, error) {
		var out ItemVersion
		err := s.Update(ctx, func(q *Queries) error {
			var err error
			out, err = q.AppendItemVersion(ctx, ItemVersion{VaultID: "v1", ItemID: item, Version: ver, Blob: []byte{9}, Deleted: del, AuthorMember: "a"})
			return err
		})
		return out, err
	}
	a1, err := app("i1", 1, false)
	if err != nil {
		t.Fatal(err)
	}
	b1, _ := app("i2", 1, false)
	a2, _ := app("i1", 2, true)
	if !(a1.Seq < b1.Seq && b1.Seq < a2.Seq) || a1.CreatedAt != fixedNow.Unix() {
		t.Fatalf("seq %d %d %d created=%d", a1.Seq, b1.Seq, a2.Seq, a1.CreatedAt)
	}
	// 競合: 版の飛び・重複は VersionConflictError。失敗時は change_log も増えない。
	before, _ := s.R.MaxSeq(ctx)
	for _, v := range []int64{2, 4} {
		_, err = app("i1", v, false)
		var vc *VersionConflictError
		if !errors.Is(err, ErrVersionConflict) || !errors.As(err, &vc) || vc.Current != 2 {
			t.Fatalf("v=%d err=%v", v, err)
		}
	}
	if after, _ := s.R.MaxSeq(ctx); after != before {
		t.Fatalf("change_log grew on conflict: %d -> %d", before, after)
	}
	// item_version.seq == change_log.seq、ref は "item:version"。
	chs, _ := s.R.ListChanges(ctx, []string{"v1"}, 0, 100)
	if len(chs) != 4 || chs[0].Kind != "vault" || chs[1].Ref != "i1:1" || chs[3].Ref != "i1:2" || chs[3].Seq != a2.Seq {
		t.Fatalf("%+v", chs)
	}
	got, _ := s.R.GetLatestItemVersion(ctx, "v1", "i1")
	if got.Version != 2 || !got.Deleted || got.Seq != a2.Seq {
		t.Fatalf("%+v", got)
	}
	hist, _ := s.R.ListItemVersions(ctx, "v1", "i1")
	if len(hist) != 2 {
		t.Fatalf("history=%d", len(hist))
	}
	if page, _ := s.R.ListChanges(ctx, []string{"v1"}, a1.Seq, 1); len(page) != 1 || page[0].Seq != b1.Seq {
		t.Fatalf("page=%+v", page)
	}
	if _, err := s.R.GetItemVersion(ctx, "v1", "nope", 1); !errors.Is(err, ErrNotFound) {
		t.Fatal(err)
	}
}

func TestMembershipKeyWrapAndFK(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.Update(ctx, func(q *Queries) error {
		_, err := q.UpsertMembership(ctx, Membership{VaultID: "nope", MemberID: "nope", Role: "editor", KeyGeneration: 1})
		return err
	})
	if !errors.Is(err, ErrForeignKey) {
		t.Fatalf("err=%v", err)
	}
	err = s.Update(ctx, func(q *Queries) error {
		q.InsertMember(ctx, mkMember("a", "admin"))
		q.InsertVault(ctx, Vault{ID: "v1", Kind: "shared", MetaBlob: []byte{1}, CreatedAt: 1})
		q.UpsertMembership(ctx, Membership{VaultID: "v1", MemberID: "a", Role: "editor", KeyGeneration: 1})
		_, err := q.InsertKeyWrap(ctx, KeyWrap{VaultID: "v1", MemberID: "a", KeyGeneration: 1, WrappedVK: []byte{7}})
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	err = s.Update(ctx, func(q *Queries) error {
		_, err := q.UpsertMembership(ctx, Membership{VaultID: "v1", MemberID: "a", Role: "bad", KeyGeneration: 1})
		return err
	})
	if !errors.Is(err, ErrCheckViolation) {
		t.Fatalf("err=%v", err)
	}
	if vs, _ := s.R.ListVaultsForMember(ctx, "a"); len(vs) != 1 {
		t.Fatalf("%v", vs)
	}
	if ws, _ := s.R.ListKeyWraps(ctx, "a", ""); len(ws) != 1 || ws[0].WrappedVK[0] != 7 {
		t.Fatalf("%v", ws)
	}
	// ロールバック: 失敗した Update は何も残さない。
	boom := errors.New("boom")
	s.Update(ctx, func(q *Queries) error {
		q.InsertMember(ctx, mkMember("z", "member"))
		return boom
	})
	if _, err := s.R.GetMember(ctx, "z"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("err=%v", err)
	}
}

func TestNonceAndOpsEvent(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	use := func(n string, ts int64) error {
		return s.Update(ctx, func(q *Queries) error { return q.ConsumeNonce(ctx, "d1", n, ts) })
	}
	if err := use("n1", 100); err != nil {
		t.Fatal(err)
	}
	if err := use("n1", 100); !errors.Is(err, ErrNonceReused) {
		t.Fatalf("err=%v", err)
	}
	use("n2", 500)
	var n int64
	s.Update(ctx, func(q *Queries) error { var err error; n, err = q.PurgeNonces(ctx, 200); return err })
	if n != 1 {
		t.Fatalf("purged=%d", n)
	}
	if err := use("n1", 600); err != nil {
		t.Fatalf("purged nonce should be reusable: %v", err)
	}
	s.Update(ctx, func(q *Queries) error { return q.InsertOpsEvent(ctx, "selfcheck", "ok") })
	evs, _ := s.R.ListOpsEvents(ctx, 0, 10)
	if len(evs) != 1 || evs[0].TS != fixedNow.Unix() || evs[0].Detail != "ok" {
		t.Fatalf("%+v", evs)
	}
}

func TestMetaAndDevice(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.Update(ctx, func(q *Queries) error {
		if err := q.EnsureMeta(ctx, "srv-1", "r1", 1); err != nil {
			return err
		}
		if err := q.EnsureMeta(ctx, "srv-2", "r2", 1); err != nil { // 2 回目は無視
			return err
		}
		q.InsertMember(ctx, mkMember("a", "admin"))
		if err := q.InsertDevice(ctx, Device{ID: "d1", MemberID: "a", SignPK: []byte{1}, Name: "iPhone", Status: "active"}); err != nil {
			return err
		}
		return q.TouchDevice(ctx, "d1")
	})
	if err != nil {
		t.Fatal(err)
	}
	m, _ := s.R.GetMeta(ctx)
	if m.ServerID != "srv-1" || m.SchemaVersion != 5 {
		t.Fatalf("%+v", m)
	}
	d, _ := s.R.GetDevice(ctx, "d1")
	if d.LastSeen == nil || *d.LastSeen != fixedNow.Unix() {
		t.Fatalf("%+v", d)
	}
	s.Update(ctx, func(q *Queries) error { return q.RevokeDevice(ctx, "d1") })
	if d, _ = s.R.GetDevice(ctx, "d1"); d.Status != "revoked" {
		t.Fatal(d)
	}
}

func TestBackupMethod(t *testing.T) {
	s, path := openTemp(t)
	dest := filepath.Join(filepath.Dir(path), "b.db")
	if err := s.Backup(context.Background(), dest); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dest); err != nil {
		t.Fatal(err)
	}
}

func TestStoreDoesNotDependOnAPI(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go not in PATH")
	}
	out, err := exec.Command("go", "list", "-deps", ".").CombinedOutput()
	if err != nil {
		t.Fatalf("go list: %v\n%s", err, out)
	}
	for _, l := range strings.Fields(string(out)) {
		if strings.Contains(l, "internal/api") {
			t.Fatalf("store depends on %s", l)
		}
	}
}

// recovery_wrap / recovery_auth_pk は往復で保存され、nil のまま渡すと NOT NULL 制約で失敗する(空 blob に置き換えない)。
func TestMemberRecoveryColumns(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	if err := s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, mkMember("a", "admin")) }); err != nil {
		t.Fatal(err)
	}
	a, err := s.R.GetMember(ctx, "a")
	if err != nil || string(a.RecoveryWrap) != "\x05" || string(a.RecoveryAuthPK) != "\x06" {
		t.Fatalf("a=%+v err=%v", a, err)
	}
	for _, c := range []struct {
		name string
		mod  func(*Member)
	}{
		{"recovery_wrap が nil", func(m *Member) { m.RecoveryWrap = nil }},
		{"recovery_auth_pk が nil", func(m *Member) { m.RecoveryAuthPK = nil }},
	} {
		m := mkMember("e", "member")
		c.mod(&m)
		err := s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, m) })
		if err == nil || !strings.Contains(err.Error(), "NOT NULL") {
			t.Errorf("%s: NOT NULL 違反のはずが %v", c.name, err)
		}
	}
	if _, err := s.R.GetMember(ctx, "e"); !errors.Is(err, ErrNotFound) {
		t.Errorf("失敗した挿入が残った: %v", err)
	}
}

// fn が panic しても書き込み接続を解放し、途中の書き込みは残らない。
func TestUpdateRollsBackOnPanic(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	func() {
		defer func() {
			if recover() == nil {
				t.Error("panic が伝わらなかった")
			}
		}()
		_ = s.Update(ctx, func(q *Queries) error {
			if err := q.InsertMember(ctx, mkMember("p", "member")); err != nil {
				t.Fatal(err)
			}
			panic("boom")
		})
	}()
	done := make(chan error, 1)
	go func() {
		done <- s.Update(ctx, func(q *Queries) error { return q.InsertMember(ctx, mkMember("q", "member")) })
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("panic 後の Update が進まない(トランザクションが残っている)")
	}
	if _, err := s.R.GetMember(ctx, "p"); !errors.Is(err, ErrNotFound) {
		t.Errorf("panic したトランザクションの書き込みが残った: %v", err)
	}
}

// 0002(系統の識別子): 0001 だけの既存 DB に適用すると適用前にバックアップを取り、既存の meta 行に乱数の restore_id が入る。
// 再実行は冪等(restore_id は変わらず、バックアップも増えない)。
func TestMigration0002BackfillsRestoreID(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	db, err := sql.Open("sqlite", dsn(path, false))
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	if err := migrateWith(ctx, db, path, testClock(), only0001(t)); err != nil {
		t.Fatal(err)
	}
	if _, err := db.ExecContext(ctx, `INSERT INTO meta (id, schema_version, server_id, proto_version) VALUES (1, 1, 'srv', 1)`); err != nil {
		t.Fatal(err)
	}
	db.Close()

	s, err := Open(ctx, path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	m, err := s.R.GetMeta(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if !isHex32(m.RestoreID) || m.RestoreEpoch != 0 || m.RestoreBaseID != nil || m.RestoreHeadSeq != nil || m.RestoredAt != nil || m.SchemaVersion != 5 {
		t.Fatalf("meta = %+v", m)
	}
	if b, _ := filepath.Glob(path + ".pre-v1-*"); len(b) != 1 {
		t.Fatalf("適用前バックアップ = %v", b)
	}
	s.Close()

	s, err = Open(ctx, path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	m2, _ := s.R.GetMeta(ctx)
	if m2.RestoreID != m.RestoreID {
		t.Fatal("再オープンで restore_id が変わった")
	}
	if b, _ := filepath.Glob(path + ".pre-*"); len(b) != 1 {
		t.Fatalf("再実行でバックアップが増えた: %v", b)
	}
}

func isHex32(s string) bool {
	if len(s) != 32 {
		return false
	}
	for _, c := range s {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

func TestMarkRestoredUpdatesMeta(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	if err := s.Update(ctx, func(q *Queries) error { return q.MarkRestored(ctx, "n", 1, 2) }); !errors.Is(err, ErrNotFound) {
		t.Fatalf("meta なしは ErrNotFound: %v", err)
	}
	s.Update(ctx, func(q *Queries) error { return q.EnsureMeta(ctx, "srv", "r0", 1) })
	m0, _ := s.R.GetMeta(ctx)
	if m0.RestoreID != "r0" || m0.RestoreEpoch != 0 || m0.RestoreBaseID != nil {
		t.Fatalf("%+v", m0)
	}
	for i, id := range []string{"r1", "r2"} {
		if err := s.Update(ctx, func(q *Queries) error { return q.MarkRestored(ctx, id, int64(10+i), 99) }); err != nil {
			t.Fatal(err)
		}
	}
	m, _ := s.R.GetMeta(ctx)
	if m.RestoreID != "r2" || m.RestoreEpoch != 2 || *m.RestoreBaseID != "r1" || *m.RestoreHeadSeq != 11 || *m.RestoredAt != 99 {
		t.Fatalf("%+v", m)
	}
}
