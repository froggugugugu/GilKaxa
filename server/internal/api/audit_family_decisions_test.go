package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 家族リカバリーの監査を受けた人間の決定(2026-12-25。H-1 / M-1 / M-3)のテスト。

// frComplete は、設定 → 要求 → 48 時間 → 受け取り → 完了まで進め、完了の時刻を返す。
func frComplete(t *testing.T, e *frEnv) int64 {
	t.Helper()
	e.setup()
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 200, "", "完了")
	return e.clock.now.Load()
}

func (e *frEnv) undoBody(actor, request string, signer ed25519.PrivateKey) string {
	a := e.actors[actor]
	return fmt.Sprintf(`{"request_id":%q,"old_auth_sig":%q}`, request, b64(ed25519.Sign(signer, auth.FamilyUndoMessage(a.member, request, a.device))))
}

// addDevice は member に端末を足し(今の時刻で登録)、その端末で要求できる actor を name で登録する。
func (e *frEnv) addDevice(name, member, device string, seed byte) {
	e.t.Helper()
	priv := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{seed}, 32))
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.InsertDevice(context.Background(), store.Device{ID: device, MemberID: member, SignPK: priv.Public().(ed25519.PublicKey), Name: name, Status: "active"})
	}); err != nil {
		e.t.Fatal(err)
	}
	e.actors[name] = &t17Actor{member: member, device: device, priv: priv}
}

// H-1: 完了で置き換える前の資格情報を退避し、「復旧の前から有効だった端末 + 復旧の前の account_auth の署名」で取り消せる。
// 取り消すと、資格情報と復旧コードが戻り、完了の時とその後に登録された端末が無効になり、設定が消える(同じ承認者はやり直せない)。
func TestDecisionFamilyUndo(t *testing.T) {
	ctx := context.Background()
	e := frNew(t)
	before := e.member(frPrincipal)
	doneAt := frComplete(t, e)
	after := e.member(frPrincipal)
	if bytes.Equal(after.AccountAuthPK, before.AccountAuthPK) || bytes.Equal(after.RecoveryAuthPK, before.RecoveryAuthPK) {
		t.Fatal("完了で資格情報が置き換わっていない(前提)")
	}
	// 完了で登録された端末(乗っ取った相手の端末)と、その後に登録された端末
	newPriv := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{93}, 32))
	e.actors["new"] = &t17Actor{member: frPrincipal, device: frNewDevice, priv: newPriv}
	e.clock.advance(time.Hour)
	const laterDevice = "cccccccc-0000-4000-8000-0000000000fe"
	e.addDevice("later", frPrincipal, laterDevice, 94)

	// 状態には、取り消せる完了と、前の鍵を導くための前のソルトが出る
	var st struct {
		Undo *struct {
			RequestID   string `json:"request_id"`
			CompletedAt int64  `json:"completed_at"`
			ExpiresAt   int64  `json:"expires_at"`
			KDFSalt     string `json:"kdf_salt"`
		} `json:"undo"`
	}
	t17Decode(t, e.do("principal", "GET", "/v1/recovery/status", ""), &st)
	if st.Undo == nil || st.Undo.RequestID != frRequest || st.Undo.CompletedAt != doneAt ||
		st.Undo.ExpiresAt != doneAt+int64(store.RecoveryUndoWindow/time.Second) || st.Undo.KDFSalt != b64(before.KDFSalt) {
		t.Fatalf("undo = %+v", st.Undo)
	}

	good := e.undoBody("principal", frRequest, e.acct["principal"])
	// 負例: どれも何も変えない
	t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", `{"request_id":"x","old_auth_sig":""}`), 400, "bad_request", "形")
	t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest2, e.acct["principal"])), 404, "recovery_undo_not_available", "別の要求 ID")
	t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["other"])), 403, "current_auth_invalid", "前の鍵ではない署名")
	t121Want(t, e.do("approver", "POST", "/v1/recovery/undo", e.undoBody("approver", frRequest, e.acct["approver"])), 404, "recovery_undo_not_available", "ほかの人")
	// 復旧で登録された端末・その後に登録された端末からは、前の鍵の署名が有っても取り消せない
	t121Want(t, e.do("new", "POST", "/v1/recovery/undo", e.undoBody("new", frRequest, e.acct["principal"])), 404, "recovery_undo_not_available", "復旧で登録された端末")
	t121Want(t, e.do("later", "POST", "/v1/recovery/undo", e.undoBody("later", frRequest, e.acct["principal"])), 404, "recovery_undo_not_available", "後から登録された端末")
	if m := e.member(frPrincipal); !bytes.Equal(m.AccountAuthPK, after.AccountAuthPK) {
		t.Fatal("拒んだ取り消しで資格情報が変わった")
	}

	e.clock.advance(time.Hour)
	rec := e.do("principal", "POST", "/v1/recovery/undo", good)
	t121Want(t, rec, 200, "", "取り消し")
	var out struct {
		Revoked []string `json:"revoked_device_ids"`
	}
	t17Decode(t, rec, &out)
	if len(out.Revoked) != 2 || out.Revoked[0] != laterDevice || out.Revoked[1] != frNewDevice {
		t.Fatalf("無効にした端末 = %v", out.Revoked)
	}
	m := e.member(frPrincipal)
	if !bytes.Equal(m.AccountAuthPK, before.AccountAuthPK) || !bytes.Equal(m.KDFSalt, before.KDFSalt) || m.KDFParams != before.KDFParams ||
		!bytes.Equal(m.EWrapPersonalSK, before.EWrapPersonalSK) || !bytes.Equal(m.RecoveryWrap, before.RecoveryWrap) ||
		!bytes.Equal(m.RecoveryAuthPK, before.RecoveryAuthPK) || !bytes.Equal(m.PersonalPK, before.PersonalPK) {
		t.Fatalf("資格情報が復旧の前に戻っていない: %+v", m)
	}
	for _, who := range []string{"new", "later"} {
		if rec := e.do(who, "GET", "/v1/recovery/status", ""); rec.Code != 401 || t17Code(t, rec) != "device_revoked" {
			t.Fatalf("%s: 取り消しの後 = %d %s", who, rec.Code, rec.Body.String())
		}
	}
	// 前から有った端末は生きている。退避は消え、2 度は取り消せない
	t17Decode(t, e.do("principal", "GET", "/v1/recovery/status", ""), &st)
	if st.Undo != nil {
		t.Fatalf("取り消しの後も undo が出ている: %+v", st.Undo)
	}
	t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", good), 404, "recovery_undo_not_available", "2 度めの取り消し")
	// 設定は消えている: 同じ承認者は、やり直せない(本人が設定し直すまで)
	if _, err := e.st.R.GetRecoveryConfig(ctx, frPrincipal); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("設定が残っている: %v", err)
	}
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frPrincipal)), 403, "not_approver", "同じ承認者のやり直し")
	// 記録と通知
	evs, _ := e.st.R.ListOpsEvents(ctx, 0, 100)
	found := false
	for _, ev := range evs {
		if ev.Kind == service.OpsMemberFamilyRecoveryUndone {
			found = ev.Detail == "member_id="+frPrincipal+" device_id="+e.actors["principal"].device
		}
	}
	if !found || e.events[len(e.events)-1] != FamilyRecoveryUndone {
		t.Fatalf("ops_event / 通知: found=%v events=%v", found, e.events)
	}
}

