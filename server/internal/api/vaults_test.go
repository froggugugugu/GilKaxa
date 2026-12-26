package api

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"sort"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// T121: 共有の保管庫とメンバーシップ(ADR-020)。持ち主だけがメンバーを出し入れでき、選ばれていないメンバーは包みも版も取れない。

const (
	t121Vault    = "aaaaaaaa-0000-4000-8000-000000000121" // editor が作る共有の保管庫
	t121Personal = "aaaaaaaa-0000-4000-8000-000000000122" // editor の個人の保管庫
)

// t121New は T18 の環境(editor / viewer / other / pending と管理者)に、共有・名簿・管理のモジュールを配線する。
func t121New(t *testing.T) *t17Env {
	t.Helper()
	e := t18New(t)
	ctx := context.Background()
	clock := store.ClockFunc(func() time.Time { return time.Unix(t17Now, 0) })
	a := auth.New(auth.Config{Store: e.st, Clock: clock, RateLimit: 1_000_000})
	ds := service.NewDeviceService(e.st)
	od := OnboardingDeps{Members: service.NewMemberService(e.st, clock), Auth: a, Clock: clock}
	vs := service.NewVaultService(e.st, clock)
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv", ServerVersion: "0.0.0-test"},
		ItemsModule(service.NewItemService(e.st), a, nil), SyncModule(service.NewSyncService(e.st), a, nil),
		AdminDevicesModule(ds, a), AdminStatusModule(ds, a), AdminMembersModule(od),
		VaultsModule(vs, a, nil), RosterModule(service.NewRosterService(e.st), a))
	// editor の個人の保管庫(持ち主つき。招待の引き換えが作る形)
	owner := t17Editor
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		if _, err := q.InsertVault(ctx, store.Vault{ID: t121Personal, Kind: "personal", MetaBlob: []byte{8}, CreatedAt: 1, OwnerMember: &owner}); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: t121Personal, MemberID: t17Editor, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		_, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: t121Personal, MemberID: t17Editor, KeyGeneration: 1, WrappedVK: []byte("wrap-personal")})
		return err
	}); err != nil {
		t.Fatal(err)
	}
	return e
}

// t121Wrap は長さだけ正しい包み(109 バイト)。サーバーは中身を見ない。
func t121Wrap(tag byte) string {
	return base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{tag}, WrappedVKV2Len))
}

func t121Create(e *t17Env, actor, vault string) *httptest.ResponseRecorder {
	return e.do(actor, "POST", "/v1/vaults", fmt.Sprintf(`{"id":%q,"meta_blob":%q,"wrapped_vk":%q}`,
		vault, t121Meta(1), t121Wrap(1)))
}

// t121Meta は長さだけもっともらしい meta_blob(40 バイト以上)。サーバーは中身を見ない。
func t121Meta(tag byte) string {
	return base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{tag}, 48))
}

func t121MemberPath(vault, member string) string { return "/v1/vaults/" + vault + "/members/" + member }

func t121Add(e *t17Env, actor, vault, member, role string, gens ...int64) *httptest.ResponseRecorder {
	wraps := []string{}
	for _, g := range gens {
		wraps = append(wraps, fmt.Sprintf(`{"key_generation":%d,"wrapped_vk":%q}`, g, t121Wrap(byte(10+g))))
	}
	return e.do(actor, "PUT", t121MemberPath(vault, member), fmt.Sprintf(`{"role":%q,"key_wraps":[%s]}`, role, strings.Join(wraps, ",")))
}

func t121Want(t *testing.T, rec *httptest.ResponseRecorder, status int, code, what string) {
	t.Helper()
	if rec.Code != status {
		t.Fatalf("%s: status = %d(期待 %d): %s", what, rec.Code, status, rec.Body.String())
	}
	if code != "" {
		if got := t17Code(t, rec); got != code {
			t.Fatalf("%s: code = %q(期待 %q)", what, got, code)
		}
	}
}

type t121Sync struct {
	Changes []struct {
		Seq     int64  `json:"seq"`
		Kind    string `json:"kind"`
		VaultID string `json:"vault_id"`
		Vault   *struct {
			OwnerMember     *string `json:"owner_member"`
			KeyGeneration   int64   `json:"key_generation"`
			RotationPending bool    `json:"rotation_pending"`
		} `json:"vault"`
		Membership *struct {
			MemberID      string `json:"member_id"`
			Role          string `json:"role"`
			KeyGeneration int64  `json:"key_generation"`
			Removed       bool   `json:"removed"`
		} `json:"membership"`
		KeyWrap *struct {
			MemberID      string  `json:"member_id"`
			KeyGeneration int64   `json:"key_generation"`
			WrappedVK     string  `json:"wrapped_vk"`
			WrappedBy     *string `json:"wrapped_by"`
		} `json:"key_wrap"`
		Item *itemJSON `json:"item"`
	} `json:"changes"`
	Cursor        int64 `json:"cursor"`
	RosterVersion int64 `json:"roster_version"`
}

func t121Pull(e *t17Env, actor string, since int64, proto int64) t121Sync {
	e.t.Helper()
	rec := e.doProto(actor, "GET", fmt.Sprintf("/v1/sync?since=%d&limit=1000", since), "", proto)
	if rec.Code != 200 {
		e.t.Fatalf("sync: %d %s", rec.Code, rec.Body.String())
	}
	var r t121Sync
	t17Decode(e.t, rec, &r)
	return r
}

// forVault は保管庫 vault の変更の種別ごとの件数。
func (s t121Sync) forVault(vault string) map[string]int {
	out := map[string]int{}
	for _, c := range s.Changes {
		if c.VaultID == vault {
			out[c.Kind]++
		}
	}
	return out
}

