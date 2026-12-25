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

// H-1: 退避は 30 日で使えなくなり、削除ジョブが消す。
func TestDecisionFamilyUndoWindow(t *testing.T) {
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
}

// frSecondCompletion は、1 回めの完了(frComplete)の 1 時間後に、2 回めの完了が有った状態を作る(完了の取引がすることを、ストアで再現する。
// 完了の口は、設定・承認・48 時間をもう一巡させないと通らないため)。1 回めの完了が置いた資格情報の鍵を mid(テストが秘密鍵を持つ鍵)に
// 差し替えてから、それを退避に積み(要求 ID は frRequest2)、資格情報を乗っ取った相手の値に置き換える。2 回めの完了の時刻を返す。
func frSecondCompletion(t *testing.T, e *frEnv, mid ed25519.PrivateKey) int64 {
	t.Helper()
	ctx := context.Background()
	e.clock.advance(time.Hour)
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		if err := q.UpdateCredentials(ctx, frPrincipal, []byte("MID-SALT"), "{}", mid.Public().(ed25519.PublicKey), []byte("MID-EWRAP"), nil); err != nil {
			return err
		}
		m, err := q.GetMember(ctx, frPrincipal)
		if err != nil {
			return err
		}
		if err := q.StashRecoveryUndo(ctx, store.RecoveryUndo{MemberID: frPrincipal, RequestID: frRequest2, NewDeviceID: "cccccccc-0000-4000-8000-0000000000fd",
			KDFSalt: m.KDFSalt, KDFParams: m.KDFParams, AccountAuthPK: m.AccountAuthPK, EWrapPersonalSK: m.EWrapPersonalSK,
			AdminSignWrap: m.AdminSignWrap, RecoveryWrap: m.RecoveryWrap, RecoveryAuthPK: m.RecoveryAuthPK}); err != nil {
			return err
		}
		return q.UpdateCredentials(ctx, frPrincipal, []byte("EVIL-SALT"), "{}", bytes.Repeat([]byte{0xEE}, 32), []byte("EVIL-EWRAP"), nil)
	}); err != nil {
		t.Fatal(err)
	}
	return e.clock.now.Load()
}

