package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

const (
	t18Admin   = "eeeeeeee-0000-4000-8000-000000000001"
	t18AdminD1 = "ffffffff-0000-4000-8000-000000000001"
	t18AdminD2 = "ffffffff-0000-4000-8000-000000000002"
)

// t18New は T17 の環境に管理者(端末 2 台)を足し、T18 のモジュールと同期・アイテムを配線する。
func t18New(t *testing.T) *t17Env {
	t.Helper()
	e := t17New(t)
	ctx := context.Background()
	for i, dev := range []string{t18AdminD1, t18AdminD2} {
		seed := make([]byte, 32)
		seed[0], seed[1] = byte(100+i), 18
		priv := ed25519.NewKeyFromSeed(seed)
		name := fmt.Sprintf("admin%d", i+1)
		e.actors[name] = &t17Actor{member: t18Admin, device: dev, priv: priv}
		if err := e.st.Update(ctx, func(q *store.Queries) error {
			if i == 0 {
				if err := q.InsertMember(ctx, store.Member{ID: t18Admin, DisplayName: "admin", Role: "admin", PersonalPK: append(bytes.Repeat([]byte{1}, 31), 99), AccountAuthPK: []byte{2, 99},
					KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte("SECRET-EWRAP"), AdminSignWrap: []byte("SECRET-SIGNWRAP"), CreatedAt: 9, Status: "active"}); err != nil {
					return err
				}
			}
			return q.InsertDevice(ctx, store.Device{ID: dev, MemberID: t18Admin, SignPK: priv.Public().(ed25519.PublicKey), Name: name, Status: "active"})
		}); err != nil {
			t.Fatal(err)
		}
	}
	clock := store.ClockFunc(func() time.Time { return time.Unix(t17Now, 0) })
	a := auth.New(auth.Config{Store: e.st, Clock: clock, RateLimit: 1_000_000})
	ds := service.NewDeviceService(e.st)
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv", ServerVersion: "0.0.0-test"},
		ItemsModule(service.NewItemService(e.st), a, nil), SyncModule(service.NewSyncService(e.st), a, nil),
		AdminDevicesModule(ds, a), AdminStatusModule(ds, a))
	return e
}

func t18Revoke(e *t17Env, actor, device string) int {
	return e.do(actor, "POST", "/v1/admin/devices/"+device+"/revoke", "").Code
}

// FR-011: 無効化した端末の以後の同期は 401 device_revoked。無効化前は 200。他の端末は影響を受けない。
func TestT18RevokedDeviceCannotSync(t *testing.T) {
	e := t18New(t)
	if rec := e.do("editor", "GET", "/v1/sync", ""); rec.Code != 200 {
		t.Fatalf("無効化前: %d", rec.Code)
	}
	rec := e.do("admin1", "POST", "/v1/admin/devices/"+e.actors["editor"].device+"/revoke", "")
	if rec.Code != 200 {
		t.Fatalf("revoke: %d %s", rec.Code, rec.Body.String())
	}
	var dp struct {
		ID, MemberID, Name, Status string
		LastSeen                   *int64 `json:"last_seen"`
	}
	t17Decode(t, rec, &dp)
	if dp.Status != "revoked" || dp.ID != e.actors["editor"].device {
		t.Fatalf("応答 = %+v", dp)
	}
	for _, path := range []string{"/v1/sync", "/v1/sync?since=1"} {
		rec = e.do("editor", "GET", path, "")
		if rec.Code != 401 || t17Code(t, rec) != "device_revoked" {
			t.Fatalf("無効化後 %s: %d %s", path, rec.Code, rec.Body.String())
		}
	}
	// アイテムの書き込みも拒否
	if rec = e.put("editor", t17Vault, t17ItemID(1), 0, []byte("x")); rec.Code != 401 {
		t.Fatalf("書き込み: %d", rec.Code)
	}
	// 他の端末(viewer)は同期できる
	if rec = e.do("viewer", "GET", "/v1/sync", ""); rec.Code != 200 {
		t.Fatalf("他端末: %d", rec.Code)
	}
}