func TestT121CreateVault(t *testing.T) {
	e := t121New(t)
	rec := t121Create(e, "editor", t121Vault)
	t121Want(t, rec, 201, "", "作成")
	var v syncVaultJSON
	t17Decode(t, rec, &v)
	if v.Kind != "shared" || v.OwnerMember == nil || *v.OwnerMember != t17Editor || v.KeyGeneration != 1 || v.RotationPending {
		t.Fatalf("vault = %+v", v)
	}
	t121Want(t, t121Create(e, "editor", t121Vault), 409, "already_exists", "同じ ID")
	t121Want(t, t121Create(e, "pending", "aaaaaaaa-0000-4000-8000-000000000199"), 403, "member_not_approved", "承認待ち")
	for name, body := range map[string]string{
		"ID が不正":   `{"id":"X","meta_blob":"AA==","wrapped_vk":"` + t121Wrap(1) + `"}`,
		"包みが匿名の長さ": `{"id":"aaaaaaaa-0000-4000-8000-000000000198","meta_blob":"AA==","wrapped_vk":"` + base64.StdEncoding.EncodeToString(make([]byte, 80)) + `"}`,
		"meta が空":  `{"id":"aaaaaaaa-0000-4000-8000-000000000198","meta_blob":"","wrapped_vk":"` + t121Wrap(1) + `"}`,
		"JSON でない": `{`,
	} {
		t121Want(t, e.do("editor", "POST", "/v1/vaults", body), 400, "bad_request", name)
	}
	// 作った本人には vault・membership・自分宛ての包み(送り主 = 自分)が届く
	s := t121Pull(e, "editor", 0, 2)
	if k := s.forVault(t121Vault); k["vault"] != 1 || k["membership"] != 1 || k["key_wrap"] != 1 {
		t.Fatalf("作成直後の同期 = %v", k)
	}
	for _, c := range s.Changes {
		if c.VaultID == t121Vault && c.KeyWrap != nil && (c.KeyWrap.WrappedBy == nil || *c.KeyWrap.WrappedBy != t17Editor) {
			t.Fatalf("wrapped_by = %v", c.KeyWrap.WrappedBy)
		}
		if c.VaultID == t121Personal && c.KeyWrap != nil && c.KeyWrap.WrappedBy != nil {
			t.Fatalf("個人の保管庫の包みに送り主が付いた: %v", *c.KeyWrap.WrappedBy)
		}
	}
}

// 選ばれていないメンバー(と管理者)は、共有の保管庫の包みも版も取得できない(FR-020 の受け入れ条件)。
func TestT121NonMembersGetNothing(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1), 200, "", "viewer を追加")
	item := t17ItemID(1)
	blob := []byte("SHARED-CIPHERTEXT")
	t121Want(t, e.put("editor", t121Vault, item, 0, blob), 200, "", "アイテムの作成")

	for _, actor := range []string{"other", "admin1"} { // admin1 は管理者(保管庫のメンバーではない)
		t121Want(t, e.do(actor, "GET", "/v1/vaults/"+t121Vault+"/items", ""), 403, "not_member", actor+" の一覧")
		t121Want(t, e.do(actor, "GET", t17Path(t121Vault, item)+"/versions", ""), 403, "not_member", actor+" の履歴")
		t121Want(t, e.put(actor, t121Vault, item, 1, []byte("x")), 403, "not_member", actor+" の書き込み")
		t121Want(t, e.del(actor, t121Vault, item, 1), 403, "not_member", actor+" の削除")
		t121Want(t, t121Add(e, actor, t121Vault, t17Other, "editor", 1), 403, "not_member", actor+" のメンバー追加")
		t121Want(t, e.do(actor, "DELETE", t121MemberPath(t121Vault, t17Viewer), ""), 403, "not_member", actor+" の除外")
		// 管理者でも他人の個人の保管庫は取れない
		t121Want(t, e.do(actor, "GET", "/v1/vaults/"+t121Personal+"/items", ""), 403, "not_member", actor+" の個人の保管庫")
		rec := e.do(actor, "GET", "/v1/sync?since=0&limit=1000", "")
		if rec.Code != 200 {
			t.Fatalf("%s の同期: %d", actor, rec.Code)
		}
		body := rec.Body.String()
		for _, banned := range []string{t121Vault, t121Personal, t121Wrap(1), t121Wrap(11), base64.StdEncoding.EncodeToString(blob),
			base64.StdEncoding.EncodeToString([]byte("ENC-META")), base64.StdEncoding.EncodeToString([]byte("wrap-personal"))} {
			if strings.Contains(body, banned) {
				t.Fatalf("%s の同期に %q が含まれる", actor, banned)
			}
		}
	}
	// 見るだけのメンバー: 読めるが書けない(403)。自分宛ての包みだけが届く
	t121Want(t, e.put("viewer", t121Vault, item, 1, []byte("x")), 403, "viewer_cannot_write", "viewer の書き込み")
	t121Want(t, e.del("viewer", t121Vault, item, 1), 403, "viewer_cannot_write", "viewer の削除")
	t121Want(t, e.put("viewer", t121Vault, t17ItemID(2), 0, []byte("x")), 403, "viewer_cannot_write", "viewer の新規作成")
	t121Want(t, t121Add(e, "viewer", t121Vault, t17Other, "viewer", 1), 403, "not_owner", "viewer のメンバー追加")
	t121Want(t, e.do("viewer", "DELETE", t121MemberPath(t121Vault, t17Editor), ""), 403, "not_owner", "viewer による持ち主の除外")
	vs := t121Pull(e, "viewer", 0, 2)
	wraps := 0
	for _, c := range vs.Changes {
		if c.VaultID != t121Vault || c.KeyWrap == nil {
			continue
		}
		wraps++
		if c.KeyWrap.MemberID != t17Viewer || c.KeyWrap.WrappedVK != t121Wrap(11) || c.KeyWrap.WrappedBy == nil || *c.KeyWrap.WrappedBy != t17Editor {
			t.Fatalf("viewer に届いた包み = %+v", c.KeyWrap)
		}
	}
	// since=0 からなので、作成時の変更と、追加のときに積み直した変更の両方が届く(同じ実体。端末は上書きするだけ)
	if k := vs.forVault(t121Vault); wraps != 1 || k["vault"] != 2 || k["membership"] != 3 || k["item"] != 1 {
		t.Fatalf("viewer の同期 = %v(包み %d)", k, wraps)
	}
	rec := e.do("viewer", "GET", "/v1/vaults/"+t121Vault+"/items", "")
	var page vaultItemsResponse
	t17Decode(t, rec, &page)
	if rec.Code != 200 || len(page.Items) != 1 || page.HasMore || page.Items[0].KeyGeneration != 1 || page.Items[0].Resealed {
		t.Fatalf("viewer の一覧: %d %s", rec.Code, rec.Body.String())
	}
}

