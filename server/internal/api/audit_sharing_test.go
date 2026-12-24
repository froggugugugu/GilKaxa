package api

import (
	"context"
	"encoding/base64"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"

	"gilkaxa/server/internal/service"
)

// 2026-12-25 のセキュリティ監査(T120 / T121 / T124)の指摘ごとのテスト。

type recT = httptest.ResponseRecorder

// HIGH-1 / LOW-5 / LOW-6: 名簿はサーバーが知っている事実と食い違ってはいけない。削除した人は disabled で残す。
func TestAuditRosterMustMatchMembers(t *testing.T) {
	e := t121New(t)
	ctx := context.Background()
	put := func(body string) *recT { return e.do("admin1", "PUT", "/v1/admin/roster", body) }
	base := t121RosterOf(t, e.st, 1, 1, t17Editor, t17Viewer, t17Other, t18Admin)
	// 公開鍵のすり替え・居ない人・承認待ちの人・状態の食い違い
	t121Want(t, put(t121Roster(1, 1, t17Editor)), 400, "bad_request", "公開鍵がメンバーの表と違う") // t121Roster の公開鍵は固定の別の値
	t121Want(t, put(t121Roster(1, 1, "bbbbbbbb-0000-4000-8000-0000000000ee")), 400, "bad_request", "居ない人")
	t121Want(t, put(t121RosterOf(t, e.st, 1, 1, t17Editor, t17Pending+":active")), 400, "bad_request", "承認待ちの人を active で載せる")
	t121Want(t, put(t121RosterOf(t, e.st, 1, 1, t17Editor, t17Viewer+":disabled")), 400, "bad_request", "active の人を disabled で載せる")
	t121Want(t, put(t121RosterOf(t, e.st, service.MaxRosterVersionStep+1, 1, t17Editor)), 400, "bad_request", "版の飛びすぎ")
	if v, _ := e.st.R.RosterVersion(ctx); v != 0 {
		t.Fatalf("拒否された名簿が保存された: 版 %d", v)
	}
	t121Want(t, put(base), 200, "", "版 1")
	t121Want(t, put(t121RosterOf(t, e.st, service.MaxRosterVersionStep+1, 1, t17Editor, t17Viewer, t17Other, t18Admin)), 200, "", "上限ちょうどの進み")
	next := int64(service.MaxRosterVersionStep + 2)
	t121Want(t, put(t121RosterOf(t, e.st, next, 1, t17Editor, t17Other, t18Admin)), 400, "bad_request", "前の名簿の人を除く")

	// 家族の削除: 削除した人を除いた名簿・active のままの名簿は拒み、何も変えない
	disable := func(roster string) *recT {
		return e.do("admin1", "POST", "/v1/admin/members/"+t17Viewer+"/disable", `{"roster":`+roster+`}`)
	}
	t121Want(t, disable(t121RosterOf(t, e.st, next, 1, t17Editor, t17Other, t18Admin)), 400, "bad_request", "削除した人を除いた名簿")
	t121Want(t, disable(t121RosterOf(t, e.st, next, 1, t17Editor, t17Other, t18Admin, t17Viewer)), 400, "bad_request", "削除した人が active のままの名簿")
	if m, _ := e.st.R.GetMember(ctx, t17Viewer); m.Status != "active" {
		t.Fatalf("名簿が拒否されたのに削除された: %s", m.Status)
	}
	if _, err := e.st.R.GetMembership(ctx, t17Vault, t17Viewer); err != nil {
		t.Fatalf("名簿が拒否されたのに保管庫から外れた: %v", err)
	}
	t121Want(t, disable(t121RosterOf(t, e.st, next, 1, t17Editor, t17Other, t18Admin, t17Viewer+":disabled")), 200, "", "disabled で残した名簿")
	// 以後の名簿でも、削除した人は disabled のまま残す(持ち主だった人の公開鍵を端末が確かめ続けられる)
	t121Want(t, put(t121RosterOf(t, e.st, next+1, 1, t17Editor, t17Other, t18Admin)), 400, "bad_request", "削除済みの人を後から除く")
	rec := put(t121RosterOf(t, e.st, next+1, 1, t17Editor, t17Other, t18Admin, t17Viewer))
	t121Want(t, rec, 200, "", "削除済みの人を残した名簿")
	got := e.do("editor", "GET", "/v1/members", "").Body.String()
	if !strings.Contains(got, `"member_id":"`+t17Viewer+`"`) || !strings.Contains(got, `"status":"disabled"`) {
		t.Fatalf("名簿に削除した人が disabled で残っていない: %s", got)
	}

	// 承認に添える名簿は、承認した人を載せていること
	path := "/v1/admin/members/" + t17Pending + "/approve"
	sig := base64.StdEncoding.EncodeToString(make([]byte, 64))
	t121Want(t, e.do("admin1", "POST", path, fmt.Sprintf(`{"approval_sig":%q,"roster":%s}`, sig,
		t121RosterOf(t, e.st, next+2, 1, t17Editor, t17Other, t18Admin, t17Viewer))), 400, "bad_request", "承認した人の居ない名簿")
	if m, _ := e.st.R.GetMember(ctx, t17Pending); m.Status != "pending" {
		t.Fatalf("名簿が拒否されたのに承認された: %s", m.Status)
	}
	// 名簿の置き換えは ops_event に版と端末の ID だけで残る(LOW-14)
	evs, _ := e.st.R.ListOpsEvents(ctx, 0, 100)
	n := 0
	for _, ev := range evs {
		if ev.Kind == service.OpsRosterReplaced && strings.HasPrefix(ev.Detail, "version=") && strings.Contains(ev.Detail, " device_id=") {
			n++
		}
	}
	if n != 4 {
		t.Fatalf("名簿の置き換えの記録 = %d 件(4 のはず): %+v", n, evs)
	}
}

