package api

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 家族リカバリーのセキュリティ監査(2026-12-25)で直した点のテスト。

const frRequest2 = "bbbbbbbb-0000-4000-8000-0000000000f2"

// H-2: collect の応答に、管理者が署名した名簿をそのまま含める(新しい端末が、承認者と本人の公開鍵を確かめる材料)。
func TestAuditFamilyCollectCarriesRoster(t *testing.T) {
	e := frNew(t)
	e.setup()
	e.clock.advance(frWait)
	var got struct {
		Roster *rosterJSON `json:"roster"`
	}
	rec := e.anon(frCollectPath(frRequest), "")
	t121Want(t, rec, 200, "", "受け取り(frNew が置いた版 1 の名簿)")
	t17Decode(t, rec, &got)
	if got.Roster == nil || got.Roster.Version != 1 {
		t.Fatalf("roster = %+v", got.Roster)
	}
	// 名簿が新しくなれば、受け取りには今の版が入る
	body := t121RosterOf(t, e.st, 2, 7, frAdmin, frPrincipal, frApprover, frOther)
	t121Want(t, e.do("admin", "PUT", "/v1/admin/roster", body), 200, "", "名簿の更新")
	rec = e.anon(frCollectPath(frRequest), "")
	t121Want(t, rec, 200, "", "受け取り")
	t17Decode(t, rec, &got)
	if got.Roster == nil || got.Roster.Version != 2 || len(got.Roster.Members) != 4 || got.Roster.Sig == "" {
		t.Fatalf("roster = %+v", got.Roster)
	}
	seen := map[string]string{}
	for _, m := range got.Roster.Members {
		seen[m.MemberID] = m.PersonalPK
	}
	if seen[frApprover] != b64(e.member(frApprover).PersonalPK) || seen[frPrincipal] != b64(e.member(frPrincipal).PersonalPK) {
		t.Fatalf("名簿の公開鍵 = %v", seen)
	}
}

// M-2: 承認者の端末を無効にすると、その端末が始めた進行中の要求は失効する(別の端末が始めた要求は残る)。
func TestAuditFamilyRevokeExpiresRequestsStartedByDevice(t *testing.T) {
	ctx := context.Background()
	e := frNew(t)
	e.setup()
	r, err := e.st.R.GetRecoveryRequest(ctx, frRequest)
	if err != nil || r.StartedByDevice != e.actors["approver"].device {
		t.Fatalf("始めた端末 = %q %v", r.StartedByDevice, err)
	}
	// 関係ない端末の無効化では失効しない
	t121Want(t, e.do("admin", "POST", "/v1/admin/devices/"+e.actors["other"].device+"/revoke", ""), 200, "", "別の端末の無効化")
	if r, _ = e.st.R.GetRecoveryRequest(ctx, frRequest); r.State != store.RecoveryWaiting {
		t.Fatalf("関係ない端末の無効化で状態が変わった: %s", r.State)
	}
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	t121Want(t, e.do("admin", "POST", "/v1/admin/devices/"+e.actors["approver"].device+"/revoke", ""), 200, "", "始めた端末の無効化")
	r, err = e.st.R.GetRecoveryRequest(ctx, frRequest)
	if err != nil || r.State != store.RecoveryExpired || r.EphemeralPK != nil || r.HandoffShare != nil {
		t.Fatalf("無効化の後 = %+v %v", r, err)
	}
	if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 {
		t.Fatalf("無効化の後の受け取り = %d", rec.Code)
	}
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", "無効化の後の完了")
	// 断片は渡っていたので、設定も消える
	if _, err := e.st.R.GetRecoveryConfig(ctx, frPrincipal); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("設定が残っている: %v", err)
	}
}

