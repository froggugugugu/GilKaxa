package api

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/crypto/nacl/box"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 家族リカバリー(T127。ADR-004 改訂)。時計を注入し、48 時間・停止・失効・承認者だけが始められることを確かめる。

const (
	frAdmin     = "aaaaaaaa-0000-4000-8000-0000000000f0"
	frPrincipal = "aaaaaaaa-0000-4000-8000-0000000000f1"
	frApprover  = "aaaaaaaa-0000-4000-8000-0000000000f2"
	frOther     = "aaaaaaaa-0000-4000-8000-0000000000f3"
	frRequest   = "bbbbbbbb-0000-4000-8000-0000000000f1"
	frNewDevice = "cccccccc-0000-4000-8000-0000000000ff"
	frT0        = int64(1_800_000_000)
	frWait      = 48 * time.Hour
	frWindow    = 7 * 24 * time.Hour
)

type frEnv struct {
	t      *testing.T
	clock  *onbClock
	st     *store.Store
	dbPath string
	h      http.Handler
	secret []byte
	notify int
	events []string // 通知された出来事(requested / completed)の順
	actors map[string]*t17Actor
	acct   map[string]ed25519.PrivateKey // 導入時の account_auth 鍵(今のパスワードを知っている証明に使う)

	// クライアント側の秘密(サーバーへは送らない・送っても封じた形)
	shareSrv []byte
	authPriv ed25519.PrivateKey // K_fr_auth の代わり
	ephemera *ecdh.PrivateKey   // 復旧の QR の一時鍵
}

func (e *frEnv) limits(big Limit) FamilyRecoveryLimits {
	l := FamilyRecoveryLimits{StartApprover: big, AuthFail: big, CollectIP: big, CompleteIP: big, CompleteFail: big}
	if frStartLimit.N != 0 {
		l.StartApprover = frStartLimit
	}
	return l
}

// frStartLimit は、次の frNew が使う要求の開始の回数制限(0 値なら実質なし)。使うテストは終わりに 0 値へ戻す(並行に走らせない)。
var frStartLimit Limit

func frNew(t *testing.T) *frEnv {
	t.Helper()
	ctx := context.Background()
	clock := &onbClock{}
	clock.now.Store(frT0)
	dbPath := filepath.Join(t.TempDir(), "fr.db")
	st, err := store.Open(ctx, dbPath, store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	e := &frEnv{t: t, clock: clock, st: st, dbPath: dbPath, secret: bytes.Repeat([]byte{7}, 32), actors: map[string]*t17Actor{},
		acct: map[string]ed25519.PrivateKey{}}
	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.EnsureMeta(ctx, "ssssssssssssssssssssssssssssssss", "rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr", 2); err != nil {
			return err
		}
		for i, a := range []struct{ name, id, role string }{
			{"admin", frAdmin, "admin"}, {"principal", frPrincipal, "member"}, {"approver", frApprover, "member"}, {"other", frOther, "member"},
		} {
			seed := bytes.Repeat([]byte{byte(40 + i)}, 32)
			priv := ed25519.NewKeyFromSeed(seed)
			dev := fmt.Sprintf("cccccccc-0000-4000-8000-0000000000f%d", i)
			e.actors[a.name] = &t17Actor{member: a.id, device: dev, priv: priv}
			e.acct[a.name] = ed25519.NewKeyFromSeed(bytes.Repeat([]byte{byte(80 + i)}, 32))
			m := store.Member{ID: a.id, DisplayName: a.name, Role: a.role, PersonalPK: bytes.Repeat([]byte{byte(60 + i)}, 32), AccountAuthPK: e.acct[a.name].Public().(ed25519.PublicKey),
				KDFSalt: []byte("OLD-SALT"), KDFParams: "{}", EWrapPersonalSK: []byte("OLD-EWRAP"), RecoveryWrap: []byte("OLD-RECOVERY-WRAP"),
				RecoveryAuthPK: []byte("OLD-RECOVERY-PK"), CreatedAt: 1, Status: "active"}
			if a.role == "admin" {
				m.AdminSignWrap = []byte("OLD-SIGNWRAP")
			}
			if err := q.InsertMember(ctx, m); err != nil {
				return err
			}
			if err := q.InsertDevice(ctx, store.Device{ID: dev, MemberID: a.id, SignPK: priv.Public().(ed25519.PublicKey), Name: a.name, Status: "active"}); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	a := auth.New(auth.Config{Store: st, Clock: clock, RateLimit: 1_000_000})
	ds := service.NewDeviceService(st)
	od := OnboardingDeps{Members: service.NewMemberService(st, clock), Auth: a, Clock: clock}
	big := Limit{N: 1_000_000, Window: time.Minute}
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv", ServerVersion: "0.0.0-test"},
		SyncModule(service.NewSyncService(st), a, nil), AdminStatusModule(ds, a), AdminDevicesModule(ds, a), AdminMembersModule(od), RosterModule(service.NewRosterService(st), a),
		FamilyRecoveryModule(FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(st, clock), Auth: a, Secret: e.secret, Clock: clock,
			Limits: e.limits(big), Notify: func(ev string) { e.notify++; e.events = append(e.events, ev) }}))
	e.shareSrv = bytes.Repeat([]byte("S"), 32)
	e.authPriv = ed25519.NewKeyFromSeed(bytes.Repeat([]byte{91}, 32))
	if e.ephemera, err = ecdh.X25519().NewPrivateKey(bytes.Repeat([]byte{92}, 32)); err != nil {
		t.Fatal(err)
	}
	// 設定と要求の開始には、本人と承認者が名簿に active で載っていることが要る。4 人とも載せた名簿(版 1)を置く
	t121Want(t, e.do("admin", "PUT", "/v1/admin/roster", t121RosterOf(t, st, 1, 7, frAdmin, frPrincipal, frApprover, frOther)), 200, "", "名簿の登録")
	return e
}

// oldAuthPK は導入時の account_auth_pk。
func (e *frEnv) oldAuthPK(actor string) []byte { return e.acct[actor].Public().(ed25519.PublicKey) }