func TestT121AddMemberRules(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	const nobody = "bbbbbbbb-0000-4000-8000-0000000000ff"
	t121Want(t, t121Add(e, "editor", t121Vault, nobody, "editor", 1), 404, "not_found", "居ないメンバー")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Pending, "editor", 1), 409, "member_not_active", "承認待ちのメンバー")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "owner", 1), 400, "bad_request", "未知の権限")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1, 1), 400, "bad_request", "世代の重複")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 2), 400, "bad_request", "先の世代")
	rec := t121Add(e, "editor", t121Vault, t17Viewer, "viewer") // 今の世代の包みが無い
	t121Want(t, rec, 409, "stale_key_generation", "包みなし")
	var stale staleKeyGenerationResponse
	t17Decode(t, rec, &stale)
	if stale.KeyGeneration != 1 {
		t.Fatalf("今の世代 = %d", stale.KeyGeneration)
	}
	t121Want(t, e.do("editor", "PUT", t121MemberPath(t121Vault, t17Viewer),
		`{"role":"viewer","key_wraps":[{"key_generation":1,"wrapped_vk":"AAAA"}]}`), 400, "bad_request", "包みの長さ")
	t121Want(t, t121Add(e, "editor", t121Personal, t17Viewer, "viewer", 1), 403, "personal_vault", "個人の保管庫への追加")
	// 持ち主の居ない保管庫(M1 の頃に手で作られた形)は誰もメンバーを足せない
	t121Want(t, t121Add(e, "editor", t17Vault, t17Other, "viewer", 1), 403, "not_owner", "持ち主の居ない保管庫")

	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1), 200, "", "追加")
	// 権限の変更: 包みは付けない。持ち主自身は変えられない
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "editor", 1), 400, "bad_request", "権限の変更に包み")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Editor, "viewer"), 400, "bad_request", "持ち主の権限")
	before := e.maxSeq()
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "editor"), 200, "", "権限の変更")
	t121Want(t, e.put("viewer", t121Vault, t17ItemID(1), 0, []byte("now-editor")), 200, "", "editor になった後の書き込み")
	s := t121Pull(e, "viewer", before, 2)
	if len(s.Changes) != 2 || s.Changes[0].Membership == nil || s.Changes[0].Membership.Role != "editor" || s.Changes[0].Membership.Removed {
		t.Fatalf("権限の変更の同期 = %+v", s.Changes)
	}
}

// 版 1(M1)の端末には共有の保管庫を見せない(ADR-020 D-8)。個人の保管庫は今までどおり届く。
func TestT121Proto1SeesOnlyPersonalVaults(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	t121Want(t, e.put("editor", t121Vault, t17ItemID(1), 0, []byte("shared")), 200, "", "共有のアイテム")
	t121Want(t, e.put("editor", t121Personal, t17ItemID(2), 0, []byte("mine")), 200, "", "個人のアイテム")
	old := t121Pull(e, "editor", 0, 1)
	for _, c := range old.Changes {
		if c.VaultID != t121Personal {
			t.Fatalf("版 1 に共有の保管庫の変更が出た: %+v", c)
		}
	}
	if k := old.forVault(t121Personal); k["vault"] != 1 || k["membership"] != 1 || k["key_wrap"] != 1 || k["item"] != 1 {
		t.Fatalf("版 1 の個人の保管庫 = %v", k)
	}
	cur := t121Pull(e, "editor", 0, 2)
	if k := cur.forVault(t121Vault); k["vault"] != 1 || k["item"] != 1 {
		t.Fatalf("版 2 の共有の保管庫 = %v", k)
	}
	if cur.Cursor != old.Cursor { // カーソルはどちらも先頭まで進む(版を上げたら since=0 から取り直す)
		t.Logf("cursor: 版 1 = %d、版 2 = %d", old.Cursor, cur.Cursor)
	}
}

func TestT121RemoveMember(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "editor", 1), 200, "", "viewer を追加")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Other, "viewer", 1), 200, "", "other を追加")
	item := t17ItemID(1)
	t121Want(t, e.put("viewer", t121Vault, item, 0, []byte("v1")), 200, "", "アイテム")

	t121Want(t, e.do("editor", "DELETE", t121MemberPath(t121Vault, t17Editor), ""), 409, "owner_cannot_leave", "持ち主の退出")
	t121Want(t, e.do("editor", "DELETE", t121MemberPath(t121Vault, t17Pending), ""), 404, "not_found", "メンバーでない人の除外")
	t121Want(t, e.do("other", "DELETE", t121MemberPath(t121Vault, t17Viewer), ""), 403, "not_owner", "持ち主でない人による除外")
	t121Want(t, e.do("editor", "DELETE", t121MemberPath(t121Personal, t17Editor), ""), 403, "personal_vault", "個人の保管庫からの退出")

	cursor := t121Pull(e, "viewer", 0, 2).Cursor
	rec := e.do("editor", "DELETE", t121MemberPath(t121Vault, t17Viewer), "")
	t121Want(t, rec, 200, "", "除外")
	var v syncVaultJSON
	t17Decode(t, rec, &v)
	if !v.RotationPending || v.KeyGeneration != 1 {
		t.Fatalf("除外後の保管庫 = %+v", v)
	}
	// 外された本人: 「外れた」の 1 件だけが届き、以後は版も包みも取れない
	s := t121Pull(e, "viewer", cursor, 2)
	if len(s.Changes) != 1 || s.Changes[0].Membership == nil || !s.Changes[0].Membership.Removed || s.Changes[0].Membership.MemberID != t17Viewer {
		t.Fatalf("外された本人の同期 = %+v", s.Changes)
	}
	full := t121Pull(e, "viewer", 0, 2)
	for _, c := range full.Changes {
		if c.VaultID == t121Vault && (c.Membership == nil || !c.Membership.Removed) {
			t.Fatalf("外された後に共有の保管庫の変更が届いた: %+v", c)
		}
	}
	t121Want(t, e.do("viewer", "GET", "/v1/vaults/"+t121Vault+"/items", ""), 403, "not_member", "外された後の一覧")
	t121Want(t, e.do("viewer", "GET", t17Path(t121Vault, item)+"/versions", ""), 403, "not_member", "外された後の履歴")
	t121Want(t, e.put("viewer", t121Vault, item, 1, []byte("v2")), 403, "not_member", "外された後の書き込み")
	var wraps int
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		ws, err := q.ListKeyWraps(context.Background(), t17Viewer, t121Vault)
		wraps = len(ws)
		return err
	}); err != nil || wraps != 0 {
		t.Fatalf("外された人宛ての包みが残っている: %d %v", wraps, err)
	}
	// 残りのメンバー: 外れたことと、作り直し待ちの保管庫が届く
	rest := t121Pull(e, "other", cursor, 2)
	var sawRemoved, sawPending bool
	for _, c := range rest.Changes {
		if c.Membership != nil && c.Membership.MemberID == t17Viewer && c.Membership.Removed {
			sawRemoved = true
		}
		if c.Vault != nil && c.Vault.RotationPending {
			sawPending = true
		}
	}
	if !sawRemoved || !sawPending {
		t.Fatalf("残りのメンバーの同期 = %+v", rest.Changes)
	}
	// 本人の退出
	t121Want(t, e.do("other", "DELETE", t121MemberPath(t121Vault, t17Other), ""), 200, "", "本人の退出")
	t121Want(t, e.do("other", "GET", "/v1/vaults/"+t121Vault+"/items", ""), 403, "not_member", "退出後の一覧")
	// 入れ直すと、外れた記録は消え、保管庫・全員の membership・包みが新しい seq で届く
	cursor = t121Pull(e, "viewer", 0, 2).Cursor
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1), 200, "", "入れ直し")
	again := t121Pull(e, "viewer", cursor, 2)
	if k := again.forVault(t121Vault); k["vault"] < 1 || k["membership"] < 2 || k["key_wrap"] != 1 {
		t.Fatalf("入れ直し後の同期 = %v", k)
	}
	for _, c := range again.Changes {
		if c.Membership != nil && c.Membership.Removed && c.Membership.MemberID == t17Viewer {
			t.Fatalf("入れ直し後に本人の「外れた」が届いた: %+v", c)
		}
	}
	rec = e.do("viewer", "GET", "/v1/vaults/"+t121Vault+"/items", "")
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), item) {
		t.Fatalf("入れ直し後の一覧: %d %s", rec.Code, rec.Body.String())
	}
}