// HIGH-1: 持ち主を家族から削除しても、残ったメンバー宛ての包みは(送り主つきのまま)残り、同期で届く。
func TestAuditOwnerDisabledKeepsWrapsForOthers(t *testing.T) {
	e := t121New(t)
	const owned = "aaaaaaaa-0000-4000-8000-0000000001a1"
	t121Want(t, t121Create(e, "viewer", owned), 201, "", "viewer の保管庫")
	t121Want(t, t121Add(e, "viewer", owned, t17Other, "editor", 1), 200, "", "other を追加")
	body := `{"roster":` + t121RosterOf(t, e.st, 1, 1, t17Editor, t17Other, t18Admin, t17Viewer+":disabled") + `}`
	t121Want(t, e.do("admin1", "POST", "/v1/admin/members/"+t17Viewer+"/disable", body), 200, "", "持ち主の削除")
	found := false
	for _, c := range t121Pull(e, "other", 0, 2).Changes {
		if c.KeyWrap != nil && c.VaultID == owned && c.KeyWrap.MemberID == t17Other {
			if c.KeyWrap.WrappedBy == nil || *c.KeyWrap.WrappedBy != t17Viewer {
				t.Fatalf("送り主 = %v", c.KeyWrap.WrappedBy)
			}
			found = true
		}
	}
	if !found {
		t.Fatal("残ったメンバー宛ての包みが届かない")
	}
}