// H-1: 退避は 30 日で使えなくなり、削除ジョブが消す。期限内は、次の完了が有っても上書きしない。
func TestDecisionFamilyUndoWindowAndKeepFirst(t *testing.T) {
	ctx := context.Background()
	t.Run("30 日", func(t *testing.T) {
		e := frNew(t)
		frComplete(t, e)
		good := e.undoBody("principal", frRequest, e.acct["principal"])
		e.clock.advance(store.RecoveryUndoWindow - time.Second)
		if res, err := ops.RunPurge(ctx, e.st, e.clock, ops.PurgeConfig{}); err != nil || res.RecoveryUndoPurged != 0 {
			t.Fatalf("期限の前の削除 = %+v %v", res, err)
		}
		e.clock.advance(time.Second)
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", good), 404, "recovery_undo_not_available", "30 日の後")
		if res, err := ops.RunPurge(ctx, e.st, e.clock, ops.PurgeConfig{}); err != nil || res.RecoveryUndoPurged != 1 {
			t.Fatalf("期限の後の削除 = %+v %v", res, err)
		}
	})
	t.Run("上書きしない", func(t *testing.T) {
		e := frNew(t)
		before := e.member(frPrincipal)
		frComplete(t, e)
		// 乗っ取った相手が、置き換えた資格情報でもう一度復旧をやり直しても、退避は最初の「復旧の前」のまま
		if err := e.st.Update(ctx, func(q *store.Queries) error {
			return q.StashRecoveryUndo(ctx, store.RecoveryUndo{MemberID: frPrincipal, RequestID: frRequest2, NewDeviceID: "x",
				KDFSalt: []byte("EVIL"), KDFParams: "{}", AccountAuthPK: []byte("EVIL"), EWrapPersonalSK: []byte("EVIL"),
				RecoveryWrap: []byte("EVIL"), RecoveryAuthPK: []byte("EVIL")})
		}); err != nil {
			t.Fatal(err)
		}
		u, err := e.st.R.GetRecoveryUndo(ctx, frPrincipal)
		if err != nil || u.RequestID != frRequest || !bytes.Equal(u.AccountAuthPK, before.AccountAuthPK) {
			t.Fatalf("退避が上書きされた: %+v %v", u, err)
		}
	})
}

