package store

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
	"testing/fstest"

	"gilkaxa/server/migrations"
)

// 0003(共有の保管庫。ADR-020): M1 の DB(0001 + 0002)に適用すると、個人の保管庫の持ち主が本人になり、
// 既存の保管庫・版は世代 1、包みは送り主なし(匿名の包みのまま)になる。共有の保管庫(M1 には作る口が無い)は持ち主なし。
func TestMigration0003BackfillsOwnerAndGeneration(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	db, err := sql.Open("sqlite", dsn(path, false))
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	m1 := fstest.MapFS{}
	for _, name := range []string{"0001_init.sql", "0002_restore.sql"} {
		body, err := migrations.FS.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		m1[name] = &fstest.MapFile{Data: body}
	}
	if err := migrateWith(ctx, db, path, testClock(), m1); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{
		`INSERT INTO meta (id, schema_version, server_id, proto_version, restore_id) VALUES (1, 2, 'srv', 1, 'rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr')`,
		`INSERT INTO member (id, display_name, role, personal_pk, account_auth_pk, kdf_salt, kdf_params, e_wrap_personal_sk, recovery_wrap, recovery_auth_pk, created_at, status)
		 VALUES ('m1', 'a', 'member', x'01', x'02', x'03', '{}', x'04', x'05', x'06', 1, 'active'),
		        ('m2', 'b', 'member', x'11', x'12', x'13', '{}', x'14', x'15', x'16', 1, 'active')`,
		`INSERT INTO vault (id, kind, meta_blob, created_at) VALUES ('vp', 'personal', x'09', 1), ('vs', 'shared', x'09', 1)`,
		`INSERT INTO membership (vault_id, member_id, role, key_generation) VALUES ('vp', 'm1', 'editor', 1), ('vs', 'm1', 'editor', 1), ('vs', 'm2', 'viewer', 1)`,
		`INSERT INTO vault_key_wrap (vault_id, member_id, key_generation, wrapped_vk) VALUES ('vp', 'm1', 1, x'aa')`,
		`INSERT INTO change_log (seq, vault_id, kind, ref) VALUES (1, 'vp', 'item', 'i1:1')`,
		`INSERT INTO item_version (vault_id, item_id, version, seq, blob, deleted, author_member, created_at) VALUES ('vp', 'i1', 1, 1, x'bb', 0, 'm1', 1)`,
	} {
		if _, err := db.ExecContext(ctx, q); err != nil {
			t.Fatalf("%v: %s", err, q)
		}
	}
	db.Close()

	s, err := Open(ctx, path, Options{Clock: testClock()})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	vp, err := s.R.GetVault(ctx, "vp")
	if err != nil || vp.OwnerMember == nil || *vp.OwnerMember != "m1" || vp.KeyGeneration != 1 || vp.RotationPending {
		t.Fatalf("個人の保管庫 = %+v %v", vp, err)
	}
	if vs, err := s.R.GetVault(ctx, "vs"); err != nil || vs.OwnerMember != nil || vs.KeyGeneration != 1 {
		t.Fatalf("共有の保管庫 = %+v %v", vs, err)
	}
	if w, err := s.R.GetKeyWrap(ctx, "vp", "m1", 1); err != nil || w.WrappedBy != nil {
		t.Fatalf("包み = %+v %v", w, err)
	}
	if it, err := s.R.GetItemVersion(ctx, "vp", "i1", 1); err != nil || it.KeyGeneration != 1 || it.Resealed {
		t.Fatalf("版 = %+v %v", it, err)
	}
	if v, err := s.R.RosterVersion(ctx); err != nil || v != 0 {
		t.Fatalf("名簿の版 = %d %v", v, err)
	}
	if b, _ := filepath.Glob(path + ".pre-v2-*"); len(b) != 1 {
		t.Fatalf("適用前のバックアップ = %v", b)
	}
}