func TestT121ItemKeyGeneration(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	item := t17Path(t121Vault, t17ItemID(1))
	body := func(base, gen int64, resealed bool) string {
		return fmt.Sprintf(`{"base_version":%d,"blob":"QUJD","key_generation":%d,"resealed":%v}`, base, gen, resealed)
	}
	rec := e.do("editor", "PUT", item, body(0, 2, false))
	t121Want(t, rec, 409, "stale_key_generation", "先の世代")
	var stale staleKeyGenerationResponse
	t17Decode(t, rec, &stale)
	if stale.KeyGeneration != 1 {
		t.Fatalf("今の世代 = %d", stale.KeyGeneration)
	}
	t121Want(t, e.do("editor", "PUT", item, body(0, 0, false)), 400, "bad_request", "世代 0")
	t121Want(t, e.do("editor", "PUT", item, body(0, 1, false)), 200, "", "世代 1")
	// 版の食い違いと世代の食い違いが重なったら、版(409 conflict)を先に返す
	t121Want(t, e.do("editor", "PUT", item, body(0, 2, false)), 409, "version_conflict", "版と世代の両方")
	head := func() itemJSON {
		t.Helper()
		rec := e.do("editor", "GET", "/v1/vaults/"+t121Vault+"/items", "")
		var page vaultItemsResponse
		t17Decode(t, rec, &page)
		if rec.Code != 200 || len(page.Items) != 1 {
			t.Fatalf("一覧: %d %s", rec.Code, rec.Body.String())
		}
		return page.Items[0]
	}
	// 封じ直しの印は、古い世代の最新版を今の世代で封じ直すときだけ(同じ世代では 400。何も保存しない)
	t121Want(t, e.do("editor", "PUT", item, body(1, 1, true)), 400, "bad_request", "同じ世代での封じ直しの印")
	t121Want(t, e.do("editor", "PUT", t17Path(t121Vault, t17ItemID(9)), body(0, 1, true)), 400, "bad_request", "新規作成に封じ直しの印")
	if v := head(); v.Version != 1 || v.Resealed {
		t.Fatalf("拒否された封じ直しが保存された: %+v", v)
	}
	t121Want(t, e.do("editor", "PUT", item, body(1, 1, false)), 200, "", "版 2")
	// key_generation を省くと 1(M1 の端末の形)
	t121Want(t, e.do("editor", "PUT", item, `{"base_version":2,"blob":"QUJD"}`), 200, "", "省略")
	if v := head(); v.Version != 3 || v.KeyGeneration != 1 || v.Resealed {
		t.Fatalf("省略 = %+v", v)
	}
	// 取り直しのページ送り
	for i := 2; i <= 4; i++ {
		t121Want(t, e.put("editor", t121Vault, t17ItemID(i), 0, []byte{byte(i)}), 200, "", "追加のアイテム")
	}
	t121Want(t, e.del("editor", t121Vault, t17ItemID(4), 1), 200, "", "削除")
	var got []string
	after := ""
	for range 5 {
		rec := e.do("editor", "GET", "/v1/vaults/"+t121Vault+"/items?limit=3"+after, "")
		var page vaultItemsResponse
		t17Decode(t, rec, &page)
		if rec.Code != 200 {
			t.Fatalf("一覧: %d %s", rec.Code, rec.Body.String())
		}
		for _, it := range page.Items {
			got = append(got, fmt.Sprintf("%s@%d:%v", it.ItemID[len(it.ItemID)-1:], it.Version, it.Deleted))
		}
		if !page.HasMore {
			break
		}
		after = "&after=" + page.Items[len(page.Items)-1].ItemID
	}
	if strings.Join(got, " ") != "1@3:false 2@1:false 3@1:false 4@2:true" {
		t.Fatalf("最新版の一覧 = %v", got)
	}
	for _, q := range []string{"?limit=0", "?limit=1001", "?after=X", "?limit=1&limit=2"} {
		t121Want(t, e.do("editor", "GET", "/v1/vaults/"+t121Vault+"/items"+q, ""), 400, "bad_request", q)
	}
}

func t121Roster(version int64, sigTag byte, members ...string) string {
	ms := []string{}
	for _, id := range members {
		ms = append(ms, fmt.Sprintf(`{"member_id":%q,"personal_pk":%q,"display_name":"家族","status":"active"}`,
			id, base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{3}, 32))))
	}
	return fmt.Sprintf(`{"version":%d,"members":[%s],"sig":%q}`, version, strings.Join(ms, ","),
		base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{sigTag}, 64)))
}

// t121RosterOf は、メンバー表と合う名簿(personal_pk と状態を st から読む。member_id の昇順)を作る。
// "<id>:disabled" / "<id>:active" は状態を上書きする(同じ要求で状態が変わる人。家族の削除・承認)。
func t121RosterOf(t *testing.T, st *store.Store, version int64, sigTag byte, members ...string) string {
	t.Helper()
	sort.Strings(members)
	ms := []string{}
	for _, spec := range members {
		id, status, _ := strings.Cut(spec, ":")
		m, err := st.R.GetMember(context.Background(), id)
		if err != nil {
			t.Fatalf("名簿のメンバー %s: %v", id, err)
		}
		if status == "" {
			status = m.Status
		}
		ms = append(ms, fmt.Sprintf(`{"member_id":%q,"personal_pk":%q,"display_name":"家族","status":%q}`,
			id, base64.StdEncoding.EncodeToString(m.PersonalPK), status))
	}
	return fmt.Sprintf(`{"version":%d,"members":[%s],"sig":%q}`, version, strings.Join(ms, ","),
		base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{sigTag}, 64)))
}