// M-1: 設定の変更には、設定の内容を束縛した current_auth_sig が要る。端末署名だけでは変えられない。
func TestDecisionFamilyConfigRequiresCurrentAuthSig(t *testing.T) {
	e := frNew(t)
	bare := e.configBody(1, frApprover, 72)
	withSig := func(sig string) string {
		return strings.TrimSuffix(bare, "}") + fmt.Sprintf(`,"current_auth_sig":%q}`, sig)
	}
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", withSig("")), 400, "bad_request", "署名なし")
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", withSig(frB('x', 64))), 403, "current_auth_invalid", "でたらめな署名")
	// 別の人の account_auth 鍵・端末の署名鍵での署名は通らない
	for name, key := range map[string]ed25519.PrivateKey{"別の人の鍵": e.acct["other"], "端末の署名鍵": e.actors["principal"].priv} {
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.signConfig("principal", key, bare)), 403, "current_auth_invalid", name)
	}
	// 正しい署名でも、内容を 1 つでも替えると通らない(承認者・版・断片・封筒・family_auth_pk を束縛)
	signed := e.signConfig("principal", e.acct["principal"], bare)
	for name, body := range map[string]string{
		"承認者を替える":             strings.Replace(signed, frApprover, frOther, 1),
		"版を替える":               strings.Replace(signed, `"version":1`, `"version":2`, 1),
		"サーバーの断片を替える":         strings.Replace(signed, b64(e.shareSrv), frB('Z', 32), 1),
		"承認者宛ての包みを替える":        strings.Replace(signed, frB('A', recoveryApproverShareLen), frB('B', recoveryApproverShareLen), 1),
		"封筒を替える":              strings.Replace(signed, frB('W', 72), frB('V', 72), 1),
		"family_auth_pk を替える": strings.Replace(signed, b64(e.authPriv.Public().(ed25519.PublicKey)), frB('q', 32), 1),
	} {
		if body == signed {
			t.Fatalf("%s: 置き換えが効いていない", name)
		}
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", body), 403, "current_auth_invalid", name)
	}
	// 別の端末から送ると通らない(端末 ID を束縛)
	e.addDevice("second", frPrincipal, "cccccccc-0000-4000-8000-0000000000fc", 96)
	t121Want(t, e.do("second", "PUT", "/v1/recovery/config", signed), 403, "current_auth_invalid", "別の端末からの使い回し")
	if _, err := e.st.R.GetRecoveryConfig(context.Background(), frPrincipal); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("拒んだ要求で設定ができた: %v", err)
	}
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", signed), 200, "", "正しい署名")
	// 設定をやめるのは、端末署名のまま
	t121Want(t, e.do("principal", "DELETE", "/v1/recovery/config", ""), 200, "", "設定をやめる")
}

// M-1: 署名の失敗は、メンバーごとに回数を制限する。
func TestDecisionFamilyConfigAuthFailLimit(t *testing.T) {
	e := frNew(t)
	e.h = nil
	a := auth.New(auth.Config{Store: e.st, Clock: e.clock, RateLimit: 1_000_000})
	big := Limit{N: 1_000_000, Window: time.Minute}
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv", ServerVersion: "0.0.0-test"},
		FamilyRecoveryModule(FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(e.st, e.clock), Auth: a, Secret: e.secret, Clock: e.clock,
			Limits: FamilyRecoveryLimits{StartApprover: big, CollectIP: big, CompleteIP: big, CompleteFail: big, AuthFail: Limit{N: 2, Window: time.Hour}}}))
	bad := e.signConfig("principal", e.acct["other"], e.configBody(1, frApprover, 72))
	for i := 0; i < 2; i++ {
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", bad), 403, "current_auth_invalid", "失敗")
	}
	if rec := e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)); rec.Code != 429 {
		t.Fatalf("上限の後(正しい署名でも)= %d %s", rec.Code, rec.Body.String())
	}
	t121Want(t, e.do("other", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "ほかの人には数えない")
}