// signConfig は設定の本文に current_auth_sig を足す(actor の端末から、signer の鍵で。本文にすでに有れば何もしない)。
func (e *frEnv) signConfig(actor string, signer ed25519.PrivateKey, body string) string {
	var f struct {
		Version                                              int64
		ApproverID                                           string `json:"approver_member_id"`
		ShareSrv, ApproverShare, FamilyWrap, FamilyAuthPK, S string
	}
	raw := map[string]json.RawMessage{}
	if json.Unmarshal([]byte(body), &raw) != nil || raw["current_auth_sig"] != nil {
		return body
	}
	get := func(k string) string {
		var s string
		_ = json.Unmarshal(raw[k], &s)
		return s
	}
	_ = json.Unmarshal(raw["version"], &f.Version)
	a := e.actors[actor]
	msg := auth.FamilyConfigMessage(a.member, a.device, f.Version, get("approver_member_id"), get("share_srv"), get("approver_share"), get("family_wrap"), get("family_auth_pk"))
	return strings.TrimSuffix(body, "}") + fmt.Sprintf(`,"current_auth_sig":%q}`, b64(ed25519.Sign(signer, msg)))
}

func (e *frEnv) do(actor, method, path, body string) *httptest.ResponseRecorder {
	e.t.Helper()
	a := e.actors[actor]
	// 設定の変更には、今のパスワードを知っている証明が要る(M-1)。テストの本文には、送る人の鍵で足す
	if method == "PUT" && path == "/v1/recovery/config" {
		body = e.signConfig(actor, e.acct[actor], body)
	}
	nonce := make([]byte, 16)
	_, _ = rand.Read(nonce)
	nb := b64(nonce)
	now := e.clock.Now().Unix()
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set(auth.HeaderDevice, a.device)
	req.Header.Set(auth.HeaderTs, fmt.Sprint(now))
	req.Header.Set(auth.HeaderNonce, nb)
	req.Header.Set(auth.HeaderSig, b64(ed25519.Sign(a.priv, auth.Canonical(method, path, []byte(body), now, nb, 2))))
	req.Header.Set(auth.HeaderProto, "2")
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

// anon は署名ヘッダなしの要求(collect / complete)。
func (e *frEnv) anon(path, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest("POST", path, strings.NewReader(body))
	req.Header.Set(auth.HeaderProto, "2")
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

func frB(tag byte, n int) string { return b64(bytes.Repeat([]byte{tag}, n)) }

func (e *frEnv) configBody(version int64, approver string, wrapLen int) string {
	return fmt.Sprintf(`{"version":%d,"approver_member_id":%q,"share_srv":%q,"approver_share":%q,"family_wrap":%q,"family_auth_pk":%q}`,
		version, approver, b64(e.shareSrv), frB('A', recoveryApproverShareLen), frB('W', wrapLen), b64(e.authPriv.Public().(ed25519.PublicKey)))
}

func (e *frEnv) startBody(id, member string) string {
	return fmt.Sprintf(`{"id":%q,"member_id":%q,"ephemeral_pk":%q,"handoff_share":%q}`,
		id, member, b64(e.ephemera.PublicKey().Bytes()), frB('H', recoveryHandoffShareLen))
}

// setup は principal が approver を承認者に設定し、approver が要求を始めるところまで進める。
func (e *frEnv) setup() {
	e.t.Helper()
	t121Want(e.t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
	t121Want(e.t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 201, "", "要求の開始")
}

func frCollectPath(id string) string  { return "/v1/recovery/requests/" + id + "/collect" }
func frCompletePath(id string) string { return "/v1/recovery/requests/" + id + "/complete" }
func frCancelPath(id string) string   { return "/v1/recovery/requests/" + id + "/cancel" }

// completeBody は完了の本文を作る。signer が K_fr_auth(正しい鍵は e.authPriv)。
func (e *frEnv) completeBody(requestID, member string, signer ed25519.PrivateKey, admin bool) string {
	devPK := b64(ed25519.NewKeyFromSeed(bytes.Repeat([]byte{93}, 32)).Public().(ed25519.PublicKey))
	salt, authPK, ewrap := frB('s', 16), frB('k', 32), b64([]byte("NEW-EWRAP-NEW-EWRAP-NEW-EWRAP-NEW-EWRAP-NEW-EWRAP-NEW-EWRAP-NEW-EWRAP-123"))
	adminJSON, adminB64, rwrapLen := "null", "", 72
	if admin {
		adminB64 = frB('g', 72)
		adminJSON, rwrapLen = fmt.Sprintf("%q", adminB64), 104
	}
	rwrap, rpk := frB('r', rwrapLen), frB('p', 32)
	cc := auth.CredentialsCanonical(salt, "argon2id13", 3, 268435456, authPK, ewrap, adminB64)
	sig := ed25519.Sign(signer, auth.FamilyCompleteMessage(member, requestID, frNewDevice, devPK, cc, auth.RecoveryCanonical(rwrap, rpk)))
	return fmt.Sprintf(`{"member_id":%q,"signature":%q,"device":{"id":%q,"name":"新しい iPhone","sign_pk":%q},`+
		`"credentials":{"kdf_salt":%q,"kdf_params":{"alg":"argon2id13","opslimit":3,"memlimit":268435456},"account_auth_pk":%q,"e_wrap_personal_sk":%q,"admin_sign_wrap":%s},`+
		`"recovery":{"recovery_wrap":%q,"recovery_auth_pk":%q}}`,
		member, b64(sig), frNewDevice, devPK, salt, authPK, ewrap, adminJSON, rwrap, rpk)
}

// openServerShare は新しい端末の開き方(ベクタ family_recovery_share の server_seal と同じ): 匿名の封を一時秘密鍵で開き、文脈を確かめる。
// 開く側の box を使うのはテストだけ(サーバーの本体は封じるだけ。TestNoNaClOrLibsodiumInDeps)。
func (e *frEnv) openServerShare(sealed []byte, member, request string) ([]byte, error) {
	var pk, sk [32]byte
	copy(pk[:], e.ephemera.PublicKey().Bytes())
	copy(sk[:], e.ephemera.Bytes())
	pt, ok := box.OpenAnonymous(nil, sealed, &pk, &sk)
	if !ok {
		return nil, errors.New("封が開かない")
	}
	uid := func(u string) []byte {
		var out []byte
		fmt.Sscanf(strings.ReplaceAll(u, "-", ""), "%x", &out)
		return out
	}
	head := append(append([]byte("GKX-FRSRV-v1"), uid(member)...), uid(request)...)
	if !bytes.HasPrefix(pt, head) {
		return nil, errors.New("文脈が合わない")
	}
	return pt[len(head):], nil
}

type frStatus struct {
	Now         int64                 `json:"now"`
	IncomingRaw []recoveryRequestJSON `json:"incoming"`
	Approved    []recoveryRequestJSON `json:"approved"`
	Family      []recoveryPendingJSON `json:"family"`
	Undo        *frUndo               `json:"undo"`
	Undos       []frUndo              `json:"undos"`
}

type frUndo struct {
	RequestID   string `json:"request_id"`
	CompletedAt int64  `json:"completed_at"`
	ExpiresAt   int64  `json:"expires_at"`
	KDFSalt     string `json:"kdf_salt"`
}

// undoIDs は状態の undos の要求 ID(新しい順)。
func (s frStatus) undoIDs() string {
	ids := []string{}
	for _, u := range s.Undos {
		ids = append(ids, u.RequestID)
	}
	return strings.Join(ids, ",")
}

func (e *frEnv) status(actor string) frStatus {
	e.t.Helper()
	rec := e.do(actor, "GET", "/v1/recovery/status", "")
	t121Want(e.t, rec, 200, "", "状態")
	var st frStatus
	t17Decode(e.t, rec, &st)
	return st
}

func (e *frEnv) member(id string) store.Member {
	e.t.Helper()
	m, err := e.st.R.GetMember(context.Background(), id)
	if err != nil {
		e.t.Fatal(err)
	}
	return m
}

func TestFamilyRecoveryConfig(t *testing.T) {
	e := frNew(t)
	rec := e.do("principal", "GET", "/v1/recovery/config", "")
	t121Want(t, rec, 200, "", "未設定")
	if got := strings.TrimSpace(rec.Body.String()); got != `{"config":null,"config_version":0,"approver_for":[]}` {
		t.Fatalf("未設定の応答 = %s", got)
	}
	for name, body := range map[string]string{
		"自分自身が承認者":     e.configBody(1, frPrincipal, 72),
		"版 0":          e.configBody(0, frApprover, 72),
		"封筒の長さが役割と違う":  e.configBody(1, frApprover, 104),
		"封筒の長さが不正":     e.configBody(1, frApprover, 80),
		"断片が無い":        `{"version":1,"approver_member_id":"` + frApprover + `"}`,
		"承認者の ID が不正":  e.configBody(1, "nobody", 72),
		"JSON でない":     `{`,
		"包みの長さが違う(匿名)": strings.Replace(e.configBody(1, frApprover, 72), frB('A', recoveryApproverShareLen), frB('A', 80), 1),
	} {
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", body), 400, "bad_request", name)
	}
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, "aaaaaaaa-0000-4000-8000-00000000dead", 72)), 404, "not_found", "居ない承認者")
	// 管理者の封筒は 104 バイト
	t121Want(t, e.do("admin", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 400, "bad_request", "管理者の封筒が 72")
	t121Want(t, e.do("admin", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 104)), 200, "", "管理者の設定")

	rec = e.do("principal", "PUT", "/v1/recovery/config", e.configBody(3, frApprover, 72))
	t121Want(t, rec, 200, "", "設定")
	var cfg recoveryConfigJSON
	t17Decode(t, rec, &cfg)
	if cfg.MemberID != frPrincipal || cfg.ApproverID != frApprover || cfg.Version != 3 || cfg.CreatedAt != frT0 {
		t.Fatalf("設定 = %+v", cfg)
	}
	// 応答にも一覧にもサーバーの断片は出ない
	for _, actor := range []string{"principal", "approver"} {
		if body := e.do(actor, "GET", "/v1/recovery/config", "").Body.String(); strings.Contains(body, b64(e.shareSrv)) || strings.Contains(body, "share_srv") {
			t.Fatalf("%s: サーバーの断片が応答に出ている: %s", actor, body)
		}
	}
	// 版は今より大きいこと
	for _, v := range []int64{3, 2} {
		rec = e.do("principal", "PUT", "/v1/recovery/config", e.configBody(v, frOther, 72))
		t121Want(t, rec, 409, "recovery_config_version_conflict", "版が進んでいない")
		var c rosterConflictResponse
		t17Decode(t, rec, &c)
		if c.Version != 3 {
			t.Fatalf("今の版 = %d", c.Version)
		}
	}
	// 承認者には、自分宛ての包みが見える(2 人ぶん)。本人には見えない
	var view recoveryConfigViewJSON
	t17Decode(t, e.do("approver", "GET", "/v1/recovery/config", ""), &view)
	if view.Config != nil || len(view.ApproverFor) != 2 || view.ApproverFor[1].MemberID != frPrincipal || view.ApproverFor[1].Version != 3 ||
		view.ApproverFor[1].ApproverShare != frB('A', recoveryApproverShareLen) {
		t.Fatalf("承認者の一覧 = %+v", view)
	}
	// DB には断片の平文が無い(server_secret から導いた鍵で封じてある)
	sh, err := e.st.R.GetRecoveryShare(context.Background(), frPrincipal, frApprover)
	if err != nil || bytes.Contains(sh.ShareSrvEnc, e.shareSrv) || len(sh.ShareSrvEnc) != auth.FamilyShareAtRestLen {
		t.Fatalf("保存された断片 = %x, %v", sh.ShareSrvEnc, err)
	}
	if got, err := auth.OpenFamilyShareAtRest(e.secret, frPrincipal, 3, sh.ShareSrvEnc); err != nil || !bytes.Equal(got, e.shareSrv) {
		t.Fatalf("保存された断片が開かない: %v", err)
	}
	// 設定し直すと承認者が替わり、古い承認者の包みは消える
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(4, frOther, 72)), 200, "", "設定し直し")
	t17Decode(t, e.do("approver", "GET", "/v1/recovery/config", ""), &view)
	if len(view.ApproverFor) != 1 || view.ApproverFor[0].MemberID != frAdmin {
		t.Fatalf("設定し直した後の古い承認者の一覧 = %+v", view.ApproverFor)
	}
	// やめる(冪等)
	for i := 0; i < 2; i++ {
		rec = e.do("principal", "DELETE", "/v1/recovery/config", "")
		t121Want(t, rec, 200, "", "やめる")
		t17Decode(t, rec, &view)
		if view.Config != nil || view.ConfigVersion != 0 {
			t.Fatalf("やめた後 = %+v", view)
		}
	}
	// 認証なしでは読めない
	req := httptest.NewRequest("GET", "/v1/recovery/config", nil)
	req.Header.Set(auth.HeaderProto, "2")
	w := httptest.NewRecorder()
	e.h.ServeHTTP(w, req)
	if w.Code != 401 {
		t.Fatalf("認証なし = %d", w.Code)
	}
}