// M-4: 断片を初めて渡した時刻を残し(2 度めでは変えない)、status に出す。初回だけ ops_event に記録する。
func TestAuditFamilyCollectedAtAndOpsEvent(t *testing.T) {
	e := frNew(t)
	e.setup()
	if st := e.status("principal"); st.IncomingRaw[0].CollectedAt != nil {
		t.Fatalf("渡す前の collected_at = %v", *st.IncomingRaw[0].CollectedAt)
	}
	e.clock.advance(frWait)
	first := e.clock.now.Load()
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	e.clock.advance(time.Hour)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "2 度めの受け取り")
	for _, who := range []string{"principal", "approver"} {
		st := e.status(who)
		rs := st.IncomingRaw
		if who == "approver" {
			rs = st.Approved
		}
		if len(rs) != 1 || rs[0].CollectedAt == nil || *rs[0].CollectedAt != first {
			t.Fatalf("%s: collected_at = %+v(期待 %d)", who, rs, first)
		}
	}
	evs, _ := e.st.R.ListOpsEvents(context.Background(), 0, 100)
	n := 0
	for _, ev := range evs {
		if ev.Kind == service.OpsFamilyRecoveryCollected {
			n++
			if ev.Detail != "member_id="+frPrincipal+" request_id="+frRequest {
				t.Fatalf("ops_event の detail = %q", ev.Detail)
			}
		}
	}
	if n != 1 {
		t.Fatalf("family_recovery_collected が %d 件(初回の 1 件だけのはず)", n)
	}
}

// L-2: 開始と完了のそれぞれで通知する(停止・受け取りでは通知しない)。
func TestAuditFamilyNotifiesStartAndComplete(t *testing.T) {
	e := frNew(t)
	e.setup()
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 200, "", "完了")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", "2 度めの完了")
	if len(e.events) != 2 || e.events[0] != FamilyRecoveryRequested || e.events[1] != FamilyRecoveryCompleted {
		t.Fatalf("通知 = %v", e.events)
	}
}

// L-3: 要求の開始は承認者ごとに回数を制限する(始めて止めてを繰り返す嫌がらせを抑える)。ほかの人の回数には数えない。
func TestAuditFamilyStartRateLimitPerApprover(t *testing.T) {
	frStartLimit = Limit{N: 2, Window: time.Hour}
	defer func() { frStartLimit = Limit{} }()
	e := frNew(t)
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
	for i := 0; i < 2; i++ {
		id := fmt.Sprintf("bbbbbbbb-0000-4000-8000-00000000010%d", i)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(id, frPrincipal)), 201, "", "開始")
		t121Want(t, e.do("approver", "POST", frCancelPath(id), ""), 200, "", "停止")
	}
	rec := e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frPrincipal))
	if rec.Code != 429 || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("3 回めの開始 = %d %s", rec.Code, rec.Body.String())
	}
	// 承認者ではない人の試みは、承認者の回数に数えない(403 のまま)
	t121Want(t, e.do("other", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frPrincipal)), 403, "not_approver", "ほかの人")
	e.clock.advance(time.Hour + time.Second)
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frPrincipal)), 201, "", "窓が明けた後")
}

// L-4: 位数の小さい一時公開鍵(共有値がすべて 0 になり、封が誰にでも開く)は、要求を始めるときに断る。
func TestAuditFamilyStartRejectsLowOrderEphemeralKey(t *testing.T) {
	e := frNew(t)
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
	one := make([]byte, 32)
	one[0] = 1
	lowOrder, _ := hex.DecodeString("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800") // 位数 8 の点(RFC 7748 §6.1 の注意の対象)
	for name, pk := range map[string][]byte{"すべて 0": make([]byte, 32), "1": one, "位数 8": lowOrder} {
		if auth.ValidFamilyEphemeralPK(pk) {
			t.Fatalf("%s: 位数の小さい点を受け入れた", name)
		}
		body := fmt.Sprintf(`{"id":%q,"member_id":%q,"ephemeral_pk":%q,"handoff_share":%q}`, frRequest, frPrincipal, b64(pk), frB('H', recoveryHandoffShareLen))
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", body), 400, "bad_request", name)
	}
	if !auth.ValidFamilyEphemeralPK(e.ephemera.PublicKey().Bytes()) || auth.ValidFamilyEphemeralPK(make([]byte, 31)) {
		t.Fatal("ふつうの鍵・長さの違う鍵の判定が違う")
	}
	if e.notify != 0 {
		t.Fatal("断った要求を通知した")
	}
}