func TestT121Roster(t *testing.T) {
	e := t121New(t)
	t121Want(t, e.do("editor", "GET", "/v1/members", ""), 404, "not_found", "名簿なし")
	if v := t121Pull(e, "editor", 0, 2).RosterVersion; v != 0 {
		t.Fatalf("roster_version = %d", v)
	}
	r1 := t121RosterOf(t, e.st, 1, 1, t17Editor, t17Viewer, t18Admin)
	t121Want(t, e.do("editor", "PUT", "/v1/admin/roster", r1), 403, "not_admin", "管理者でない")
	for name, body := range map[string]string{
		"版 0":      t121Roster(0, 1, t17Editor),
		"空":        t121Roster(1, 1),
		"並びが逆":     t121Roster(1, 1, t17Viewer, t17Editor),
		"重複":       t121Roster(1, 1, t17Editor, t17Editor),
		"ID が不正":   t121Roster(1, 1, "X"),
		"署名の長さ":    `{"version":1,"members":[],"sig":"AAAA"}`,
		"未知の状態":    strings.Replace(t121Roster(1, 1, t17Editor), `"active"`, `"pending"`, 1),
		"表示名が空":    strings.Replace(t121Roster(1, 1, t17Editor), `"家族"`, `""`, 1),
		"公開鍵の長さ":   strings.Replace(t121Roster(1, 1, t17Editor), `"personal_pk":"`, `"personal_pk":"AAAA`, 1),
		"JSON でない": `{`,
	} {
		t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", body), 400, "bad_request", name)
	}
	t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", r1), 200, "", "版 1")
	rec := e.do("admin1", "PUT", "/v1/admin/roster", t121Roster(1, 2, t17Editor))
	t121Want(t, rec, 409, "roster_version_conflict", "同じ版")
	var rc rosterConflictResponse
	t17Decode(t, rec, &rc)
	if rc.Version != 1 {
		t.Fatalf("今の版 = %d", rc.Version)
	}
	t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", t121RosterOf(t, e.st, 3, 3, t17Editor, t17Viewer, t18Admin)), 200, "", "版 3")
	t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", t121Roster(2, 2, t17Editor)), 409, "roster_version_conflict", "古い版")
	rec = e.do("other", "GET", "/v1/members", "") // 誰でも読める(検証は端末)
	var got rosterJSON
	t17Decode(t, rec, &got)
	if rec.Code != 200 || got.Version != 3 || len(got.Members) != 3 || got.Members[0].MemberID != t17Editor || got.PostedAt != t17Now ||
		got.Sig != base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{3}, 64)) || got.Members[1].DisplayName != "家族" {
		t.Fatalf("名簿 = %d %s", rec.Code, rec.Body.String())
	}
	if v := t121Pull(e, "other", 0, 2).RosterVersion; v != 3 {
		t.Fatalf("roster_version = %d", v)
	}
}

// 承認と名簿の置き換えは 1 取引。名簿が受け入れられなければ承認もしない。
func TestT121ApproveWithRoster(t *testing.T) {
	e := t121New(t)
	sig := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{9}, 64))
	path := "/v1/admin/members/" + t17Pending + "/approve"
	t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", t121RosterOf(t, e.st, 5, 1, t17Editor)), 200, "", "版 5")
	rec := e.do("admin1", "POST", path, fmt.Sprintf(`{"approval_sig":%q,"roster":%s}`, sig, t121Roster(5, 2, t17Editor, t17Pending)))
	t121Want(t, rec, 409, "roster_version_conflict", "古い名簿つきの承認")
	if m, _ := e.st.R.GetMember(context.Background(), t17Pending); m.Status != "pending" {
		t.Fatalf("名簿が拒否されたのに承認された: %s", m.Status)
	}
	t121Want(t, e.do("admin1", "POST", path, fmt.Sprintf(`{"approval_sig":%q,"roster":{"version":6}}`, sig)), 400, "bad_request", "形の不正な名簿")
	t121Want(t, e.do("admin1", "POST", path, fmt.Sprintf(`{"approval_sig":%q,"roster":%s}`, sig, t121RosterOf(t, e.st, 6, 2, t17Editor, t17Pending+":active"))), 200, "", "名簿つきの承認")
	if m, _ := e.st.R.GetMember(context.Background(), t17Pending); m.Status != "active" {
		t.Fatalf("承認されていない: %s", m.Status)
	}
	if v, _ := e.st.R.RosterVersion(context.Background()); v != 6 {
		t.Fatalf("名簿の版 = %d", v)
	}
	// 名簿なしの承認(M1 の端末の形)は今までどおり通る(冪等)
	t121Want(t, e.do("admin1", "POST", path, fmt.Sprintf(`{"approval_sig":%q}`, sig)), 200, "", "承認済みの再送")
}

// ---- T124: 鍵の作り直しと家族の削除 ----

func t124Rotate(e *t17Env, actor, vault string, from int64, remove []string, to ...string) *httptest.ResponseRecorder {
	rm, wraps := []string{}, []string{}
	for _, id := range remove {
		rm = append(rm, fmt.Sprintf("%q", id))
	}
	for _, id := range to {
		wraps = append(wraps, fmt.Sprintf(`{"member_id":%q,"wrapped_vk":%q}`, id, t121Wrap(byte(40+from))))
	}
	return e.do(actor, "POST", "/v1/vaults/"+vault+"/rotate", fmt.Sprintf(`{"from_generation":%d,"meta_blob":%q,"remove_members":[%s],"key_wraps":[%s]}`,
		from, t121Meta(byte(100+from)), strings.Join(rm, ","), strings.Join(wraps, ",")))
}

