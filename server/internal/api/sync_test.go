package api

import (
	"encoding/base64"
	"fmt"
	"testing"
)

type t17SyncResp struct {
	Changes []struct {
		Seq        int64     `json:"seq"`
		Kind       string    `json:"kind"`
		VaultID    string    `json:"vault_id"`
		Vault      *struct{} `json:"vault"`
		Membership *struct {
			MemberID string `json:"member_id"`
			Role     string `json:"role"`
		} `json:"membership"`
		KeyWrap *struct {
			MemberID  string `json:"member_id"`
			WrappedVK string `json:"wrapped_vk"`
		} `json:"key_wrap"`
		Item *itemJSON `json:"item"`
	} `json:"changes"`
	Cursor  int64 `json:"cursor"`
	HasMore bool  `json:"has_more"`
	HeadSeq int64 `json:"head_seq"`
	Members []struct {
		ID          string  `json:"id"`
		ApprovalSig *string `json:"approval_sig"`
		Status      string  `json:"status"`
	} `json:"members"`
}

func (e *t17Env) sync(actor, query string) t17SyncResp {
	e.t.Helper()
	rec := e.do(actor, "GET", "/v1/sync"+query, "")
	if rec.Code != 200 {
		e.t.Fatalf("sync%s: %d %s", query, rec.Code, rec.Body.String())
	}
	var r t17SyncResp
	t17Decode(e.t, rec, &r)
	return r
}

func TestT17SyncPagingAndIsolation(t *testing.T) {
	e := t17New(t)
	// 共有保管庫に 3 アイテム、他メンバーの保管庫に 2 アイテム
	for i := 1; i <= 3; i++ {
		e.put("editor", t17Vault, t17ItemID(i), 0, []byte{byte(i)})
	}
	e.put("editor", t17Vault, t17ItemID(1), 1, []byte("v2"))
	e.put("other", t17OtherVault, t17ItemID(50), 0, []byte("secret-1"))
	e.put("other", t17OtherVault, t17ItemID(51), 0, []byte("secret-2"))
	e.del("editor", t17Vault, t17ItemID(2), 1)

	// 全件: seq 昇順、他メンバーの保管庫は一切返さない(FR-004)
	all := e.sync("editor", "")
	if all.HasMore {
		t.Fatal("has_more のはずがない")
	}
	var prev int64
	kinds := map[string]int{}
	for _, c := range all.Changes {
		if c.Seq <= prev {
			t.Fatalf("seq が昇順でない: %d の後に %d", prev, c.Seq)
		}
		prev = c.Seq
		if c.VaultID == t17OtherVault {
			t.Fatalf("他メンバーの保管庫の変更が返った: %+v", c)
		}
		if c.Item != nil && c.Item.VaultID != t17Vault {
			t.Fatalf("他の保管庫のアイテム: %+v", c.Item)
		}
		kinds[c.Kind]++
	}
	// vault 1 + membership 3 + key_wrap(自分宛て)1 + item 5(3 作成 + 更新 + 削除)
	if kinds["vault"] != 1 || kinds["membership"] != 3 || kinds["key_wrap"] != 1 || kinds["item"] != 5 {
		t.Fatalf("種別の件数 = %v", kinds)
	}
	if all.Cursor != prev || all.HeadSeq != e.maxSeq() || all.HeadSeq < all.Cursor {
		t.Fatalf("cursor %d head %d max %d", all.Cursor, all.HeadSeq, e.maxSeq())
	}
	// key_wrap は自分宛てだけ(viewer の包みは editor に返さない)
	for _, c := range all.Changes {
		if c.KeyWrap != nil && (c.KeyWrap.MemberID != t17Editor || c.KeyWrap.WrappedVK != base64.StdEncoding.EncodeToString([]byte("wrap-editor"))) {
			t.Fatalf("他メンバーの key_wrap: %+v", c.KeyWrap)
		}
	}
	// tombstone: deleted = true、blob は空
	var sawTomb bool
	for _, c := range all.Changes {
		if c.Item != nil && c.Item.Deleted {
			sawTomb = true
			if c.Item.Blob != "" || c.Item.Version != 2 || c.Item.ItemID != t17ItemID(2) {
				t.Fatalf("tombstone = %+v", c.Item)
			}
		}
	}
	if !sawTomb {
		t.Fatal("tombstone が同期に出ない")
	}

	// ページング: limit=3 ずつ辿ると全件と同じ順序・同じ内容
	var paged []int64
	since, pages := int64(0), 0
	for {
		r := e.sync("editor", fmt.Sprintf("?since=%d&limit=3", since))
		pages++
		if len(r.Changes) > 3 {
			t.Fatalf("limit 超過: %d", len(r.Changes))
		}
		for _, c := range r.Changes {
			paged = append(paged, c.Seq)
		}
		if r.Cursor < since {
			t.Fatalf("cursor 逆行 %d < %d", r.Cursor, since)
		}
		since = r.Cursor
		if !r.HasMore {
			break
		}
		if pages > 20 {
			t.Fatal("ページングが終わらない")
		}
	}
	if len(paged) != len(all.Changes) {
		t.Fatalf("ページング合計 %d 件, 全件 %d 件", len(paged), len(all.Changes))
	}
	for i, c := range all.Changes {
		if paged[i] != c.Seq {
			t.Fatalf("paged[%d] = %d, want %d", i, paged[i], c.Seq)
		}
	}
	if pages < 3 {
		t.Fatalf("ページ数 %d(limit=3 なら 3 以上のはず)", pages)
	}

	// 変更なし: cursor は since のまま
	none := e.sync("editor", fmt.Sprintf("?since=%d", all.HeadSeq))
	if len(none.Changes) != 0 || none.Cursor != all.HeadSeq || none.HasMore {
		t.Fatalf("変更なし = %+v", none)
	}
	// since が head より先でも空で、cursor は since のまま
	far := e.sync("editor", "?since=999999")
	if len(far.Changes) != 0 || far.Cursor != 999999 {
		t.Fatalf("far = %+v", far)
	}

	// 他メンバー: 自分の保管庫の 3 件だけ(vault + membership + item 2)
	o := e.sync("other", "")
	var items int
	for _, c := range o.Changes {
		if c.VaultID != t17OtherVault {
			t.Fatalf("other に共有保管庫の変更: %+v", c)
		}
		if c.Item != nil {
			items++
		}
	}
	if items != 2 {
		t.Fatalf("other のアイテム = %d", items)
	}
	// viewer は共有保管庫を読める(自分宛ての key_wrap は viewer の包み)
	v := e.sync("viewer", "")
	var wraps int
	for _, c := range v.Changes {
		if c.KeyWrap != nil {
			wraps++
			if c.KeyWrap.MemberID != t17Viewer {
				t.Fatalf("viewer に他人の包み: %+v", c.KeyWrap)
			}
		}
	}
	if wraps != 1 {
		t.Fatalf("viewer の key_wrap = %d", wraps)
	}
	// メンバーディレクトリは毎回全員分。未承認は approval_sig が null
	if len(all.Members) != 4 {
		t.Fatalf("members = %d", len(all.Members))
	}
	for _, m := range all.Members {
		if m.ApprovalSig != nil {
			t.Fatalf("approval_sig は null のはず: %+v", m)
		}
	}
}