// 要求を始められるのは承認者の端末だけ。一時公開鍵と包みの形が合わなければ始められない(対面で読んだことまでは確かめられない)。
func TestFamilyRecoveryStartRequiresApproverAndQRProof(t *testing.T) {
	e := frNew(t)
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frPrincipal)), 403, "not_approver", "設定の無い本人")
	t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 72)), 200, "", "設定")
	good := e.startBody(frRequest, frPrincipal)
	for name, body := range map[string]string{
		"一時公開鍵なし":    fmt.Sprintf(`{"id":%q,"member_id":%q,"handoff_share":%q}`, frRequest, frPrincipal, frB('H', recoveryHandoffShareLen)),
		"包みなし":       fmt.Sprintf(`{"id":%q,"member_id":%q,"ephemeral_pk":%q}`, frRequest, frPrincipal, frB('E', 32)),
		"包みの長さが違う":   strings.Replace(good, frB('H', recoveryHandoffShareLen), frB('H', recoveryApproverShareLen), 1),
		"一時公開鍵が短い":   strings.Replace(good, b64(e.ephemera.PublicKey().Bytes()), frB('E', 31), 1),
		"要求 ID が不正":  strings.Replace(good, frRequest, "REQ", 1),
		"本人の ID が不正": strings.Replace(good, frPrincipal, "x", 1),
		"空":          `{}`,
	} {
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", body), 400, "bad_request", name)
	}
	// 承認者でない人(本人・ほかの家族・管理者)は始められない。居ない本人も同じ答え
	for _, actor := range []string{"principal", "other", "admin"} {
		t121Want(t, e.do(actor, "POST", "/v1/recovery/requests", good), 403, "not_approver", actor+" が始める")
	}
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, "aaaaaaaa-0000-4000-8000-00000000dead")), 403, "not_approver", "居ない本人")
	if e.notify != 0 || len(e.status("principal").IncomingRaw) != 0 {
		t.Fatal("拒否された要求が記録・通知された")
	}
	rec := e.do("approver", "POST", "/v1/recovery/requests", good)
	t121Want(t, rec, 201, "", "承認者が始める")
	var r recoveryRequestJSON
	t17Decode(t, rec, &r)
	want := recoveryRequestJSON{ID: frRequest, MemberID: frPrincipal, ApproverID: frApprover, State: "waiting", RequestedAt: frT0,
		AvailableAt: frT0 + int64(frWait/time.Second), ExpiresAt: frT0 + int64((frWait+frWindow)/time.Second), UpdatedAt: frT0}
	if r != want {
		t.Fatalf("要求 = %+v", r)
	}
	if strings.Contains(rec.Body.String(), "ephemeral") || strings.Contains(rec.Body.String(), "share") {
		t.Fatalf("要求の応答に鍵・包みが出ている: %s", rec.Body.String())
	}
	if e.notify != 1 {
		t.Fatalf("通知 = %d 回", e.notify)
	}
	// 同じ本人への要求は同時に 1 件。同じ ID の再送も 409
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 409, "recovery_request_exists", "2 件め")
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", good), 409, "recovery_request_exists", "同じ ID")
	// 家族全員に見える(本人と時刻だけ)。本人・承認者には要求として見える
	for _, actor := range []string{"principal", "approver", "other", "admin"} {
		st := e.status(actor)
		if len(st.Family) != 1 || st.Family[0].MemberID != frPrincipal || st.Family[0].RequestedAt != frT0 || st.Now != frT0 {
			t.Fatalf("%s: family = %+v", actor, st.Family)
		}
		if wantIn, wantAp := actor == "principal", actor == "approver"; (len(st.IncomingRaw) == 1) != wantIn || (len(st.Approved) == 1) != wantAp {
			t.Fatalf("%s: incoming = %d, approved = %d", actor, len(st.IncomingRaw), len(st.Approved))
		}
		var page syncPageResponse
		t17Decode(t, e.do(actor, "GET", "/v1/sync?since=0", ""), &page)
		if len(page.RecoveryPending) != 1 || page.RecoveryPending[0].MemberID != frPrincipal || page.FamilyRecoveredAt != nil {
			t.Fatalf("%s: 同期の recovery_pending = %+v", actor, page.RecoveryPending)
		}
	}
}