// MEDIUM-3: 保管庫の数の上限(持ち主ごと・メンバーごと)。上限まで入っていても同期は通る。
func TestAuditVaultLimits(t *testing.T) {
	e := t121New(t)
	vault := func(n int) string { return fmt.Sprintf("aaaaaaaa-0000-4000-8000-0000000003%02d", n) }
	// other がすでに入っている共有の保管庫の分を引いて、上限ちょうどまで作る
	have, err := e.st.R.CountSharedMemberships(context.Background(), t17Other)
	if err != nil {
		t.Fatal(err)
	}
	for n := have; n < service.MaxSharedVaultsPerMember; n++ {
		t121Want(t, t121Create(e, "other", vault(n)), 201, "", fmt.Sprintf("作成 %d", n))
	}
	t121Want(t, t121Create(e, "other", vault(60)), 409, "vault_limit_reached", "持ち主の上限")
	// 他人が作った保管庫への追加も、相手が上限なら拒む(同意なしに増やせない)
	const mine = "aaaaaaaa-0000-4000-8000-0000000003a0"
	t121Want(t, t121Create(e, "editor", mine), 201, "", "editor の保管庫")
	t121Want(t, t121Add(e, "editor", mine, t17Other, "viewer", 1), 409, "vault_limit_reached", "メンバーの上限")
	if s := t121Pull(e, "other", 0, 2); len(s.Changes) < 3*(service.MaxSharedVaultsPerMember-have) {
		t.Fatalf("上限まで入った人の同期 = %d 件", len(s.Changes))
	}
}

// LOW-7: 規約バージョン 1 の要求は、同期以外でも共有の保管庫に触れない。個人の保管庫は今までどおり。
func TestAuditProto1CannotTouchSharedVaults(t *testing.T) {
	e := t121New(t)
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	item := t17Path(t121Vault, t17ItemID(1))
	t121Want(t, e.do("editor", "PUT", item, `{"base_version":0,"blob":"QUJD","key_generation":1}`), 200, "", "版 2 の書き込み")
	t121Want(t, e.doProto("editor", "PUT", item, `{"base_version":1,"blob":"QUJD"}`, 1), 403, "not_member", "版 1 の書き込み")
	t121Want(t, e.doProto("editor", "DELETE", item+"?base_version=1", "", 1), 403, "not_member", "版 1 の削除")
	t121Want(t, e.doProto("editor", "GET", item+"/versions", "", 1), 403, "not_member", "版 1 の履歴")
	for _, c := range []struct{ method, path, body string }{
		{"POST", "/v1/vaults", fmt.Sprintf(`{"id":"aaaaaaaa-0000-4000-8000-0000000004a1","meta_blob":%q,"wrapped_vk":%q}`, t121Meta(1), t121Wrap(1))},
		{"GET", "/v1/vaults/" + t121Vault + "/items", ""},
		{"PUT", t121MemberPath(t121Vault, t17Other), `{"role":"viewer","key_wraps":[]}`},
		{"DELETE", t121MemberPath(t121Vault, t17Other), ""},
		{"POST", "/v1/vaults/" + t121Vault + "/rotate", `{}`},
	} {
		rec := e.doProto("editor", c.method, c.path, c.body, 1)
		t121Want(t, rec, 426, "unsupported_proto", "版 1 の "+c.method+" "+c.path)
		if !strings.Contains(rec.Body.String(), `"min_proto":2`) {
			t.Fatalf("426 の本文 = %s", rec.Body.String())
		}
	}
	t121Want(t, e.doProto("admin1", "GET", "/v1/admin/ownerless-vaults", "", 1), 426, "unsupported_proto", "版 1 の持ち主なしの一覧")
	// 個人の保管庫は版 1 でも書けて、履歴も読める
	pItem := t17Path(t121Personal, t17ItemID(2))
	t121Want(t, e.doProto("editor", "PUT", pItem, `{"base_version":0,"blob":"QUJD"}`, 1), 200, "", "版 1 の個人の保管庫への書き込み")
	t121Want(t, e.doProto("editor", "GET", pItem+"/versions", "", 1), 200, "", "版 1 の個人の保管庫の履歴")
	if v, _ := e.st.R.GetLatestItemVersion(context.Background(), t121Vault, t17ItemID(1)); v.Version != 1 {
		t.Fatalf("版 1 の要求で共有の保管庫が変わった: %+v", v)
	}
}