func TestT17SyncBadQuery(t *testing.T) {
	e := t17New(t)
	for _, q := range []string{"?since=-1", "?since=x", "?since=01", "?since=1&since=2", "?limit=0", "?limit=1001", "?limit=x", "?limit=1&limit=2", "?since="} {
		rec := e.do("editor", "GET", "/v1/sync"+q, "")
		if rec.Code != 400 || t17Code(t, rec) != "bad_request" {
			t.Errorf("%s: %d", q, rec.Code)
		}
	}
	for _, q := range []string{"?limit=1", "?limit=1000", "?since=0&limit=200"} {
		if rec := e.do("editor", "GET", "/v1/sync"+q, ""); rec.Code != 200 {
			t.Errorf("%s: %d", q, rec.Code)
		}
	}
}

// 同じ入力列なら同じ結果(同値時の順序は seq)。別々の DB に同じ操作列を流し、同期の応答を丸ごと比べる。
func TestT17Deterministic(t *testing.T) {
	run := func() (string, string) {
		e := t17New(t)
		a, b, c := t17ItemID(1), t17ItemID(2), t17ItemID(3)
		e.put("editor", t17Vault, a, 0, []byte("a1"))
		e.put("editor", t17Vault, b, 0, []byte("b1"))
		e.put("editor", t17Vault, a, 1, []byte("a2"))
		e.put("editor", t17Vault, a, 1, []byte("conflict"))
		e.put("viewer", t17Vault, c, 0, []byte("nope"))
		e.put("editor", t17Vault, c, 0, []byte("c1"))
		e.del("editor", t17Vault, b, 1)
		return e.do("editor", "GET", "/v1/sync", "").Body.String(), e.do("viewer", "GET", t17Path(t17Vault, a)+"/versions", "").Body.String()
	}
	s1, v1 := run()
	s2, v2 := run()
	if s1 != s2 || v1 != v2 {
		t.Fatalf("同じ入力列で結果が違う:\n%s\n%s", s1, s2)
	}
}