// 除外後のメンバーは新しい世代の鍵を取得できない(FR-022 の受け入れ条件)。
func TestT124RotateRemovesMemberAndAdvancesGeneration(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "editor", 1), 200, "", "viewer を追加")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Other, "viewer", 1), 200, "", "other を追加")
	item := t17Path(t121Vault, t17ItemID(1))
	t121Want(t, e.do("viewer", "PUT", item, `{"base_version":0,"blob":"QUJD","key_generation":1}`), 200, "", "世代 1 のアイテム")

	t121Want(t, t124Rotate(e, "viewer", t121Vault, 1, nil, t17Editor, t17Viewer, t17Other), 403, "not_owner", "持ち主でない人の作り直し")
	t121Want(t, t124Rotate(e, "admin1", t121Vault, 1, nil, t17Editor), 403, "not_member", "管理者の作り直し")
	t121Want(t, t124Rotate(e, "editor", t121Personal, 1, nil, t17Editor), 403, "personal_vault", "個人の保管庫の作り直し")
	rec := t124Rotate(e, "editor", t121Vault, 2, nil, t17Editor, t17Viewer, t17Other)
	t121Want(t, rec, 409, "stale_key_generation", "世代の食い違い")
	t121Want(t, t124Rotate(e, "editor", t121Vault, 1, []string{t17Editor}, t17Viewer, t17Other), 409, "owner_cannot_leave", "持ち主の除外")
	t121Want(t, t124Rotate(e, "editor", t121Vault, 1, []string{t17Pending}, t17Editor, t17Viewer, t17Other), 404, "not_found", "メンバーでない人の除外")
	for name, to := range map[string][]string{
		"包み漏れ":      {t17Editor, t17Other},
		"外す人への包み":   {t17Editor, t17Other, t17Viewer},
		"宛先の重複":     {t17Editor, t17Editor},
		"メンバーでない宛先": {t17Editor, t17Pending},
	} {
		remove := []string{t17Viewer}
		if name == "包み漏れ" {
			remove = nil
		}
		t121Want(t, t124Rotate(e, "editor", t121Vault, 1, remove, to...), 409, "key_wraps_mismatch", name)
	}
	// 包みが 1 つも無い要求は、契約の minItems 1 に合わない(状態の食い違い 409 ではなく、形の不正 400)
	t121Want(t, t124Rotate(e, "editor", t121Vault, 1, []string{t17Viewer}), 400, "bad_request", "包みなし")
	t121Want(t, e.do("editor", "POST", "/v1/vaults/"+t121Vault+"/rotate", `{"remove_members":[],"key_wraps":[]}`), 400, "bad_request", "前の世代なし")
	// 拒否された要求は何も変えていない(1 取引)
	if n := len(t121Pull(e, "viewer", 0, 2).forVault(t121Vault)); n == 0 {
		t.Fatal("拒否された作り直しで viewer が外れた")
	}

	cursor := t121Pull(e, "viewer", 0, 2).Cursor
	rec = t124Rotate(e, "editor", t121Vault, 1, []string{t17Viewer}, t17Editor, t17Other)
	t121Want(t, rec, 200, "", "作り直し")
	var v syncVaultJSON
	t17Decode(t, rec, &v)
	if v.KeyGeneration != 2 || v.RotationPending {
		t.Fatalf("作り直し後の保管庫 = %+v", v)
	}
	// 外された人: 「外れた」の 1 件だけ。新しい世代の包みは、同期にも DB のその人宛ての行にも無い
	s := t121Pull(e, "viewer", cursor, 2)
	if len(s.Changes) != 1 || s.Changes[0].Membership == nil || !s.Changes[0].Membership.Removed {
		t.Fatalf("外された人の同期 = %+v", s.Changes)
	}
	recAll := e.do("viewer", "GET", "/v1/sync?since=0&limit=1000", "")
	if strings.Contains(recAll.Body.String(), t121Wrap(41)) || strings.Contains(recAll.Body.String(), t121Wrap(11)) {
		t.Fatal("外された人の同期に包みが含まれる")
	}
	ws, err := e.st.R.ListKeyWraps(context.Background(), t17Viewer, t121Vault)
	if err != nil || len(ws) != 0 {
		t.Fatalf("外された人宛ての包み = %d %v", len(ws), err)
	}
	t121Want(t, e.do("viewer", "GET", "/v1/vaults/"+t121Vault+"/items", ""), 403, "not_member", "外された後の一覧")
	t121Want(t, e.do("viewer", "PUT", item, `{"base_version":1,"blob":"QUJD","key_generation":2}`), 403, "not_member", "外された後の書き込み")
	// 残った人: 新しい世代の包み(送り主 = 持ち主)と、世代 2 の membership・保管庫が届く。古い世代の包みも残る
	rest := t121Pull(e, "other", cursor, 2)
	var gotWrap, gotVault, gotMs bool
	for _, c := range rest.Changes {
		if c.KeyWrap != nil && c.KeyWrap.KeyGeneration == 2 && c.KeyWrap.MemberID == t17Other && c.KeyWrap.WrappedVK == t121Wrap(41) &&
			c.KeyWrap.WrappedBy != nil && *c.KeyWrap.WrappedBy == t17Editor {
			gotWrap = true
		}
		if c.Vault != nil && c.Vault.KeyGeneration == 2 && !c.Vault.RotationPending {
			gotVault = true
		}
		if c.Membership != nil && c.Membership.MemberID == t17Other && c.Membership.KeyGeneration == 2 {
			gotMs = true
		}
	}
	if !gotWrap || !gotVault || !gotMs {
		t.Fatalf("残った人の同期(包み %v 保管庫 %v membership %v)= %+v", gotWrap, gotVault, gotMs, rest.Changes)
	}
	if ws, _ := e.st.R.ListKeyWraps(context.Background(), t17Other, t121Vault); len(ws) != 2 {
		t.Fatalf("残った人の包み = %d(世代 1 と 2 のはず)", len(ws))
	}
	// 古い世代での書き込みは 409(今の世代を返す)。新しい世代での封じ直しは通る
	rec = e.do("editor", "PUT", item, `{"base_version":1,"blob":"QUJD","key_generation":1}`)
	t121Want(t, rec, 409, "stale_key_generation", "古い世代での書き込み")
	var stale staleKeyGenerationResponse
	t17Decode(t, rec, &stale)
	if stale.KeyGeneration != 2 {
		t.Fatalf("今の世代 = %d", stale.KeyGeneration)
	}
	t121Want(t, e.do("editor", "PUT", item, `{"base_version":1,"blob":"QUJD"}`), 409, "stale_key_generation", "世代の省略(M1 の形)")
	// 封じ直しの版には、サーバーが元の更新者・更新日時(前の版の値)を入れる。封じ直しでない版にはキーが無い
	v1, err := e.st.R.GetItemVersion(context.Background(), t121Vault, t17ItemID(1), 1)
	if err != nil {
		t.Fatal(err)
	}
	rec = e.do("editor", "PUT", item, `{"base_version":1,"blob":"REVG","key_generation":2,"resealed":true}`)
	t121Want(t, rec, 200, "", "封じ直し")
	hist := e.do("editor", "GET", item+"/versions", "")
	if n := strings.Count(hist.Body.String(), `"original_author_member"`); hist.Code != 200 || n != 1 {
		t.Fatalf("履歴の original_author_member = %d 個(封じ直しの版の 1 個だけのはず): %s", n, hist.Body.String())
	}
	want := fmt.Sprintf(`"resealed":true,"original_author_member":%q,"original_created_at":%d`, v1.AuthorMember, v1.CreatedAt)
	if !strings.Contains(hist.Body.String(), want) {
		t.Fatalf("封じ直しの版の元の値が版 1 の値(%s)でない: %s", want, hist.Body.String())
	}
	// 削除は世代を問わない(版には今の世代が入る)
	t121Want(t, e.del("editor", t121Vault, t17ItemID(1), 2), 200, "", "削除")
	recItems := e.do("editor", "GET", "/v1/vaults/"+t121Vault+"/items", "")
	var page vaultItemsResponse
	t17Decode(t, recItems, &page)
	if len(page.Items) != 1 || !page.Items[0].Deleted || page.Items[0].KeyGeneration != 2 {
		t.Fatalf("削除後 = %s", recItems.Body.String())
	}
	// 同じ世代からの 2 回目は 409(2 台が同時に作り直した場合)
	t121Want(t, t124Rotate(e, "editor", t121Vault, 1, nil, t17Editor, t17Other), 409, "stale_key_generation", "二重の作り直し")
	// 途中から入る人には全世代の包みを渡せる
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1), 409, "stale_key_generation", "今の世代の包みなしの追加")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1, 2), 200, "", "全世代の包みつきの追加")
}