// LOW-12 / LOW-13 / LOW-14 / INFO-17: 作り直しの meta_blob、足りない世代の包み、操作の記録、meta_blob の下限。
func TestAuditRotateMetaAndMissingWraps(t *testing.T) {
	e := t121New(t)
	ctx := context.Background()
	short := base64.StdEncoding.EncodeToString(make([]byte, MinVaultMetaBytes-1))
	t121Want(t, e.do("editor", "POST", "/v1/vaults", fmt.Sprintf(`{"id":%q,"meta_blob":%q,"wrapped_vk":%q}`, t121Vault, short, t121Wrap(1))),
		400, "bad_request", "短すぎる meta_blob")
	t121Want(t, t121Create(e, "editor", t121Vault), 201, "", "作成")
	t121Want(t, e.put("editor", t121Vault, t17ItemID(1), 0, []byte("gen1")), 200, "", "世代 1 の版")
	rotate := func(body string) *recT { return e.do("editor", "POST", "/v1/vaults/"+t121Vault+"/rotate", body) }
	wrap := fmt.Sprintf(`"key_wraps":[{"member_id":%q,"wrapped_vk":%q}]`, t17Editor, t121Wrap(2))
	t121Want(t, rotate(`{"from_generation":1,`+wrap+`}`), 400, "bad_request", "meta_blob なしの作り直し")
	t121Want(t, rotate(fmt.Sprintf(`{"from_generation":1,"meta_blob":%q,%s}`, short, wrap)), 400, "bad_request", "短すぎる meta_blob の作り直し")
	if v, _ := e.st.R.GetVault(ctx, t121Vault); v.KeyGeneration != 1 {
		t.Fatalf("拒否された作り直しで世代が進んだ: %d", v.KeyGeneration)
	}
	t121Want(t, t124Rotate(e, "editor", t121Vault, 1, nil, t17Editor), 200, "", "作り直し")
	v, _ := e.st.R.GetVault(ctx, t121Vault)
	if base64.StdEncoding.EncodeToString(v.MetaBlob) != t121Meta(101) || v.KeyGeneration != 2 {
		t.Fatalf("作り直しの後の保管庫 = 世代 %d meta %x", v.KeyGeneration, v.MetaBlob)
	}
	// 世代 1 の版が残っているので、途中から入る人には世代 1 の包みも要る
	rec := t121Add(e, "editor", t121Vault, t17Other, "viewer", 2)
	t121Want(t, rec, 409, "key_wraps_missing", "世代 1 の包みなしの追加")
	var km keyWrapsMissingResponse
	t17Decode(t, rec, &km)
	if len(km.KeyGenerations) != 1 || km.KeyGenerations[0] != 1 {
		t.Fatalf("足りない世代 = %v", km.KeyGenerations)
	}
	if _, err := e.st.R.GetMembership(ctx, t121Vault, t17Other); err == nil {
		t.Fatal("拒否された追加で membership ができた")
	}
	t121Want(t, t121Add(e, "editor", t121Vault, t17Other, "viewer", 1, 2), 200, "", "全世代の包みつきの追加")
	t121Want(t, e.do("editor", "DELETE", t121MemberPath(t121Vault, t17Other), ""), 200, "", "除外")
	// 操作は ID だけで ops_event に残る
	evs, _ := e.st.R.ListOpsEvents(ctx, 0, 100)
	want := map[string]string{
		service.OpsVaultRotated:       "vault_id=" + t121Vault + " key_generation=2 by=" + t17Editor,
		service.OpsVaultMemberAdded:   "vault_id=" + t121Vault + " member_id=" + t17Other + " by=" + t17Editor,
		service.OpsVaultMemberRemoved: "vault_id=" + t121Vault + " member_id=" + t17Other + " by=" + t17Editor,
	}
	for _, ev := range evs {
		if d, ok := want[ev.Kind]; ok && d == ev.Detail {
			delete(want, ev.Kind)
		}
	}
	if len(want) != 0 {
		t.Fatalf("記録の無い操作 = %v(記録 %+v)", want, evs)
	}
}
