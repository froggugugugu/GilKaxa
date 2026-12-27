package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"testing"
	"testing/fstest"

	"gilkaxa/server/migrations"
)

// protocol/vectors/item_retention.json の server_purge を、実際の DB と PurgeItemVersions でたどる
// (履歴・古い世代の版・ゴミ箱。2026-12-25 人間の決定)。消した版の change_log も消えること、現行値が残ることも確かめる。
func TestItemRetentionVectorsPurge(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/vectors/item_retention.json")
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				VaultGeneration  int64 `json:"vault_generation"`
				Now              int64 `json:"now"`
				RetentionSeconds int64 `json:"retention_seconds"`
				Versions         []struct {
					Version       int64 `json:"version"`
					KeyGeneration int64 `json:"key_generation"`
					Deleted       bool  `json:"deleted"`
					CreatedAt     int64 `json:"created_at"`
				} `json:"versions"`
			} `json:"input"`
			Expected struct {
				Kept   []int64 `json:"kept_versions"`
				Purged []int64 `json:"purged_versions"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	ran := 0
	for _, v := range doc.Vectors {
		if v.Mode != "server_purge" {
			continue
		}
		ran++
		t.Run(v.ID, func(t *testing.T) {
			s, _ := openTemp(t)
			ctx := context.Background()
			if err := s.Update(ctx, func(q *Queries) error {
				if err := q.InsertMember(ctx, mkMember("m1", "member")); err != nil {
					return err
				}
				if _, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "shared", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
					return err
				}
				if _, err := q.x.ExecContext(ctx, `UPDATE vault SET key_generation = ? WHERE id = 'v1'`, v.Input.VaultGeneration); err != nil {
					return err
				}
				for _, iv := range v.Input.Versions {
					blob := []byte{1}
					if iv.Deleted {
						blob = nil
					}
					if _, err := q.AppendItemVersion(ctx, ItemVersion{VaultID: "v1", ItemID: "x", Version: iv.Version, Blob: blob, Deleted: iv.Deleted,
						AuthorMember: "m1", CreatedAt: iv.CreatedAt, KeyGeneration: iv.KeyGeneration}); err != nil {
						return err
					}
				}
				return nil
			}); err != nil {
				t.Fatal(err)
			}
			var n int64
			if err := s.Update(ctx, func(q *Queries) (err error) {
				n, err = q.PurgeItemVersions(ctx, v.Input.Now-v.Input.RetentionSeconds)
				return
			}); err != nil {
				t.Fatal(err)
			}
			left, err := s.R.ListItemVersions(ctx, "v1", "x")
			if err != nil {
				t.Fatal(err)
			}
			got := []int64{}
			for _, iv := range left {
				got = append(got, iv.Version)
			}
			if !reflect.DeepEqual(got, v.Expected.Kept) || n != int64(len(v.Expected.Purged)) {
				t.Fatalf("残った版 = %v(消した件数 %d)、期待は残す %v・消す %v", got, n, v.Expected.Kept, v.Expected.Purged)
			}
			ch, err := s.R.ListChanges(ctx, []string{"v1"}, 0, 1000)
			if err != nil {
				t.Fatal(err)
			}
			items := 0
			for _, c := range ch {
				if c.Kind == "item" {
					items++
				}
			}
			if items != len(v.Expected.Kept) {
				t.Fatalf("change_log の item 行 = %d、残った版 = %d", items, len(v.Expected.Kept))
			}
		})
	}
	if ran < 10 {
		t.Fatalf("server_purge のベクタが %d 件しか無い", ran)
	}
}

// 封じ直しの版の元の更新者・更新日時は、書いた値がそのまま読める。入れなければ NULL(nil)。
func TestItemVersionOriginRoundTrip(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	author, at := "m1", int64(123)
	if err := s.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, mkMember("m1", "member")); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "personal", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
			return err
		}
		if _, err := q.AppendItemVersion(ctx, ItemVersion{VaultID: "v1", ItemID: "x", Version: 1, Blob: []byte{1}, AuthorMember: "m1"}); err != nil {
			return err
		}
		_, err := q.AppendItemVersion(ctx, ItemVersion{VaultID: "v1", ItemID: "x", Version: 2, Blob: []byte{2}, AuthorMember: "m1", Resealed: true,
			OrigAuthorMember: &author, OrigCreatedAt: &at})
		return err
	}); err != nil {
		t.Fatal(err)
	}
	v1, _ := s.R.GetItemVersion(ctx, "v1", "x", 1)
	v2, err := s.R.GetLatestItemVersion(ctx, "v1", "x")
	if err != nil || v1.OrigAuthorMember != nil || v1.OrigCreatedAt != nil {
		t.Fatalf("封じ直しでない版 = %+v %v", v1, err)
	}
	if v2.OrigAuthorMember == nil || *v2.OrigAuthorMember != "m1" || v2.OrigCreatedAt == nil || *v2.OrigCreatedAt != 123 {
		t.Fatalf("封じ直しの版 = %+v", v2)
	}
}

// 0005: 0004 の退避(1 人 1 行)は、そのまま 1 行めとして引き継ぐ。同じ人にもう 1 行積める。
func TestMigration0005CarriesRecoveryUndo(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "gilkaxa.db")
	db, err := sql.Open("sqlite", dsn(path, false))
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	doneAt := fixedNow.Unix() - 3600 // 1 時間前の完了(期限内)
	upTo4 := fstest.MapFS{}
	for _, name := range []string{"0001_init.sql", "0002_restore.sql", "0003_sharing.sql", "0004_family_recovery.sql"} {
		body, err := migrations.FS.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		upTo4[name] = &fstest.MapFile{Data: body}
	}
	if err := migrateWith(ctx, db, path, testClock(), upTo4); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{
		`INSERT INTO meta (id, schema_version, server_id, proto_version, restore_id) VALUES (1, 4, 'srv', 2, 'rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr')`,
		`INSERT INTO member (id, display_name, role, personal_pk, account_auth_pk, kdf_salt, kdf_params, e_wrap_personal_sk, recovery_wrap, recovery_auth_pk, created_at, status)
		 VALUES ('m1', 'a', 'member', x'01', x'02', x'03', '{}', x'04', x'05', x'06', 1, 'active')`,
		`INSERT INTO vault (id, kind, meta_blob, created_at) VALUES ('vp', 'personal', x'09', 1)`,
		`INSERT INTO change_log (seq, vault_id, kind, ref) VALUES (1, 'vp', 'item', 'i1:1')`,
		`INSERT INTO item_version (vault_id, item_id, version, seq, blob, deleted, author_member, created_at, key_generation, resealed) VALUES ('vp', 'i1', 1, 1, x'bb', 0, 'm1', 1, 1, 1)`,
		`INSERT INTO recovery_undo (member_id, request_id, completed_at, new_device_id, kdf_salt, kdf_params, account_auth_pk, e_wrap_personal_sk, recovery_wrap, recovery_auth_pk)
		 VALUES ('m1', 'req-1', ` + strconv.FormatInt(doneAt, 10) + `, 'dev-new', x'a1', '{}', x'a2', x'a3', x'a4', x'a5')`,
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
	us, err := s.R.ListRecoveryUndo(ctx, "m1")
	if err != nil || len(us) != 1 || us[0].RequestID != "req-1" || us[0].CompletedAt != doneAt || us[0].AdminSignWrap != nil ||
		string(us[0].AccountAuthPK) != "\xa2" || us[0].NewDeviceID != "dev-new" {
		t.Fatalf("引き継いだ退避 = %+v %v", us, err)
	}
	// 0005 より前の封じ直しの版は、元の値を持たない
	if v, err := s.R.GetItemVersion(ctx, "vp", "i1", 1); err != nil || !v.Resealed || v.OrigAuthorMember != nil || v.OrigCreatedAt != nil {
		t.Fatalf("前からの版 = %+v %v", v, err)
	}
	if err := s.Update(ctx, func(q *Queries) error {
		return q.StashRecoveryUndo(ctx, RecoveryUndo{MemberID: "m1", RequestID: "req-2", NewDeviceID: "dev-2", KDFSalt: []byte{1}, KDFParams: "{}",
			AccountAuthPK: []byte{2}, EWrapPersonalSK: []byte{3}, RecoveryWrap: []byte{4}, RecoveryAuthPK: []byte{5}})
	}); err != nil {
		t.Fatal(err)
	}
	if us, _ = s.R.ListRecoveryUndo(ctx, "m1"); len(us) != 2 || us[0].RequestID != "req-2" || us[1].RequestID != "req-1" || us[0].ID <= us[1].ID {
		t.Fatalf("積んだ後 = %+v", us)
	}
}