// M-3: 無効化された本人の端末にも、進行中の要求の確認と停止だけを許す。ほかの口は 401 device_revoked のまま。
func TestDecisionRevokedDeviceMayWatchAndCancelOnly(t *testing.T) {
	revoke := func(t *testing.T, e *frEnv, actor string) {
		t.Helper()
		t121Want(t, e.do("admin", "POST", "/v1/admin/devices/"+e.actors[actor].device+"/revoke", ""), 200, "", "無効化")
	}
	revoked := func(t *testing.T, rec *recT, what string) {
		t.Helper()
		if rec.Code != 401 || t17Code(t, rec) != "device_revoked" {
			t.Fatalf("%s = %d %s(401 device_revoked のはず)", what, rec.Code, rec.Body.String())
		}
	}
	t.Run("待機中に無効化された端末", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		e.clock.advance(time.Hour)
		revoke(t, e, "principal")
		// 見えるのは、自分への進行中の要求だけ
		st := e.status("principal")
		if len(st.IncomingRaw) != 1 || st.IncomingRaw[0].ID != frRequest || len(st.Approved) != 0 || len(st.Family) != 0 {
			t.Fatalf("無効化された端末の状態 = %+v", st)
		}
		// 例外は 2 つの口だけ: 同期・アイテム・設定・要求の開始・取り消し・管理・名簿は通らない
		for name, rec := range map[string]*recT{
			"同期":     e.do("principal", "GET", "/v1/sync?since=0", ""),
			"名簿":     e.do("principal", "GET", "/v1/members", ""),
			"設定の取得":  e.do("principal", "GET", "/v1/recovery/config", ""),
			"設定の変更":  e.do("principal", "PUT", "/v1/recovery/config", e.configBody(2, frOther, 72)),
			"設定をやめる": e.do("principal", "DELETE", "/v1/recovery/config", ""),
			"要求の開始":  e.do("principal", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frOther)),
			"取り消し":   e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])),
			"管理の状態":  e.do("principal", "GET", "/v1/admin/status", ""),
			"端末の無効化": e.do("principal", "POST", "/v1/admin/devices/"+e.actors["other"].device+"/revoke", ""),
		} {
			revoked(t, rec, name)
		}
		// 止められる(自分のアカウントへの要求)
		rec := e.do("principal", "POST", frCancelPath(frRequest), "")
		t121Want(t, rec, 200, "", "無効化された端末からの停止")
		if r, _ := e.st.R.GetRecoveryRequest(context.Background(), frRequest); r.State != store.RecoveryCancelled {
			t.Fatalf("状態 = %s", r.State)
		}
		// 進行中の要求が無くなったら、例外も無くなる
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "停止の後の状態")
		revoked(t, e.do("principal", "POST", frCancelPath(frRequest), ""), "停止の後の停止")
	})
	t.Run("要求の開始の前に無効化された端末", func(t *testing.T) {
		e := frNew(t)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
		revoke(t, e, "principal")
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "進行中の要求が無い")
		e.clock.advance(store.RecoveryRevokedDeviceGrace)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 201, "", "要求の開始(無効化のちょうど 30 日後)")
		if st := e.status("principal"); len(st.IncomingRaw) != 1 {
			t.Fatalf("30 日以内に無効化された端末 = %+v", st)
		}
		t121Want(t, e.do("principal", "POST", frCancelPath(frRequest), ""), 200, "", "停止")
	})
	t.Run("ずっと前に無効化された端末", func(t *testing.T) {
		e := frNew(t)
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
		revoke(t, e, "principal")
		e.clock.advance(store.RecoveryRevokedDeviceGrace + time.Second)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 201, "", "要求の開始")
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "30 日より前に無効化された端末の状態")
		revoked(t, e.do("principal", "POST", frCancelPath(frRequest), ""), "30 日より前に無効化された端末の停止")
	})
	t.Run("ほかの人への要求", func(t *testing.T) {
		e := frNew(t)
		e.setup() // principal への要求(承認者は approver)
		// 承認者・管理者・関係ない人の無効化された端末は、この要求を見ることも止めることもできない
		for _, who := range []string{"other", "approver"} {
			revoke(t, e, who)
			revoked(t, e.do(who, "GET", "/v1/recovery/status", ""), who+" の状態")
			revoked(t, e.do(who, "POST", frCancelPath(frRequest), ""), who+" の停止")
		}
	})
	t.Run("自分への要求が有っても、承認者としては止められない", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		// approver 自身も other を承認者に設定していて、other が approver への要求を始めている
		t121Want(t, e.do("approver", "PUT", "/v1/recovery/config", e.configBody(1, frOther, 72)), 200, "", "approver の設定")
		t121Want(t, e.do("other", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frApprover)), 201, "", "approver への要求")
		// approver の端末を無効化すると、approver が始めた要求(principal への要求)は失効する(M-2)ので、ここでは端末を足して確かめる
		e.addDevice("approver2", frApprover, "cccccccc-0000-4000-8000-0000000000fb", 97)
		revoke(t, e, "approver2")
		st := e.status("approver2")
		if len(st.IncomingRaw) != 1 || st.IncomingRaw[0].ID != frRequest2 || len(st.Approved) != 0 {
			t.Fatalf("状態 = %+v", st)
		}
		t121Want(t, e.do("approver2", "POST", frCancelPath(frRequest), ""), 404, "not_found", "承認者としての停止")
		t121Want(t, e.do("approver2", "POST", frCancelPath(frRequest2), ""), 200, "", "自分への要求の停止")
	})
}