// 2026-12-25 人間の決定: 退避は完了ごとに積む。30 日以内に 2 回めの復旧が有っても、どちらの完了も取り消せる。
// 取り消すのは要求 ID で選んだ完了と、それより後の完了。それより前の完了の退避は残る。
func TestDecisionFamilyUndoStack(t *testing.T) {
	ctx := context.Background()
	mid := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{95}, 32))
	prepare := func(t *testing.T) (*frEnv, store.Member, int64, int64) {
		e := frNew(t)
		before := e.member(frPrincipal)
		first := frComplete(t, e)
		// 1 回めの完了で登録された端末(2 回めの完了より前から有る)
		e.actors["new"] = &t17Actor{member: frPrincipal, device: frNewDevice, priv: ed25519.NewKeyFromSeed(bytes.Repeat([]byte{93}, 32))}
		second := frSecondCompletion(t, e, mid)
		return e, before, first, second
	}
	t.Run("状態は端末ごとに取り消せる完了を新しい順で返す", func(t *testing.T) {
		e, before, first, second := prepare(t)
		st := e.status("principal")
		if st.undoIDs() != frRequest2+","+frRequest || st.Undo == nil || st.Undo.RequestID != frRequest2 {
			t.Fatalf("前から有った端末の undos = %q undo = %+v", st.undoIDs(), st.Undo)
		}
		if st.Undos[0].CompletedAt != second || st.Undos[0].KDFSalt != b64([]byte("MID-SALT")) ||
			st.Undos[1].CompletedAt != first || st.Undos[1].KDFSalt != b64(before.KDFSalt) {
			t.Fatalf("undos の中身 = %+v", st.Undos)
		}
		// 1 回めの完了で登録された端末が取り消せるのは、2 回めの完了だけ
		if st := e.status("new"); st.undoIDs() != frRequest2 || st.Undo == nil || st.Undo.RequestID != frRequest2 {
			t.Fatalf("1 回めの完了で登録された端末の undos = %q", st.undoIDs())
		}
		// 取り消せる完了の無い人
		if st := e.status("other"); st.Undo != nil || st.Undos == nil || len(st.Undos) != 0 {
			t.Fatalf("ほかの人の undo = %+v undos = %+v", st.Undo, st.Undos)
		}
	})
	t.Run("2 回めだけを取り消す", func(t *testing.T) {
		e, before, _, _ := prepare(t)
		// 2 回めの完了の退避の鍵は mid。1 回めの前の鍵では取り消せない(逆も同じ)
		t121Want(t, e.do("new", "POST", "/v1/recovery/undo", e.undoBody("new", frRequest2, e.acct["principal"])), 403, "current_auth_invalid", "別の完了の鍵")
		t121Want(t, e.do("new", "POST", "/v1/recovery/undo", e.undoBody("new", frRequest, e.acct["principal"])), 404, "recovery_undo_not_available", "自分が登録された完了")
		t121Want(t, e.do("new", "POST", "/v1/recovery/undo", e.undoBody("new", frRequest2, mid)), 200, "", "2 回めの完了の取り消し")
		m := e.member(frPrincipal)
		if !bytes.Equal(m.AccountAuthPK, mid.Public().(ed25519.PublicKey)) || string(m.KDFSalt) != "MID-SALT" {
			t.Fatalf("2 回めの完了の前の値に戻っていない: %q", m.KDFSalt)
		}
		// 1 回めの完了の退避は残り、前から有った端末は、まだ 1 回めも取り消せる
		if st := e.status("principal"); st.undoIDs() != frRequest {
			t.Fatalf("残った undos = %q", st.undoIDs())
		}
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), 200, "", "1 回めの完了の取り消し")
		m = e.member(frPrincipal)
		if !bytes.Equal(m.AccountAuthPK, before.AccountAuthPK) || !bytes.Equal(m.KDFSalt, before.KDFSalt) || !bytes.Equal(m.RecoveryAuthPK, before.RecoveryAuthPK) {
			t.Fatal("最初の値に戻っていない")
		}
		if us, err := e.st.R.ListRecoveryUndo(ctx, frPrincipal); err != nil || len(us) != 0 {
			t.Fatalf("退避が残っている: %+v %v", us, err)
		}
	})
	t.Run("1 回めを取り消すと 2 回めも無かったことになる", func(t *testing.T) {
		e, before, _, _ := prepare(t)
		rec := e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"]))
		t121Want(t, rec, 200, "", "1 回めの完了の取り消し")
		if m := e.member(frPrincipal); !bytes.Equal(m.AccountAuthPK, before.AccountAuthPK) || !bytes.Equal(m.KDFSalt, before.KDFSalt) {
			t.Fatal("最初の値に戻っていない")
		}
		// 1 回めの完了で登録された端末は無効になる(それ以後に登録された端末)
		if d, _ := e.st.R.GetDevice(ctx, frNewDevice); d.Status != "revoked" {
			t.Fatalf("1 回めの完了で登録された端末 = %s", d.Status)
		}
		if us, err := e.st.R.ListRecoveryUndo(ctx, frPrincipal); err != nil || len(us) != 0 {
			t.Fatalf("後の完了の退避が残っている: %+v %v", us, err)
		}
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest2, mid)), 404, "recovery_undo_not_available", "消えた 2 回めの取り消し")
	})
	t.Run("期限は完了ごと", func(t *testing.T) {
		e, _, _, _ := prepare(t)
		// 1 回めの完了から 30 日(2 回めはその 1 時間後なので、まだ期限内)
		e.clock.advance(store.RecoveryUndoWindow - time.Hour)
		if st := e.status("principal"); st.undoIDs() != frRequest2 {
			t.Fatalf("1 回めの期限の後の undos = %q", st.undoIDs())
		}
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), 404, "recovery_undo_not_available", "期限を過ぎた 1 回め")
		if res, err := ops.RunPurge(ctx, e.st, e.clock, ops.PurgeConfig{}); err != nil || res.RecoveryUndoPurged != 1 {
			t.Fatalf("削除 = %+v %v", res, err)
		}
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest2, mid)), 200, "", "期限内の 2 回め")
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
		// 例外は 2 つの口だけ: 同期・アイテム・設定・要求の開始・取り消し(取り消せる完了が無い)・管理・名簿は通らない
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
	// 2026-12-25 人間の決定: 乗っ取った相手が(管理者として)本人の端末を無効にしても、本人は完了を取り消せる。
	// 通すのは、取り消せる完了が有り、端末の登録がその完了より前で、無効化がその完了の時か後のときだけ。口は status と undo の 2 つ。
	t.Run("完了の後に無効化された端末は取り消せる", func(t *testing.T) {
		e := frNew(t)
		before := e.member(frPrincipal)
		frComplete(t, e)
		e.clock.advance(time.Hour)
		revoke(t, e, "principal")
		// 見えるのは、取り消せる完了だけ(進行中の要求は無い)
		st := e.status("principal")
		if st.undoIDs() != frRequest || st.Undo == nil || len(st.IncomingRaw) != 0 || len(st.Approved) != 0 || len(st.Family) != 0 {
			t.Fatalf("無効化された端末の状態 = %+v", st)
		}
		// 例外は status と undo だけ: 停止(進行中の要求が無い)・同期・設定・要求の開始・管理は通らない
		for name, rec := range map[string]*recT{
			"停止":     e.do("principal", "POST", frCancelPath(frRequest), ""),
			"同期":     e.do("principal", "GET", "/v1/sync?since=0", ""),
			"名簿":     e.do("principal", "GET", "/v1/members", ""),
			"設定の取得":  e.do("principal", "GET", "/v1/recovery/config", ""),
			"設定の変更":  e.do("principal", "PUT", "/v1/recovery/config", e.configBody(2, frOther, 72)),
			"設定をやめる": e.do("principal", "DELETE", "/v1/recovery/config", ""),
			"要求の開始":  e.do("principal", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frOther)),
			"管理の状態":  e.do("principal", "GET", "/v1/admin/status", ""),
		} {
			revoked(t, rec, name)
		}
		// 前の鍵の署名は、無効化された端末でも要る
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["other"])), 403, "current_auth_invalid", "前の鍵ではない署名")
		t121Want(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), 200, "", "無効化された端末からの取り消し")
		if m := e.member(frPrincipal); !bytes.Equal(m.AccountAuthPK, before.AccountAuthPK) {
			t.Fatal("資格情報が戻っていない")
		}
		// 取り消しても、その端末の無効化は解かない。取り消せる完了が無くなったら、例外も無くなる
		if d, _ := e.st.R.GetDevice(context.Background(), e.actors["principal"].device); d.Status != "revoked" {
			t.Fatalf("取り消した端末 = %s(無効のままのはず)", d.Status)
		}
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "取り消しの後の状態")
		revoked(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), "取り消しの後の取り消し")
	})
	t.Run("完了の前に無効化された端末は取り消せない", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		e.clock.advance(time.Hour)
		revoke(t, e, "principal") // 待機中に無効化(本人が手放した・盗まれた端末)
		e.clock.advance(frWait)
		t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
		t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 200, "", "完了")
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "完了の前に無効化された端末の状態")
		revoked(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), "完了の前に無効化された端末の取り消し")
	})
	t.Run("期限を過ぎた完了・ほかの人の完了・復旧で登録された端末", func(t *testing.T) {
		e := frNew(t)
		frComplete(t, e)
		e.actors["new"] = &t17Actor{member: frPrincipal, device: frNewDevice, priv: ed25519.NewKeyFromSeed(bytes.Repeat([]byte{93}, 32))}
		e.clock.advance(time.Hour)
		// 復旧で登録された端末(乗っ取った相手の端末)と、ほかの人の端末は、無効化されたら何もできない
		for _, who := range []string{"new", "other", "approver"} {
			revoke(t, e, who)
			revoked(t, e.do(who, "GET", "/v1/recovery/status", ""), who+" の状態")
			revoked(t, e.do(who, "POST", "/v1/recovery/undo", e.undoBody(who, frRequest, e.acct["principal"])), who+" の取り消し")
		}
		// 30 日を過ぎたら、本人の端末の例外も無くなる
		revoke(t, e, "principal")
		e.clock.advance(store.RecoveryUndoWindow)
		revoked(t, e.do("principal", "GET", "/v1/recovery/status", ""), "期限の後の状態")
		revoked(t, e.do("principal", "POST", "/v1/recovery/undo", e.undoBody("principal", frRequest, e.acct["principal"])), "期限の後の取り消し")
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
