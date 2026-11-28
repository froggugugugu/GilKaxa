package store

import (
	"context"
	"errors"
	"testing"
)

func TestGetKeyWrap(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	err := s.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, mkMember("m1", "member")); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "personal", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
			return err
		}
		_, err := q.InsertKeyWrap(ctx, KeyWrap{VaultID: "v1", MemberID: "m1", KeyGeneration: 2, WrappedVK: []byte{7, 7}})
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	w, err := s.R.GetKeyWrap(ctx, "v1", "m1", 2)
	if err != nil || w.KeyGeneration != 2 || string(w.WrappedVK) != "\x07\x07" {
		t.Fatalf("GetKeyWrap = %+v, %v", w, err)
	}
	if _, err := s.R.GetKeyWrap(ctx, "v1", "m1", 1); !errors.Is(err, ErrNotFound) {
		t.Fatalf("世代違いは ErrNotFound のはず: %v", err)
	}
}

// PurgeItemVersions: 現行値と直前版は古くても残し、それ以前の古い版だけを消す。change_log も同じ seq を消す。
func TestPurgeItemVersions(t *testing.T) {
	s, _ := openTemp(t)
	ctx := context.Background()
	const old, recent = int64(100), int64(10_000)
	put := func(q *Queries, item string, ver int64, at int64, del bool) {
		t.Helper()
		if _, err := q.AppendItemVersion(ctx, ItemVersion{VaultID: "v1", ItemID: item, Version: ver, Blob: []byte{1}, Deleted: del, AuthorMember: "m1", CreatedAt: at}); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Update(ctx, func(q *Queries) error {
		if err := q.InsertMember(ctx, mkMember("m1", "member")); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, Vault{ID: "v1", Kind: "personal", MetaBlob: []byte{9}, CreatedAt: 1}); err != nil {
			return err
		}
		for v := int64(1); v <= 5; v++ { // a: 5 版すべて古い → 4, 5 が残る
			put(q, "a", v, old, false)
		}
		put(q, "b", 1, old, false) // b: 1 だけ古い、現行 3 → 1 は消える
		put(q, "b", 2, recent, false)
		put(q, "b", 3, recent, false)
		put(q, "c", 1, old, false) // c: 2 版とも古いが現行と直前 → 残る
		put(q, "c", 2, old, false)
		put(q, "d", 1, old, false) // d: 現行が古い tombstone → tombstone(3)と直前(2)が残り 1 は消える
		put(q, "d", 2, old, false)
		put(q, "d", 3, old, true)
		for v := int64(1); v <= 4; v++ { // e: 新しい → 何も消えない
			put(q, "e", v, recent, false)
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	before, _ := s.R.MaxSeq(ctx)
	var n int64
	if err := s.Update(ctx, func(q *Queries) (err error) { n, err = q.PurgeItemVersions(ctx, 5_000); return }); err != nil {
		t.Fatal(err)
	}
	// a: 1,2,3 / b: 1 / d: 1 = 5 件
	if n != 5 {
		t.Fatalf("削除件数 = %d, want 5", n)
	}
	want := map[string][]int64{"a": {4, 5}, "b": {2, 3}, "c": {1, 2}, "d": {2, 3}, "e": {1, 2, 3, 4}}
	for item, vers := range want {
		got, err := s.R.ListItemVersions(ctx, "v1", item)
		if err != nil {
			t.Fatal(err)
		}
		if len(got) != len(vers) {
			t.Fatalf("%s: %d 版, want %v", item, len(got), vers)
		}
		for i, v := range got {
			if v.Version != vers[i] {
				t.Errorf("%s[%d] = v%d, want v%d", item, i, v.Version, vers[i])
			}
		}
	}
	if after, _ := s.R.MaxSeq(ctx); after != before {
		t.Errorf("MaxSeq が変わった: %d → %d", before, after)
	}
	// change_log: item の行は残った版の数と同じ(vault の 1 行は別)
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
	if items != 2+2+2+2+4 {
		t.Errorf("change_log の item 行 = %d, want 12", items)
	}
	// 再実行しても何も消えない(冪等)
	if err := s.Update(ctx, func(q *Queries) (err error) { n, err = q.PurgeItemVersions(ctx, 5_000); return }); err != nil || n != 0 {
		t.Fatalf("再実行 = %d, %v", n, err)
	}
}