func TestT124DisableMember(t *testing.T) {
	e := t121New(t)
	ctx := context.Background()
	// viewer が持ち主の保管庫(editor と other が参加)と、editor が持ち主の保管庫(viewer が参加)
	const owned = "aaaaaaaa-0000-4000-8000-000000000124"
	t121Want(t, t121Create(e, "viewer", owned), 201, "", "viewer の保管庫")
	t121Want(t, t121Add(e, "viewer", owned, t17Editor, "viewer", 1), 200, "", "editor を追加")
	t121Want(t, t121Add(e, "viewer", owned, t17Other, "editor", 1), 200, "", "other を追加")
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "editor の保管庫")
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "editor", 1), 200, "", "viewer を追加")
	vPersonal := "aaaaaaaa-0000-4000-8000-000000000125"
	ownerV := t17Viewer
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		if _, err := q.InsertVault(ctx, store.Vault{ID: vPersonal, Kind: "personal", MetaBlob: []byte{7}, CreatedAt: 1, OwnerMember: &ownerV}); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: vPersonal, MemberID: t17Viewer, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		_, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: vPersonal, MemberID: t17Viewer, KeyGeneration: 1, WrappedVK: []byte("wrap-vp")})
		return err
	}); err != nil {
		t.Fatal(err)
	}
	path := func(m string) string { return "/v1/admin/members/" + m + "/disable" }
	body := func(version int64) string {
		return `{"roster":` + t121RosterOf(t, e.st, version, byte(version), t17Editor, t17Other, t18Admin, t17Viewer+":disabled") + `}`
	}
	t121Want(t, e.do("editor", "POST", path(t17Viewer), body(1)), 403, "not_admin", "管理者でない")
	t121Want(t, e.do("admin1", "POST", path(t17Viewer), `{}`), 400, "bad_request", "名簿なし")
	t121Want(t, e.do("admin1", "POST", path("bbbbbbbb-0000-4000-8000-0000000000ff"), body(1)), 404, "not_found", "居ないメンバー")
	t121Want(t, e.do("admin1", "POST", path(t18Admin), body(1)), 409, "cannot_disable_admin", "管理者の削除")
	t121Want(t, e.do("admin1", "PUT", "/v1/admin/roster", t121RosterOf(t, e.st, 4, 4, t17Editor, t17Viewer)), 200, "", "名簿の版 4")
	t121Want(t, e.do("admin1", "POST", path(t17Viewer), body(4)), 409, "roster_version_conflict", "古い名簿")
	if m, _ := e.st.R.GetMember(ctx, t17Viewer); m.Status != "active" {
		t.Fatalf("名簿が拒否されたのに削除された: %s", m.Status)
	}
	t121Want(t, e.do("admin1", "GET", "/v1/admin/ownerless-vaults", ""), 200, "", "持ち主なしの一覧(前)")

	cursor := t121Pull(e, "editor", 0, 2).Cursor
	rec := e.do("admin1", "POST", path(t17Viewer), body(5))
	t121Want(t, rec, 200, "", "削除")
	if !strings.Contains(rec.Body.String(), `"status":"disabled"`) {
		t.Fatalf("応答 = %s", rec.Body.String())
	}
	// その人の全端末の要求は 403
	t121Want(t, e.do("viewer", "GET", "/v1/sync?since=0", ""), 403, "member_disabled", "削除後の同期")
	t121Want(t, e.do("viewer", "GET", "/v1/vaults/"+t121Vault+"/items", ""), 403, "member_disabled", "削除後の一覧")
	// 共有の保管庫の membership と包みは消え、作り直し待ち。持ち主だった保管庫は持ち主なし。個人の保管庫は残る
	for _, vid := range []string{owned, t121Vault, t17Vault} { // t17Vault は元からある共有の保管庫(viewer が参加)
		if _, err := e.st.R.GetMembership(ctx, vid, t17Viewer); err == nil {
			t.Fatalf("%s に membership が残っている", vid)
		}
		if ws, err := e.st.R.ListKeyWraps(ctx, t17Viewer, vid); err != nil || len(ws) != 0 {
			t.Fatalf("%s に包みが残っている: %d %v", vid, len(ws), err)
		}
		if v, _ := e.st.R.GetVault(ctx, vid); !v.RotationPending {
			t.Fatalf("%s が作り直し待ちになっていない", vid)
		}
	}
	if v, _ := e.st.R.GetVault(ctx, owned); v.OwnerMember != nil {
		t.Fatalf("持ち主が残っている: %v", *v.OwnerMember)
	}
	if _, err := e.st.R.GetMembership(ctx, vPersonal, t17Viewer); err != nil {
		t.Fatalf("個人の保管庫が消えた: %v", err)
	}
	if v, _ := e.st.R.RosterVersion(ctx); v != 5 {
		t.Fatalf("名簿の版 = %d", v)
	}
	evs, _ := e.st.R.ListOpsEvents(ctx, 0, 10)
	if len(evs) == 0 || evs[0].Kind != "member_disabled" || evs[0].Detail != "member_id="+t17Viewer {
		t.Fatalf("ops_event = %+v", evs)
	}
	// 残りのメンバーには、外れたことと作り直し待ちが届く
	s := t121Pull(e, "editor", cursor, 2)
	removed, pending := 0, 0
	for _, c := range s.Changes {
		if c.Membership != nil && c.Membership.Removed && c.Membership.MemberID == t17Viewer {
			removed++
		}
		if c.Vault != nil && c.Vault.RotationPending {
			pending++
		}
	}
	if removed != 3 || pending != 3 || s.RosterVersion != 5 {
		t.Fatalf("残りのメンバーの同期: 外れた %d 作り直し待ち %d 名簿 %d", removed, pending, s.RosterVersion)
	}
	// 2 回目は何もせず成功(名簿も変えない)
	t121Want(t, e.do("admin1", "POST", path(t17Viewer), body(9)), 200, "", "削除済みの再送")
	if v, _ := e.st.R.RosterVersion(ctx); v != 5 {
		t.Fatalf("再送で名簿が変わった: %d", v)
	}
	// 削除した人を保管庫に足せない
	t121Want(t, t121Add(e, "editor", t121Vault, t17Viewer, "viewer", 1), 409, "member_not_active", "削除した人の追加")

	// 持ち主の指名: 管理者だけ。持ち主の居ない保管庫の、active なメンバーに限る
	rec = e.do("admin1", "GET", "/v1/admin/ownerless-vaults", "")
	var ol struct {
		Vaults []ownerlessVaultJSON `json:"vaults"`
	}
	t17Decode(t, rec, &ol)
	var found *ownerlessVaultJSON
	for i := range ol.Vaults {
		if ol.Vaults[i].VaultID == owned {
			found = &ol.Vaults[i]
		}
		if ol.Vaults[i].VaultID == t121Vault || ol.Vaults[i].VaultID == t121Personal || ol.Vaults[i].VaultID == vPersonal {
			t.Fatalf("持ち主の居る・個人の保管庫が一覧に出た: %s", rec.Body.String())
		}
	}
	if found == nil || len(found.MemberIDs) != 2 || strings.Contains(rec.Body.String(), "meta_blob") || strings.Contains(rec.Body.String(), "wrapped_vk") {
		t.Fatalf("持ち主なしの一覧 = %s", rec.Body.String())
	}
	t121Want(t, e.do("editor", "GET", "/v1/admin/ownerless-vaults", ""), 403, "not_admin", "管理者でない人の一覧")
	owner := func(vault, member string) *httptest.ResponseRecorder {
		return e.do("admin1", "PUT", "/v1/admin/vaults/"+vault+"/owner", fmt.Sprintf(`{"member_id":%q}`, member))
	}
	t121Want(t, e.do("other", "PUT", "/v1/admin/vaults/"+owned+"/owner", fmt.Sprintf(`{"member_id":%q}`, t17Other)), 403, "not_admin", "管理者でない人の指名")
	t121Want(t, owner(t121Vault, t17Editor), 409, "owner_exists", "持ち主の居る保管庫")
	t121Want(t, owner(t121Personal, t17Editor), 404, "not_found", "個人の保管庫")
	t121Want(t, owner("aaaaaaaa-0000-4000-8000-0000000001ff", t17Editor), 404, "not_found", "無い保管庫")
	t121Want(t, owner(owned, t18Admin), 404, "not_found", "メンバーでない人の指名")
	rec = owner(owned, t17Editor) // 見るだけだった人を指名すると editor になる
	t121Want(t, rec, 200, "", "指名")
	var v syncVaultJSON
	t17Decode(t, rec, &v)
	if v.OwnerMember == nil || *v.OwnerMember != t17Editor || !v.RotationPending {
		t.Fatalf("指名後の保管庫 = %+v", v)
	}
	// 指名された人が鍵を作り直せる。管理者は指名しても中身を取れない
	t121Want(t, t124Rotate(e, "editor", owned, 1, nil, t17Editor, t17Other), 200, "", "指名された人の作り直し")
	t121Want(t, e.do("admin1", "GET", "/v1/vaults/"+owned+"/items", ""), 403, "not_member", "管理者の一覧")
	t121Want(t, e.put("editor", owned, t17ItemID(9), 0, []byte("x")), 409, "stale_key_generation", "世代 1 での書き込み")
}