func TestT18RevokeStatusCodes(t *testing.T) {
	e := t18New(t)
	editorDev := e.actors["editor"].device
	if c := t18Revoke(e, "editor", e.actors["viewer"].device); c != 403 {
		t.Fatalf("一般メンバー: %d", c)
	}
	rec := e.do("editor", "POST", "/v1/admin/devices/"+e.actors["viewer"].device+"/revoke", "")
	if t17Code(t, rec) != "not_admin" {
		t.Fatalf("code = %s", rec.Body.String())
	}
	if rec = e.do("viewer", "GET", "/v1/sync", ""); rec.Code != 200 {
		t.Fatal("拒否された revoke で viewer が無効化された")
	}
	if c := t18Revoke(e, "admin1", "00000000-0000-4000-8000-000000000000"); c != 404 {
		t.Fatalf("存在しない端末: %d", c)
	}
	if c := t18Revoke(e, "admin1", "not-a-uuid"); c != 400 {
		t.Fatalf("不正 ID: %d", c)
	}
	if c := t18Revoke(e, "admin1", editorDev); c != 200 {
		t.Fatalf("revoke: %d", c)
	}
	if c := t18Revoke(e, "admin1", editorDev); c != 200 { // 冪等
		t.Fatalf("2 回目: %d", c)
	}
	// 無効化された端末からの revoke は 401
	if rec = e.do("editor", "POST", "/v1/admin/devices/"+editorDev+"/revoke", ""); rec.Code != 401 {
		t.Fatalf("revoked 端末: %d", rec.Code)
	}
}

// 管理者が締め出されない: 最後の有効な端末は無効化できない。2 台目があれば 1 台目は無効化できる。
func TestT18AdminLockoutPrevention(t *testing.T) {
	e := t18New(t)
	if c := t18Revoke(e, "admin1", t18AdminD2); c != 200 { // 自分以外の端末
		t.Fatalf("admin2 の無効化: %d", c)
	}
	rec := e.do("admin1", "POST", "/v1/admin/devices/"+t18AdminD1+"/revoke", "")
	if rec.Code != 403 || t17Code(t, rec) != "last_active_device" {
		t.Fatalf("最後の端末: %d %s", rec.Code, rec.Body.String())
	}
	if rec = e.do("admin1", "GET", "/v1/admin/status", ""); rec.Code != 200 {
		t.Fatalf("管理者がロックアウトされた: %d", rec.Code)
	}
	// 2 台あるなら自分の端末でも無効化できる(別の端末が残る)
	e2 := t18New(t)
	if c := t18Revoke(e2, "admin1", t18AdminD1); c != 200 {
		t.Fatalf("2 台中 1 台の自己無効化: %d", c)
	}
	if rec = e2.do("admin2", "GET", "/v1/admin/status", ""); rec.Code != 200 {
		t.Fatalf("残った端末: %d", rec.Code)
	}
	// 他メンバーの最後の端末は無効化できる(紛失対応)
	if c := t18Revoke(e2, "admin2", e2.actors["other"].device); c != 200 {
		t.Fatalf("他メンバーの最後の端末: %d", c)
	}
}

func TestT18StatusAdminOnlyAndNoSecrets(t *testing.T) {
	e := t18New(t)
	// 一般メンバーは 403
	for _, who := range []string{"editor", "viewer", "other"} {
		rec := e.do(who, "GET", "/v1/admin/status", "")
		if rec.Code != 403 || t17Code(t, rec) != "not_admin" {
			t.Fatalf("%s: %d", who, rec.Code)
		}
	}
	// 他メンバーの個人保管庫にアイテムを作る(平文に相当する識別可能な文字列)
	if rec := e.put("other", t17OtherVault, t17ItemID(50), 0, []byte("TOP-SECRET-BLOB")); rec.Code != 200 {
		t.Fatalf("put: %d", rec.Code)
	}
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.InsertOpsEvent(context.Background(), "backup", "ok")
	}); err != nil {
		t.Fatal(err)
	}
	rec := e.do("admin1", "GET", "/v1/admin/status", "")
	if rec.Code != 200 {
		t.Fatalf("status: %d %s", rec.Code, rec.Body.String())
	}
	body := rec.Body.String()
	for _, banned := range []string{"TOP-SECRET-BLOB", "VE9QLVNFQ1JFVC1CTE9C", "SECRET-EWRAP", "U0VDUkVULUVXUkFQ", "SECRET-SIGNWRAP", "U0VDUkVULVNJR05XUkFQ",
		"blob", "wrapped_vk", "e_wrap", "E_wrap", "admin_sign_wrap", "sign_pk", "wrap-editor", "d3JhcC1lZGl0b3I"} {
		if strings.Contains(body, banned) {
			t.Fatalf("応答に %q が含まれる: %s", banned, body)
		}
	}
	var got struct {
		ServerID      string           `json:"server_id"`
		ServerVersion string           `json:"server_version"`
		SchemaVersion int              `json:"schema_version"`
		Proto         int              `json:"proto"`
		Checks        []map[string]any `json:"checks"`
		LastBackup    map[string]any   `json:"last_backup"`
		Members       []map[string]any `json:"members"`
		Devices       []map[string]any `json:"devices"`
	}
	t17Decode(t, rec, &got)
	if got.ServerID != "srv" || got.SchemaVersion < 1 || got.Proto != 2 || len(got.Members) != 5 || len(got.Devices) != 6 {
		t.Fatalf("status = %s", body)
	}
	if got.LastBackup == nil || got.LastBackup["ok"] != true || len(got.Checks) != 1 {
		t.Fatalf("checks / last_backup = %s", body)
	}
	for _, m := range got.Members {
		var raw map[string]json.RawMessage
		b, _ := json.Marshal(m)
		_ = json.Unmarshal(b, &raw)
		for _, k := range []string{"e_wrap_personal_sk", "admin_sign_wrap", "kdf_salt"} {
			if _, ok := raw[k]; ok {
				t.Fatalf("member に %s", k)
			}
		}
	}
	// 管理者でも他メンバーの保管庫の中身は同期で得られない
	if rec = e.do("admin1", "GET", "/v1/sync", ""); rec.Code != 200 || strings.Contains(rec.Body.String(), "VE9QLVNFQ1JFVC1CTE9C") {
		t.Fatalf("admin sync: %d", rec.Code)
	}
	if rec = e.do("admin1", "GET", t17Path(t17OtherVault, t17ItemID(50))+"/versions", ""); rec.Code != http.StatusForbidden {
		t.Fatalf("admin が他人の保管庫の履歴を取得: %d", rec.Code)
	}
}