// 48 時間より前は断片を渡さない。過ぎたら一時公開鍵宛てに封じて渡す。完了で資格情報と復旧コードが置き換わり、設定が消える。
func TestFamilyRecoveryWaitCollectComplete(t *testing.T) {
	e := frNew(t)
	e.setup()
	notAvail := `{"error":{"code":"recovery_not_available","message":"recovery is not available"}}`
	same := func(what string, rec *httptest.ResponseRecorder) {
		t.Helper()
		if rec.Code != 404 || strings.TrimSpace(rec.Body.String()) != notAvail {
			t.Fatalf("%s: %d %s", what, rec.Code, rec.Body.String())
		}
	}
	unknown := "bbbbbbbb-0000-4000-8000-00000000dead"
	same("直後", e.anon(frCollectPath(frRequest), ""))
	same("無い ID", e.anon(frCollectPath(unknown), ""))
	t121Want(t, e.anon(frCollectPath("x"), ""), 400, "bad_request", "ID の形")
	// 48 時間より前は、正しい署名の完了も通らない
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", "48 時間より前の完了")
	e.clock.advance(frWait - time.Second)
	same("48 時間の 1 秒前", e.anon(frCollectPath(frRequest), ""))
	if st := e.status("principal").IncomingRaw[0].State; st != "waiting" {
		t.Fatalf("状態 = %s", st)
	}
	e.clock.advance(time.Second)
	if st := e.status("principal").IncomingRaw[0].State; st != "ready" {
		t.Fatalf("48 時間後の状態 = %s", st)
	}
	same("48 時間後でも無い ID", e.anon(frCollectPath(unknown), ""))
	rec := e.anon(frCollectPath(frRequest), "")
	t121Want(t, rec, 200, "", "48 時間後の受け取り")
	var got struct {
		MemberID    string `json:"member_id"`
		ApproverID  string `json:"approver_member_id"`
		ApproverPK  string `json:"approver_personal_pk"`
		EphemeralPK string `json:"ephemeral_pk"`
		ServerShare string `json:"server_share"`
		Handoff     string `json:"handoff_share"`
		FamilyWrap  string `json:"family_wrap"`
	}
	t17Decode(t, rec, &got)
	if got.MemberID != frPrincipal || got.ApproverID != frApprover || got.ApproverPK != b64(e.member(frApprover).PersonalPK) ||
		got.EphemeralPK != b64(e.ephemera.PublicKey().Bytes()) || got.Handoff != frB('H', recoveryHandoffShareLen) || got.FamilyWrap != frB('W', 72) {
		t.Fatalf("受け取り = %+v", got)
	}
	// サーバーの断片は封じてあり(平文で出ない)、一時秘密鍵で開く
	if strings.Contains(rec.Body.String(), b64(e.shareSrv)) {
		t.Fatal("サーバーの断片が平文で出ている")
	}
	sealed, _ := base64.StdEncoding.DecodeString(got.ServerShare)
	if len(sealed) != auth.FamilyServerSealLen {
		t.Fatalf("封の長さ = %d", len(sealed))
	}
	if share, err := e.openServerShare(sealed, frPrincipal, frRequest); err != nil || !bytes.Equal(share, e.shareSrv) {
		t.Fatalf("封が開かない: %v", err)
	}
	if _, err := e.openServerShare(sealed, frPrincipal, unknown); err == nil {
		t.Fatal("別の要求の封として開いてしまった")
	}
	// 何度でも受け取れる(封は毎回作り直す)
	rec2 := e.anon(frCollectPath(frRequest), "")
	t121Want(t, rec2, 200, "", "2 度めの受け取り")
	if rec2.Body.String() == rec.Body.String() {
		t.Fatal("封が使い回されている")
	}
	if st := e.status("principal").IncomingRaw[0].State; st != "collected" {
		t.Fatalf("受け取り後の状態 = %s", st)
	}

	// 完了: 署名が違う・本人が違う・要求が違うものは、どれも 401
	wrong := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{1}, 32))
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, wrong, false)), 401, "bad_signature", "鍵が違う")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frOther, e.authPriv, false)), 401, "bad_signature", "本人が違う")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(unknown, frPrincipal, e.authPriv, false)), 401, "bad_signature", "別の要求への署名")
	t121Want(t, e.anon(frCompletePath(unknown), e.completeBody(unknown, frPrincipal, e.authPriv, false)), 401, "bad_signature", "無い要求")
	// 署名の後で本文を差し替える(復旧コードのすり替え)
	body := e.completeBody(frRequest, frPrincipal, e.authPriv, false)
	t121Want(t, e.anon(frCompletePath(frRequest), strings.Replace(body, frB('p', 32), frB('q', 32), 1)), 401, "bad_signature", "復旧コードのすり替え")
	t121Want(t, e.anon(frCompletePath(frRequest), strings.Replace(body, frB('k', 32), frB('q', 32), 1)), 401, "bad_signature", "資格情報のすり替え")
	t121Want(t, e.anon(frCompletePath(frRequest), `{}`), 400, "bad_request", "空の本文")
	// 役割と合わない(member なのに admin_sign_wrap つき)は、署名が正しいときだけ 400
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, true)), 400, "bad_request", "役割と合わない")
	if m := e.member(frPrincipal); !bytes.Equal(m.AccountAuthPK, e.oldAuthPK("principal")) || string(m.RecoveryAuthPK) != "OLD-RECOVERY-PK" {
		t.Fatal("失敗した完了で資格情報が変わった")
	}

	e.clock.advance(time.Hour)
	rec = e.anon(frCompletePath(frRequest), body)
	t121Want(t, rec, 200, "", "完了")
	if !strings.Contains(rec.Body.String(), `"device_id":"`+frNewDevice+`"`) || strings.Contains(rec.Body.String(), "wrap") {
		t.Fatalf("完了の応答 = %s", rec.Body.String())
	}
	m := e.member(frPrincipal)
	if !bytes.Equal(m.AccountAuthPK, bytes.Repeat([]byte{'k'}, 32)) || !bytes.Equal(m.KDFSalt, bytes.Repeat([]byte{'s'}, 16)) ||
		!bytes.HasPrefix(m.EWrapPersonalSK, []byte("NEW-EWRAP")) {
		t.Fatalf("資格情報が置き換わっていない: %+v", m)
	}
	// M1 の recover と違い、復旧コードも置き換える(古いキットを無効にする)
	if !bytes.Equal(m.RecoveryWrap, bytes.Repeat([]byte{'r'}, 72)) || !bytes.Equal(m.RecoveryAuthPK, bytes.Repeat([]byte{'p'}, 32)) {
		t.Fatal("復旧コードが置き換わっていない")
	}
	// 個人の鍵の対は変えない。本人のほかの端末は無効にしない。新しい端末が登録される
	if !bytes.Equal(m.PersonalPK, bytes.Repeat([]byte{61}, 32)) {
		t.Fatal("個人の公開鍵が変わった")
	}
	ctx := context.Background()
	if d, err := e.st.R.GetDevice(ctx, frNewDevice); err != nil || d.MemberID != frPrincipal || d.Status != "active" {
		t.Fatalf("新しい端末 = %+v, %v", d, err)
	}
	if d, err := e.st.R.GetDevice(ctx, e.actors["principal"].device); err != nil || d.Status != "active" {
		t.Fatalf("元の端末 = %+v, %v", d, err)
	}
	// 設定は消える(本人が設定し直すまで未設定)。承認者の一覧からも消える
	var view recoveryConfigViewJSON
	t17Decode(t, e.do("principal", "GET", "/v1/recovery/config", ""), &view)
	if view.Config != nil {
		t.Fatal("完了の後も設定が残っている")
	}
	t17Decode(t, e.do("approver", "GET", "/v1/recovery/config", ""), &view)
	if len(view.ApproverFor) != 0 {
		t.Fatal("完了の後も承認者の包みが残っている")
	}
	st := e.status("principal")
	if len(st.IncomingRaw) != 1 || st.IncomingRaw[0].State != "completed" || len(st.Family) != 0 {
		t.Fatalf("完了後の状態 = %+v", st)
	}
	// 完了は 1 度だけ。断片も 2 度と渡さない
	t121Want(t, e.anon(frCompletePath(frRequest), body), 401, "bad_signature", "2 度めの完了")
	same("完了後の受け取り", e.anon(frCollectPath(frRequest), ""))
	t121Want(t, e.do("principal", "POST", frCancelPath(frRequest), ""), 409, "recovery_request_closed", "完了後の停止")
	// 本人のほかの端末は同期で知る。管理者は status で知る
	doneAt := frT0 + int64((frWait+time.Hour)/time.Second)
	var page syncPageResponse
	t17Decode(t, e.do("principal", "GET", "/v1/sync?since=0", ""), &page)
	if page.FamilyRecoveredAt == nil || *page.FamilyRecoveredAt != doneAt || len(page.RecoveryPending) != 0 {
		t.Fatalf("同期の family_recovered_at = %v", page.FamilyRecoveredAt)
	}
	t17Decode(t, e.do("other", "GET", "/v1/sync?since=0", ""), &page)
	if page.FamilyRecoveredAt != nil {
		t.Fatal("ほかの人の同期に family_recovered_at が出ている")
	}
	var as struct {
		LastFamilyRecovery *struct {
			MemberID string `json:"member_id"`
			DeviceID string `json:"device_id"`
			TS       int64  `json:"ts"`
		} `json:"last_family_recovery"`
		RecoveryRequests []recoveryRequestJSON `json:"recovery_requests"`
	}
	t17Decode(t, e.do("admin", "GET", "/v1/admin/status", ""), &as)
	if as.LastFamilyRecovery == nil || as.LastFamilyRecovery.MemberID != frPrincipal || as.LastFamilyRecovery.DeviceID != frNewDevice ||
		as.LastFamilyRecovery.TS != doneAt || len(as.RecoveryRequests) != 0 {
		t.Fatalf("status = %+v", as)
	}
	// ops_event には ID だけ
	evs, _ := e.st.R.ListOpsEvents(ctx, 0, 100)
	kinds := map[string]string{}
	for _, ev := range evs {
		kinds[ev.Kind] = ev.Detail
	}
	if kinds["member_family_recovered"] != "member_id="+frPrincipal+" device_id="+frNewDevice ||
		kinds["family_recovery_requested"] != "member_id="+frPrincipal+" approver_id="+frApprover {
		t.Fatalf("ops_event = %v", kinds)
	}
}