// protocol/vectors/key_rotation.json の server_write を、実際の API でたどる(Kotlin 側と同じ期待値)。
func TestT124KeyRotationVectors(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/vectors/key_rotation.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Mode  string `json:"mode"`
			Input struct {
				HeadVersion     int64 `json:"head_version"`
				HeadDeleted     bool  `json:"head_deleted"`
				HeadKeyGen      int64 `json:"head_key_generation"`
				BaseVersion     int64 `json:"base_version"`
				VaultGeneration int64 `json:"vault_generation"`
				KeyGeneration   int64 `json:"key_generation"`
				Resealed        bool  `json:"resealed"`
				Delete          bool  `json:"delete"`
			} `json:"input"`
			Expected struct {
				Status              int    `json:"status"`
				Code                string `json:"code"`
				KeyGeneration       int64  `json:"key_generation"`
				Version             int64  `json:"version"`
				StoredKeyGeneration int64  `json:"stored_key_generation"`
				StoredResealed      bool   `json:"stored_resealed"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	ran := 0
	for n, v := range f.Vectors {
		if v.Mode != "server_write" {
			continue
		}
		ran++
		t.Run(v.ID, func(t *testing.T) {
			e := t121New(t)
			vault := fmt.Sprintf("aaaaaaaa-0000-4000-8000-0000000002%02d", n)
			t121Want(t, t121Create(e, "editor", vault), 201, "", "作成")
			in, want := v.Input, v.Expected
			item := t17Path(vault, t17ItemID(1))
			// 保管庫を最新版の世代まで進めてから head_version まで版を作り、そのあと vault_generation まで進める
			headGen := max(in.HeadKeyGen, 1)
			for g := int64(1); g < headGen; g++ {
				t121Want(t, t124Rotate(e, "editor", vault, g, nil, t17Editor), 200, "", "準備の作り直し(版の前)")
			}
			for ver := int64(1); ver <= in.HeadVersion; ver++ {
				if ver == in.HeadVersion && in.HeadDeleted {
					t121Want(t, e.del("editor", vault, t17ItemID(1), ver-1), 200, "", "準備の削除")
					continue
				}
				t121Want(t, e.do("editor", "PUT", item, fmt.Sprintf(`{"base_version":%d,"blob":"QUJD","key_generation":%d}`, ver-1, headGen)), 200, "", "準備の書き込み")
			}
			for g := headGen; g < in.VaultGeneration; g++ {
				t121Want(t, t124Rotate(e, "editor", vault, g, nil, t17Editor), 200, "", "準備の作り直し")
			}
			var rec *httptest.ResponseRecorder
			if in.Delete {
				rec = e.del("editor", vault, t17ItemID(1), in.BaseVersion)
			} else {
				rec = e.do("editor", "PUT", item, fmt.Sprintf(`{"base_version":%d,"blob":"REVG","key_generation":%d,"resealed":%v}`,
					in.BaseVersion, in.KeyGeneration, in.Resealed))
			}
			t121Want(t, rec, want.Status, want.Code, "判定")
			switch {
			case want.Code == "stale_key_generation":
				var stale staleKeyGenerationResponse
				t17Decode(t, rec, &stale)
				if stale.KeyGeneration != want.KeyGeneration {
					t.Fatalf("今の世代 = %d(期待 %d)", stale.KeyGeneration, want.KeyGeneration)
				}
			case want.Status == 200:
				var page vaultItemsResponse
				t17Decode(t, e.do("editor", "GET", "/v1/vaults/"+vault+"/items", ""), &page)
				if len(page.Items) != 1 {
					t.Fatalf("一覧 = %+v", page)
				}
				got := page.Items[0]
				if got.Version != want.Version || got.KeyGeneration != want.StoredKeyGeneration || got.Resealed != want.StoredResealed || got.Deleted != in.Delete {
					t.Fatalf("保存された版 = %+v(期待 版 %d 世代 %d 封じ直し %v)", got, want.Version, want.StoredKeyGeneration, want.StoredResealed)
				}
			}
		})
	}
	if ran != 20 {
		t.Fatalf("server_write のベクタ = %d 件(20 のはず。増減したらここも直す)", ran)
	}
}