// L-4: 封を作れなかったとき(server_secret が変わった)は、要求を collected にしない・記録もしない。
func TestAuditFamilyCollectNotMarkedWhenSealFails(t *testing.T) {
	e := frNew(t)
	e.setup()
	e.clock.advance(frWait)
	for i := range e.secret { // ハンドラが持つ秘密と同じ配列を書き換える(秘密の取り違えの再現)
		e.secret[i] ^= 0xff
	}
	if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 || t17Code(t, rec) != "recovery_not_available" {
		t.Fatalf("開けない断片の受け取り = %d %s", rec.Code, rec.Body.String())
	}
	r, err := e.st.R.GetRecoveryRequest(context.Background(), frRequest)
	if err != nil || r.State != store.RecoveryWaiting || r.CollectedAt != nil {
		t.Fatalf("封に失敗したのに状態が進んだ: %+v %v", r, err)
	}
}

// L-7: 終わった要求の行は保持期間の後に消える(進行中の要求は消えない)。定期の掃除は、時間で失効した要求も片付ける。
func TestAuditFamilyPurgeRemovesEndedRequests(t *testing.T) {
	ctx := context.Background()
	e := frNew(t)
	e.setup()
	t121Want(t, e.do("principal", "POST", frCancelPath(frRequest), ""), 200, "", "停止")
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest2, frPrincipal)), 201, "", "次の要求")
	run := func() ops.PurgeResult {
		t.Helper()
		res, err := ops.RunPurge(ctx, e.st, e.clock, ops.PurgeConfig{})
		if err != nil {
			t.Fatal(err)
		}
		return res
	}
	e.clock.advance(ops.DefaultRecoveryRequestRetention)
	if res := run(); res.RecoveryPurged != 0 || res.RecoveryExpired != 1 {
		t.Fatalf("保持期間ちょうど: %+v(2 つめの要求が時間で失効するだけのはず)", res)
	}
	if r, err := e.st.R.GetRecoveryRequest(ctx, frRequest2); err != nil || r.State != store.RecoveryExpired || r.EphemeralPK != nil {
		t.Fatalf("時間で失効した要求 = %+v %v", r, err)
	}
	e.clock.advance(time.Second)
	if res := run(); res.RecoveryPurged != 1 {
		t.Fatalf("保持期間の後: %+v", res)
	}
	if _, err := e.st.R.GetRecoveryRequest(ctx, frRequest); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("止めた要求が残っている: %v", err)
	}
	if _, err := e.st.R.GetRecoveryRequest(ctx, frRequest2); err != nil {
		t.Fatalf("失効して間もない要求まで消えた: %v", err)
	}
}

// I-3: 認証なしで届く complete の本文の解析は、どんな入力でも panic せず、受理した値は仕様の形だけ。
func FuzzParseCompleteRecovery(f *testing.F) {
	f.Add([]byte(`{}`))
	f.Add([]byte(`{"member_id":"aaaaaaaa-0000-4000-8000-0000000000f1","signature":"","device":{"id":"x","name":"","sign_pk":""},"credentials":null,"recovery":null}`))
	f.Add([]byte(`{"member_id":1,"device":[],"credentials":{"kdf_params":{"alg":"argon2id13","opslimit":-1}},"recovery":{"recovery_wrap":"!!"}}`))
	f.Add([]byte("\x00\xff{"))
	f.Fuzz(func(t *testing.T, body []byte) {
		p, ok := ParseCompleteRecovery(body)
		if !ok {
			return
		}
		if !auth.IsLowerUUID(p.MemberID) || !auth.IsLowerUUID(p.DeviceID) || len(p.Signature) != 64 || len(p.DeviceSignPK) != 32 ||
			len(p.Credentials.KDFSalt) != 16 || len(p.Credentials.AccountAuthPK) != 32 || len(p.Credentials.EWrap) == 0 ||
			p.Credentials.KDFParams.Alg != "argon2id13" || len(p.Recovery.RecoveryAuthPK) != 32 ||
			(len(p.Recovery.RecoveryWrap) != recoveryWrapMemberLen && len(p.Recovery.RecoveryWrap) != recoveryWrapAdminLen) ||
			p.CredsCanonical == "" || p.RecCanonical == "" || b64(p.DeviceSignPK) != p.DeviceSignPKB64 {
			t.Fatalf("受理した値が仕様の形でない: %+v", p)
		}
	})
}