// 停止の後は、48 時間を過ぎても断片を渡さない・完了もできない。止められるのは本人・承認者・管理者(関係ない家族は止められない)。
func TestFamilyRecoveryCancel(t *testing.T) {
	for _, by := range []string{"principal", "approver", "admin"} {
		t.Run(by, func(t *testing.T) {
			e := frNew(t)
			e.setup()
			t121Want(t, e.do("other", "POST", frCancelPath(frRequest), ""), 404, "not_found", "関係ない人の停止")
			t121Want(t, e.do(by, "POST", frCancelPath("bbbbbbbb-0000-4000-8000-00000000dead"), ""), 404, "not_found", "無い要求")
			t121Want(t, e.do(by, "POST", frCancelPath("x"), ""), 400, "bad_request", "ID の形")
			e.clock.advance(time.Hour)
			for i := 0; i < 2; i++ { // 冪等
				rec := e.do(by, "POST", frCancelPath(frRequest), "")
				t121Want(t, rec, 200, "", "停止")
				var r recoveryRequestJSON
				t17Decode(t, rec, &r)
				if r.State != "cancelled" || r.UpdatedAt != frT0+3600 {
					t.Fatalf("停止後 = %+v", r)
				}
			}
			if r, _ := e.st.R.GetRecoveryRequest(context.Background(), frRequest); r.UpdatedByDevice == nil || *r.UpdatedByDevice != e.actors[by].device {
				t.Fatalf("止めた端末 = %v", r.UpdatedByDevice)
			}
			e.clock.advance(frWait)
			if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 || t17Code(t, rec) != "recovery_not_available" {
				t.Fatalf("停止後の受け取り = %d %s", rec.Code, rec.Body.String())
			}
			t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", "停止後の完了")
			if st := e.status("other"); len(st.Family) != 0 {
				t.Fatalf("停止後も家族に見えている: %+v", st.Family)
			}
			// 停止の後は、新しい要求を始められる
			t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 201, "", "停止後の新しい要求")
		})
	}
	// 受け取られた後でも止められる(完了を止める)
	e := frNew(t)
	e.setup()
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	rec := e.do("principal", "POST", frCancelPath(frRequest), "")
	t121Want(t, rec, 200, "", "受け取り後の停止")
	var stopped recoveryRequestJSON
	t17Decode(t, rec, &stopped)
	if stopped.CollectedAt == nil || *stopped.CollectedAt != frT0+int64(frWait/time.Second) {
		t.Fatalf("停止した後も、断片を渡した時刻は残す: %+v", stopped)
	}
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", "停止後の完了")
	if !bytes.Equal(e.member(frPrincipal).AccountAuthPK, e.oldAuthPK("principal")) {
		t.Fatal("停止した要求で資格情報が変わった")
	}
	// 断片が渡った後の停止は、設定も消す(同じ RS で次の要求を狙わせない)。本人が設定し直すまで、要求は始められない
	if _, err := e.st.R.GetRecoveryConfig(context.Background(), frPrincipal); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("受け取り後に止めたのに設定が残っている: %v", err)
	}
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 403, "not_approver", "設定が消えた後の要求")
}