// 無効化は ops_event に内容なしで記録され、checks には載らない。
func TestT18RevokeRecordsOpsEvent(t *testing.T) {
	e := t18New(t)
	t18Revoke(e, "admin1", e.actors["viewer"].device)
	evs, err := e.st.R.ListOpsEvents(context.Background(), 0, 10)
	if err != nil || len(evs) != 1 || evs[0].Kind != "device_revoked" || evs[0].Detail != "" {
		t.Fatalf("events = %+v, %v", evs, err)
	}
	rec := e.do("admin1", "GET", "/v1/admin/status", "")
	var got struct{ Checks []any }
	t17Decode(t, rec, &got)
	if len(got.Checks) != 0 {
		t.Fatalf("checks = %v", got.Checks)
	}
}

// T134(FR-028): self_check はセルフチェックの最新の結果。直し方(fix)は異常の項目にだけ付く。結果が無ければ null。
func TestT134StatusSelfCheck(t *testing.T) {
	e := t18New(t)
	selfCheck := func() (any, bool) {
		rec := e.do("admin1", "GET", "/v1/admin/status", "")
		if rec.Code != 200 {
			t.Fatalf("status: %d %s", rec.Code, rec.Body.String())
		}
		var got map[string]any
		t17Decode(t, rec, &got)
		v, present := got["self_check"]
		return v, present
	}
	// 口が無い(テストの既定)とき: キーはあり、値は null
	if v, present := selfCheck(); !present || v != nil {
		t.Fatalf("口なし = %v, %v", v, present)
	}
	var cur *SelfCheckStatus
	a := auth.New(auth.Config{Store: e.st, Clock: store.ClockFunc(func() time.Time { return time.Unix(t17Now, 0) }), RateLimit: 1_000_000})
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv", ServerVersion: "0.0.0-test", SelfCheck: func() *SelfCheckStatus { return cur }},
		AdminStatusModule(service.NewDeviceService(e.st), a))
	// まだ 1 回も確認していない: null
	if v, _ := selfCheck(); v != nil {
		t.Fatalf("結果なし = %v", v)
	}
	cur = &SelfCheckStatus{CheckedAt: 1234, Items: []SelfCheckItem{
		{ID: "disk", OK: true, Code: "ok", Message: "十分です", Fix: "出さない"},
		{ID: "backup", OK: false, Code: "backup_failed", Message: "失敗しました", Fix: "ログを見てください"},
	}}
	v, _ := selfCheck()
	sc, _ := v.(map[string]any)
	items, _ := sc["items"].([]any)
	if sc["checked_at"] != float64(1234) || sc["ok"] != false || len(items) != 2 {
		t.Fatalf("self_check = %v", v)
	}
	disk, _ := items[0].(map[string]any)
	backup, _ := items[1].(map[string]any)
	if _, hasFix := disk["fix"]; hasFix || disk["id"] != "disk" || disk["ok"] != true || disk["code"] != "ok" || disk["message"] != "十分です" {
		t.Fatalf("disk = %v", disk)
	}
	if backup["id"] != "backup" || backup["ok"] != false || backup["code"] != "backup_failed" || backup["fix"] != "ログを見てください" {
		t.Fatalf("backup = %v", backup)
	}
	// 一般メンバーには出さない(403 のまま)
	if rec := e.do("editor", "GET", "/v1/admin/status", ""); rec.Code != 403 {
		t.Fatalf("一般メンバー: %d", rec.Code)
	}
	// すべて正常なら ok = true
	cur = &SelfCheckStatus{CheckedAt: 1, Items: []SelfCheckItem{{ID: "disk", OK: true, Code: "ok", Message: "m"}}}
	if v, _ := selfCheck(); v.(map[string]any)["ok"] != true {
		t.Fatalf("正常 = %v", v)
	}
}