// 外れた記録つきの変更の取得: 自分が外れたときの 1 件だけが、保管庫のメンバーでなくなった後も届く。
func TestListChangesForMemberIncludesOwnRemoval(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	var removedSeq int64
	if err := s.Update(ctx, func(q *Queries) error {
		for _, id := range []string{"m1", "m2"} {
			if err := q.InsertMember(ctx, mkMember(id, "member")); err != nil {
				return err
			}
		}
		owner := "m1"
		if _, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "shared", MetaBlob: []byte{1}, CreatedAt: 1, OwnerMember: &owner}); err != nil {
			return err
		}
		for _, id := range []string{"m1", "m2"} {
			if _, err := q.UpsertMembership(ctx, Membership{VaultID: "v1", MemberID: id, Role: "editor", KeyGeneration: 1}); err != nil {
				return err
			}
			if _, err := q.InsertKeyWrap(ctx, KeyWrap{VaultID: "v1", MemberID: id, KeyGeneration: 1, WrappedVK: []byte{1}, WrappedBy: &owner}); err != nil {
				return err
			}
		}
		var err error
		if removedSeq, err = q.DeleteMembership(ctx, "v1", "m2"); err != nil {
			return err
		}
		if n, err := q.DeleteKeyWraps(ctx, "v1", "m2"); err != nil || n != 1 {
			t.Fatalf("消した包み = %d %v", n, err)
		}
		if err := q.PutMembershipRemoved(ctx, MembershipRemoved{VaultID: "v1", MemberID: "m2", Seq: removedSeq, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		_, err = q.TouchVault(ctx, "v1")
		return err
	}); err != nil {
		t.Fatal(err)
	}
	got, err := s.R.ListChangesForMember(ctx, "m2", true, 0, 100)
	if err != nil || len(got) != 1 || got[0].Seq != removedSeq || got[0].Kind != "membership" {
		t.Fatalf("外された本人 = %+v %v", got, err)
	}
	if got, err := s.R.ListChangesForMember(ctx, "m2", false, 0, 100); err != nil || len(got) != 0 {
		t.Fatalf("版 1 の端末には届けない: %+v %v", got, err)
	}
	// 残っているメンバーには保管庫の変更の全部が届く(ListChanges と同じ)。版 1 の端末には共有の保管庫を見せない
	all, err1 := s.R.ListChangesForMember(ctx, "m1", true, 0, 100)
	plain, err2 := s.R.ListChanges(ctx, []string{"v1"}, 0, 100)
	if err1 != nil || err2 != nil || len(all) != len(plain) || len(all) == 0 {
		t.Fatalf("メンバーの取得が ListChanges と違う: %d / %d(%v %v)", len(all), len(plain), err1, err2)
	}
	if got, err := s.R.ListChangesForMember(ctx, "m1", false, 0, 100); err != nil || len(got) != 0 {
		t.Fatalf("版 1 の端末に共有の保管庫が届いた: %+v %v", got, err)
	}
	r, err := s.R.GetMembershipRemoved(ctx, "v1", "m2")
	if err != nil || r.Seq != removedSeq || r.RemovedAt != testClock().Now().Unix() {
		t.Fatalf("外れた記録 = %+v %v", r, err)
	}
}

// View は 1 つの読み取りの取引: 中の読み取りは同じ時点の DB を見て、書き込みはできない。
func TestViewIsReadOnlySnapshot(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.View(ctx, func(q *Queries) error {
		before, err := q.MaxSeq(ctx)
		if err != nil {
			return err
		}
		// 取引の外(書き込みプール)で変更を積んでも、この取引からは見えない
		if err := s.Update(ctx, func(w *Queries) error {
			if err := w.InsertMember(ctx, mkMember("m1", "member")); err != nil {
				return err
			}
			owner := "m1"
			_, err := w.InsertVault(ctx, Vault{ID: "v1", Kind: "shared", MetaBlob: []byte{1}, CreatedAt: 1, OwnerMember: &owner})
			return err
		}); err != nil {
			return err
		}
		after, err := q.MaxSeq(ctx)
		if err != nil {
			return err
		}
		if after != before {
			t.Fatalf("取引の途中で先頭の seq が動いた: %d → %d", before, after)
		}
		if err := q.InsertOpsEvent(ctx, "x", "y"); err == nil {
			t.Fatal("読み取りの取引で書き込めた")
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if n, _ := s.R.MaxSeq(ctx); n == 0 {
		t.Fatal("取引の後は新しい変更が見えるはず")
	}
}