// 待機が明けてから 7 日で失効する。設定のやり直し・設定をやめる・家族の削除でも失効する。
func TestFamilyRecoveryExpiry(t *testing.T) {
	collectGone := func(t *testing.T, e *frEnv, what string) {
		t.Helper()
		if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 || t17Code(t, rec) != "recovery_not_available" {
			t.Fatalf("%s: 受け取り = %d %s", what, rec.Code, rec.Body.String())
		}
		t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 401, "bad_signature", what+": 完了")
	}
	t.Run("7 日", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		e.clock.advance(frWait + frWindow - time.Second)
		t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "失効の 1 秒前")
		e.clock.advance(time.Second)
		collectGone(t, e, "失効")
		if st := e.status("principal"); st.IncomingRaw[0].State != "expired" || len(st.Family) != 0 {
			t.Fatalf("失効後 = %+v", st)
		}
		t121Want(t, e.do("principal", "POST", frCancelPath(frRequest), ""), 409, "recovery_request_closed", "失効後の停止")
		// 断片が渡ったまま失効したので、次の開始の前の片付けで設定が消える(片付けは開始が断られても残る)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 403, "not_approver", "受け取り済みで失効した後の要求")
		r, err := e.st.R.GetRecoveryRequest(context.Background(), frRequest)
		if err != nil || r.State != store.RecoveryExpired || r.EphemeralPK != nil || r.HandoffShare != nil || r.CollectedAt == nil {
			t.Fatalf("失効の片付け = %+v %v", r, err)
		}
	})
	t.Run("7 日(受け取りなし)", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		e.clock.advance(frWait + frWindow)
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 201, "", "失効後の新しい要求")
		if _, err := e.st.R.GetRecoveryConfig(context.Background(), frPrincipal); err != nil {
			t.Fatalf("断片を渡していない失効で設定が消えた: %v", err)
		}
	})
	t.Run("設定し直し", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		t121Want(t, e.do("principal", "PUT", "/v1/recovery/config", e.configBody(2, frApprover, 72)), 200, "", "設定し直し")
		e.clock.advance(frWait)
		collectGone(t, e, "設定し直し")
	})
	t.Run("設定をやめる", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		t121Want(t, e.do("principal", "DELETE", "/v1/recovery/config", ""), 200, "", "やめる")
		e.clock.advance(frWait)
		collectGone(t, e, "やめる")
		t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 403, "not_approver", "やめた後の要求")
	})
	disable := func(e *frEnv, member string, remaining ...string) {
		t.Helper()
		body := fmt.Sprintf(`{"roster":%s}`, t121RosterOf(t, e.st, 2, 1, append(remaining, member+":disabled")...))
		t121Want(t, e.do("admin", "POST", "/v1/admin/members/"+member+"/disable", body), 200, "", "家族の削除")
	}
	t.Run("承認者が家族から外れる", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		disable(e, frApprover, frAdmin, frPrincipal, frOther)
		e.clock.advance(frWait)
		collectGone(t, e, "承認者の削除")
		var view recoveryConfigViewJSON
		t17Decode(t, e.do("principal", "GET", "/v1/recovery/config", ""), &view)
		if view.Config != nil {
			t.Fatal("承認者が外れたのに設定が残っている")
		}
	})
	t.Run("本人が家族から外れる", func(t *testing.T) {
		e := frNew(t)
		e.setup()
		// 本人は、ほかの人(other)の承認者でもある
		t121Want(t, e.do("other", "PUT", "/v1/recovery/config", e.configBody(1, frPrincipal, 72)), 200, "", "other の設定")
		disable(e, frPrincipal, frAdmin, frApprover, frOther)
		e.clock.advance(frWait)
		collectGone(t, e, "本人の削除")
		ctx := context.Background()
		if _, err := e.st.R.GetRecoveryConfig(ctx, frPrincipal); err == nil {
			t.Fatal("外れた本人の設定が残っている")
		}
		if _, err := e.st.R.GetRecoveryConfig(ctx, frOther); err == nil {
			t.Fatal("外れた人を承認者にした設定が残っている")
		}
	})
}

// protocol/vectors/family_recovery_state.json の全件を、実際の API でたどる(Kotlin 側と同じ期待値)。
func TestFamilyRecoveryStateVectors(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/vectors/family_recovery_state.json")
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				StoredState string `json:"stored_state"`
				RequestedAt int64  `json:"requested_at"`
				Now         int64  `json:"now"`
				Action      string `json:"action"`
			} `json:"input"`
			Expected struct {
				EffectiveState string `json:"effective_state"`
				Allowed        bool   `json:"allowed"`
				NextState      string `json:"next_state"`
				Error          string `json:"error"`
				ConfigRemoved  bool   `json:"config_removed"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	if len(doc.Vectors) < 30 {
		t.Fatalf("ベクタが %d 件しかない", len(doc.Vectors))
	}
	ctx := context.Background()
	for _, v := range doc.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			e := frNew(t)
			e.clock.now.Store(v.Input.RequestedAt)
			e.setup()
			if v.Input.StoredState != store.RecoveryWaiting {
				if err := e.st.Update(ctx, func(q *store.Queries) error {
					if v.Input.StoredState == store.RecoveryCollected {
						return q.MarkRecoveryCollected(ctx, frRequest)
					}
					return q.EndRecoveryRequest(ctx, frRequest, v.Input.StoredState, nil)
				}); err != nil {
					t.Fatal(err)
				}
			}
			// 時計が承認より前に戻る場合、端末署名の時刻もその時計に合わせる(認証の窓はサーバーの時計で見る)
			e.clock.now.Store(v.Input.Now)
			if got := service.RecoveryEffectiveState(store.RecoveryRequest{State: v.Input.StoredState, RequestedAt: v.Input.RequestedAt}, v.Input.Now); got != v.Expected.EffectiveState {
				t.Fatalf("effective_state = %s(期待 %s)", got, v.Expected.EffectiveState)
			}
			if got := e.status("principal").IncomingRaw[0].State; got != v.Expected.EffectiveState {
				t.Fatalf("API の状態 = %s(期待 %s)", got, v.Expected.EffectiveState)
			}
			var rec *httptest.ResponseRecorder
			okStatus := 200
			switch v.Input.Action {
			case "view":
				rec = e.do("principal", "GET", "/v1/recovery/status", "")
			case "collect":
				rec = e.anon(frCollectPath(frRequest), "")
			case "complete":
				rec = e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false))
			case "cancel":
				rec = e.do("principal", "POST", frCancelPath(frRequest), "")
			case "start":
				rec, okStatus = e.do("approver", "POST", "/v1/recovery/requests", e.startBody("bbbbbbbb-0000-4000-8000-0000000000f2", frPrincipal)), 201
			default:
				t.Fatalf("未知の action %q", v.Input.Action)
			}
			if v.Expected.Allowed {
				if rec.Code != okStatus {
					t.Fatalf("status = %d(期待 %d): %s", rec.Code, okStatus, rec.Body.String())
				}
			} else if got := t17Code(t, rec); got != v.Expected.Error || rec.Code < 400 {
				t.Fatalf("エラー = %d %q(期待 %q)", rec.Code, got, v.Expected.Error)
			}
			r, err := e.st.R.GetRecoveryRequest(ctx, frRequest)
			if err != nil || r.State != v.Expected.NextState {
				t.Fatalf("保存された状態 = %q(期待 %q)%v", r.State, v.Expected.NextState, err)
			}
			// 設定が消えるのは、完了・断片が渡った後の停止・断片が渡ったまま失効した要求の片付けだけ
			_, err = e.st.R.GetRecoveryConfig(ctx, frPrincipal)
			if removed := errors.Is(err, store.ErrNotFound); removed != v.Expected.ConfigRemoved || (err != nil && !removed) {
				t.Fatalf("設定が消えたか = %v(期待 %v)%v", removed, v.Expected.ConfigRemoved, err)
			}
			// 終わった要求には、一時公開鍵と承認者の包みを残さない
			if ended := r.State != store.RecoveryWaiting && r.State != store.RecoveryCollected; ended != (r.EphemeralPK == nil) || ended != (r.HandoffShare == nil) {
				t.Fatalf("終わった要求の材料: state=%s epk=%v handoff=%v", r.State, r.EphemeralPK != nil, r.HandoffShare != nil)
			}
		})
	}
}

// collect と complete はレート制限つき(認証なしの口。recover と同じ強さ)。
func TestFamilyRecoveryRateLimits(t *testing.T) {
	e := frNew(t)
	a := auth.New(auth.Config{Store: e.st, Clock: e.clock, RateLimit: 1_000_000})
	e.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv"},
		FamilyRecoveryModule(FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(e.st, e.clock), Auth: a, Secret: e.secret, Clock: e.clock}))
	e.setup()
	for i := 0; i < 10; i++ {
		if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 {
			t.Fatalf("collect %d = %d", i, rec.Code)
		}
	}
	rec := e.anon(frCollectPath(frRequest), "")
	if rec.Code != 429 || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("collect 11 回め = %d", rec.Code)
	}
	// complete: 要求単位で失敗 5 回まで。その後は正しい署名でも 429
	e.clock.advance(frWait)
	wrong := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{1}, 32))
	for i := 0; i < 5; i++ {
		t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, wrong, false)), 401, "bad_signature", "失敗")
	}
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 429, "rate_limited", "失敗の上限の後")
	if !bytes.Equal(e.member(frPrincipal).AccountAuthPK, e.oldAuthPK("principal")) {
		t.Fatal("制限中に完了した")
	}
	e.clock.advance(time.Hour)
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frPrincipal, e.authPriv, false)), 200, "", "窓が明けた後")
}

// 管理者の完了は admin_sign_wrap と 104 バイトの復旧コードが要る。
func TestFamilyRecoveryAdminComplete(t *testing.T) {
	e := frNew(t)
	t121Want(t, e.do("admin", "PUT", "/v1/recovery/config", e.configBody(1, frApprover, 104)), 200, "", "管理者の設定")
	t121Want(t, e.do("approver", "POST", "/v1/recovery/requests", e.startBody(frRequest, frAdmin)), 201, "", "要求")
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frAdmin, e.authPriv, false)), 400, "bad_request", "admin_sign_wrap なし")
	t121Want(t, e.anon(frCompletePath(frRequest), e.completeBody(frRequest, frAdmin, e.authPriv, true)), 200, "", "管理者の完了")
	m := e.member(frAdmin)
	if !bytes.Equal(m.AdminSignWrap, bytes.Repeat([]byte{'g'}, 72)) || len(m.RecoveryWrap) != 104 {
		t.Fatalf("管理者の資格情報 = %+v", m)
	}
}

// サーバーの復元で、進行中の要求はすべて失効する(ADR-004 改訂 F-6)。server_secret が変わった断片は渡せない。
func TestFamilyRecoveryRestoreAndSecret(t *testing.T) {
	e := frNew(t)
	e.setup()
	ctx := context.Background()
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		return q.MarkRestored(ctx, "nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn", 0, e.clock.Now().Unix())
	}); err != nil {
		t.Fatal(err)
	}
	e.clock.advance(frWait)
	if rec := e.anon(frCollectPath(frRequest), ""); rec.Code != 404 {
		t.Fatalf("復元後の受け取り = %d", rec.Code)
	}
	if r, _ := e.st.R.GetRecoveryRequest(ctx, frRequest); r.State != store.RecoveryExpired {
		t.Fatalf("復元後の状態 = %s", r.State)
	}
	// 別の server_secret では断片が開かない → 渡さない(理由は区別しない)
	e2 := frNew(t)
	e2.setup()
	e2.clock.advance(frWait)
	a := auth.New(auth.Config{Store: e2.st, Clock: e2.clock, RateLimit: 1_000_000})
	e2.h = NewRouter(Deps{Proto: 2, MinProto: 1, ServerID: "srv"},
		FamilyRecoveryModule(FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(e2.st, e2.clock), Auth: a, Secret: bytes.Repeat([]byte{8}, 32), Clock: e2.clock}))
	if rec := e2.anon(frCollectPath(frRequest), ""); rec.Code != 404 || t17Code(t, rec) != "recovery_not_available" {
		t.Fatalf("別の秘密での受け取り = %d %s", rec.Code, rec.Body.String())
	}
}

// DB のファイルに、サーバーの断片の平文が無い(DB だけが漏れても断片は出ない)。
func TestFamilyRecoveryShareNotInDBFile(t *testing.T) {
	e := frNew(t)
	e.shareSrv = []byte("PLAINTEXT-SERVER-SHARE-0123456789")[:32]
	e.setup()
	e.clock.advance(frWait)
	t121Want(t, e.anon(frCollectPath(frRequest), ""), 200, "", "受け取り")
	if err := e.st.Close(); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"fr.db", "fr.db-wal"} {
		raw, err := os.ReadFile(filepath.Join(filepath.Dir(e.dbPath), name))
		if err != nil {
			continue // WAL は閉じると消える
		}
		if bytes.Contains(raw, e.shareSrv) || bytes.Contains(raw, []byte(b64(e.shareSrv))) {
			t.Fatalf("%s にサーバーの断片の平文がある", name)
		}
	}
}
