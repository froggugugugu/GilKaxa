package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// t16Env は T16(新端末登録・復旧・資格情報の変更)と T18 を含むルーターのテスト環境。
type t16Env struct {
	*onbEnv
	secret []byte
}

func newT16Env(t *testing.T, lim AuthLimits) *t16Env {
	t.Helper()
	clock := &onbClock{}
	clock.now.Store(1_800_000_000)
	st, err := store.Open(context.Background(), filepath.Join(t.TempDir(), "gk.db"), store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	if err := st.Update(context.Background(), func(q *store.Queries) error {
		return q.EnsureMeta(context.Background(), "ssssssssssssssssssssssssssssssss", "rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr", 1)
	}); err != nil {
		t.Fatal(err)
	}
	a := auth.New(auth.Config{Store: st, Clock: clock})
	od := OnboardingDeps{
		Members: service.NewMemberService(st, clock), Invites: service.NewInviteService(st, clock, rand.Reader),
		Auth: a, Clock: clock, RedeemLimiter: auth.NewRateLimiter(1000, time.Minute, clock),
	}
	secret := bytes.Repeat([]byte{7}, 32)
	ed := EnrollDeps{Enroll: service.NewEnrollService(st, clock), Auth: a, Secret: secret, Clock: clock, Limits: lim}
	ds := service.NewDeviceService(st)
	h := NewRouter(Deps{Proto: 1, MinProto: 1}, InvitesModule(od), AdminMembersModule(od), AdminDevicesModule(ds, a), AdminStatusModule(ds, a),
		AuthEnrollModule(ed), MeModule(ed))
	return &t16Env{onbEnv: &onbEnv{t: t, clock: clock, st: st, h: h}, secret: secret}
}

// bigLimits はレート制限の検証以外のテストで邪魔にならない値。
var bigLimits = AuthLimits{
	ChallengeIP: Limit{N: 10000}, ChallengeMember: Limit{N: 10000}, EnrollIP: Limit{N: 10000}, EnrollFail: Limit{N: 10000},
	RecoveryChallengeIP: Limit{N: 10000}, RecoveryChallengeMember: Limit{N: 10000}, RecoverIP: Limit{N: 10000}, RecoverFail: Limit{N: 10000},
	CredChangeFail: Limit{N: 10000},
}

// t16Member は実際の鍵を持つメンバー(account_auth と recovery_auth を本物の Ed25519 にしてある)。
type t16Member struct {
	*onbActor
	admin    bool
	authPriv ed25519.PrivateKey // 現在の account_auth(旧 AK 由来の鍵に当たる)
	recPriv  ed25519.PrivateKey // recovery_auth(K_rc_auth に当たる)
	devPub   ed25519.PublicKey
}

func (e *t16Env) keyedActor(admin bool) *t16Member {
	apub, apriv, _ := ed25519.GenerateKey(rand.Reader)
	rpub, rpriv, _ := ed25519.GenerateKey(rand.Reader)
	a := e.newActor(admin)
	a.body["account_auth_pk"] = base64.StdEncoding.EncodeToString(apub)
	a.body["recovery_auth_pk"] = base64.StdEncoding.EncodeToString(rpub)
	return &t16Member{onbActor: a, admin: admin, authPriv: apriv, recPriv: rpriv, devPub: a.priv.Public().(ed25519.PublicKey)}
}

func (e *t16Env) newAdmin() *t16Member {
	e.t.Helper()
	tok, issued, err := ops.IssueBootstrapInvite(context.Background(), e.st, e.clock.Now(), rand.Reader)
	if err != nil || !issued {
		e.t.Fatalf("bootstrap: %v %v", issued, err)
	}
	m := e.keyedActor(true)
	wantStatus(e.t, e.redeem(m.onbActor, tok, onbReq{}), 201, "")
	return m
}

// newMember は管理者の招待で登録し、承認まで済ませる。
func (e *t16Env) newMember(admin *t16Member) *t16Member {
	e.t.Helper()
	m := e.keyedActor(false)
	wantStatus(e.t, e.redeem(m.onbActor, e.memberInvite(admin.onbActor), onbReq{}), 201, "")
	wantStatus(e.t, e.signed(admin.onbActor, "/v1/admin/members/"+m.memberID+"/approve", map[string]string{"approval_sig": rb64(64)}), 200, "")
	return m
}

func (e *t16Env) post(path string, body any, remote string) *httptest.ResponseRecorder {
	e.t.Helper()
	b, _ := json.Marshal(body)
	req := httptest.NewRequest("POST", path, bytes.NewReader(b))
	req.Header.Set("X-GK-Proto", "1")
	if remote != "" {
		req.RemoteAddr = remote
	}
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

func b64s(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

func (e *t16Env) challenge(memberID string) map[string]any {
	e.t.Helper()
	rec := e.post("/v1/auth/challenge", map[string]string{"member_id": memberID}, "")
	wantStatus(e.t, rec, 200, "")
	return decodeMap(e.t, rec)
}

func (e *t16Env) recoveryChallenge(memberID string) map[string]any {
	e.t.Helper()
	rec := e.post("/v1/auth/recovery-challenge", map[string]string{"member_id": memberID}, "")
	wantStatus(e.t, rec, 200, "")
	return decodeMap(e.t, rec)
}

type newDev struct {
	id   string
	pub  ed25519.PublicKey
	priv ed25519.PrivateKey
}

func (e *t16Env) newDev() newDev {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	return newDev{id: uuidV4(e.t), pub: pub, priv: priv}
}

func (d newDev) info() map[string]any {
	return map[string]any{"id": d.id, "sign_pk": b64s(d.pub), "name": "新しい端末"}
}

// enrollBody は account_auth 署名つきの enroll-device 本文。
func enrollBody(memberID, chal string, d newDev, signer ed25519.PrivateKey) map[string]any {
	sig := ed25519.Sign(signer, auth.EnrollMessage(memberID, chal, d.id, b64s(d.pub)))
	return map[string]any{"member_id": memberID, "challenge": chal, "signature": b64s(sig), "device": d.info()}
}

func (e *t16Env) enroll(m *t16Member, d newDev, signer ed25519.PrivateKey) *httptest.ResponseRecorder {
	e.t.Helper()
	chal := e.challenge(m.memberID)["challenge"].(string)
	return e.post("/v1/auth/enroll-device", enrollBody(m.memberID, chal, d, signer), "")
}

type newCreds struct {
	salt, ewrap string
	pub         ed25519.PublicKey
	priv        ed25519.PrivateKey
	adminWrap   *string
}

func newCredsFor(admin bool) newCreds {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	c := newCreds{salt: rb64(16), ewrap: rb64(72), pub: pub, priv: priv}
	if admin {
		w := rb64(72)
		c.adminWrap = &w
	}
	return c
}

func (c newCreds) body() map[string]any {
	m := map[string]any{"kdf_salt": c.salt, "kdf_params": map[string]any{"alg": "argon2id13", "opslimit": 2, "memlimit": 67108864},
		"account_auth_pk": b64s(c.pub), "e_wrap_personal_sk": c.ewrap}
	if c.adminWrap != nil {
		m["admin_sign_wrap"] = *c.adminWrap
	}
	return m
}

func (c newCreds) canonical() string {
	aw := ""
	if c.adminWrap != nil {
		aw = *c.adminWrap
	}
	return auth.CredentialsCanonical(c.salt, "argon2id13", 2, 67108864, b64s(c.pub), c.ewrap, aw)
}

func recoverBody(memberID, chal string, d newDev, c newCreds, signer ed25519.PrivateKey) map[string]any {
	sig := ed25519.Sign(signer, auth.RecoverMessage(memberID, chal, d.id, b64s(d.pub), c.canonical()))
	return map[string]any{"member_id": memberID, "challenge": chal, "signature": b64s(sig), "device": d.info(), "credentials": c.body()}
}

func (e *t16Env) recoverWith(m *t16Member, d newDev, c newCreds, signer ed25519.PrivateKey) *httptest.ResponseRecorder {
	e.t.Helper()
	chal := e.recoveryChallenge(m.memberID)["challenge"].(string)
	return e.post("/v1/auth/recover", recoverBody(m.memberID, chal, d, c, signer), "")
}

func (e *t16Env) as(d newDev, memberID, method, uri string, body []byte) *httptest.ResponseRecorder {
	return e.send(d.priv, d.id, method, uri, body, onbReq{})
}

// ---- challenge / 列挙対策 ----

func TestChallengeKnownAndUnknownLookAlike(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	unknown := uuidV4(t)

	shape := func(m map[string]any) map[string]int {
		out := map[string]int{}
		for k, v := range m {
			switch x := v.(type) {
			case string:
				out[k] = len(x)
			case map[string]any:
				for k2 := range x {
					out[k+"."+k2] = -1
				}
			default:
				out[k] = -2
			}
		}
		return out
	}
	known := e.challenge(admin.memberID)
	fake := e.challenge(unknown)
	ks, fs := shape(known), shape(fake)
	if len(ks) != len(fs) {
		t.Fatalf("キーが違う: %v / %v", ks, fs)
	}
	for k, v := range ks {
		if fs[k] != v {
			t.Errorf("%s: 既知 %d 未知 %d(形・長さが違う)", k, v, fs[k])
		}
	}
	// 既知は保存したソルト、未知は偽ソルト(同じ入力なら毎回同じ値)
	if known["kdf_salt"] != admin.body["kdf_salt"] {
		t.Errorf("既知のソルトが保存値と違う")
	}
	again := e.challenge(unknown)
	if again["kdf_salt"] != fake["kdf_salt"] || fake["kdf_salt"] != b64s(auth.FakeSalt(e.secret, unknown)) {
		t.Errorf("偽ソルトが決定論的でない")
	}
	if again["challenge"] == fake["challenge"] {
		t.Errorf("challenge は毎回変わるはず")
	}
	// recovery-challenge も同形(長さは 72 / 104 のどちらか)。未知のメンバーでも 200
	rk, rf := e.recoveryChallenge(admin.memberID), e.recoveryChallenge(unknown)
	if len(shape(rk)) != len(shape(rf)) || len(rk["challenge"].(string)) != len(rf["challenge"].(string)) {
		t.Errorf("recovery-challenge の形が違う: %v / %v", rk, rf)
	}
	if rk["recovery_wrap"] != admin.body["recovery_wrap"] {
		t.Errorf("既知の recovery_wrap が保存値と違う")
	}
	n := len(mustB64(t, rf["recovery_wrap"].(string)))
	if n != 72 && n != 104 {
		t.Errorf("偽 recovery_wrap の長さ %d", n)
	}
	// 未知のメンバーのチャレンジは保存しない。既知は用途別に保存する
	if c, _ := e.st.R.CountAuthChallenges(context.Background(), store.ChallengeEnroll, unknown); c != 0 {
		t.Errorf("未知のメンバーのチャレンジが保存された")
	}
	if c, _ := e.st.R.CountAuthChallenges(context.Background(), store.ChallengeEnroll, admin.memberID); c != 1 {
		t.Errorf("既知のメンバーの enroll チャレンジ数 %d", c)
	}
	if c, _ := e.st.R.CountAuthChallenges(context.Background(), store.ChallengeRecover, admin.memberID); c != 1 {
		t.Errorf("既知のメンバーの recover チャレンジ数 %d", c)
	}
	// 不正な member_id は 400
	wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": "x"}, ""), 400, "bad_request")
}

func mustB64(t *testing.T, s string) []byte {
	t.Helper()
	b, err := base64.StdEncoding.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// ---- enroll-device ----

func TestEnrollDeviceFlow(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)

	// member の新端末登録。E_wrap が返り、admin_sign_wrap は null
	d := e.newDev()
	rec := e.enroll(member, d, member.authPriv)
	wantStatus(t, rec, 200, "")
	resp := decodeMap(t, rec)
	if resp["device_id"] != d.id || resp["e_wrap_personal_sk"] != member.body["e_wrap_personal_sk"] || resp["admin_sign_wrap"] != nil {
		t.Fatalf("応答: %s", rec.Body.String())
	}
	if _, leaked := resp["member"].(map[string]any)["e_wrap_personal_sk"]; leaked {
		t.Fatal("member に秘密が含まれている")
	}
	// 新端末の署名で /v1/me が通る
	rec = e.as(d, member.memberID, "GET", "/v1/me", nil)
	wantStatus(t, rec, 200, "")
	me := decodeMap(t, rec)
	if me["member"].(map[string]any)["id"] != member.memberID || me["device"].(map[string]any)["id"] != d.id ||
		me["e_wrap_personal_sk"] != member.body["e_wrap_personal_sk"] || me["admin_sign_wrap"] != nil ||
		me["kdf_salt"] != member.body["kdf_salt"] || me["kdf_params"].(map[string]any)["alg"] != "argon2id13" {
		t.Fatalf("/me: %s", rec.Body.String())
	}
	// 管理者は admin_sign_wrap も返る(A-01 の引き継ぎ)
	da := e.newDev()
	rec = e.enroll(admin, da, admin.authPriv)
	wantStatus(t, rec, 200, "")
	if decodeMap(t, rec)["admin_sign_wrap"] != admin.body["admin_sign_wrap"] {
		t.Fatalf("管理者の admin_sign_wrap: %s", rec.Body.String())
	}
	me = decodeMap(t, e.as(da, admin.memberID, "GET", "/v1/me", nil))
	if me["admin_sign_wrap"] != admin.body["admin_sign_wrap"] || me["member"].(map[string]any)["role"] != "admin" {
		t.Fatalf("管理者の /me: %v", me)
	}
	// /v1/me は署名が必要
	req := httptest.NewRequest("GET", "/v1/me", nil)
	req.Header.Set("X-GK-Proto", "1")
	w := httptest.NewRecorder()
	e.h.ServeHTTP(w, req)
	wantStatus(t, w, 401, "missing_auth_headers")
}

func TestEnrollDeviceFailuresAreIndistinguishable(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	d := e.newDev()

	bodyOf := func(rec *httptest.ResponseRecorder) string { return rec.Body.String() }
	chal := func(id string) string { return e.challenge(id)["challenge"].(string) }

	// 署名鍵が違う(パスワード違い)
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	bad := e.post("/v1/auth/enroll-device", enrollBody(member.memberID, chal(member.memberID), d, wrong), "")
	wantStatus(t, bad, 401, "bad_signature")
	// 未知のメンバー
	ghost := uuidV4(t)
	unk := e.post("/v1/auth/enroll-device", enrollBody(ghost, chal(ghost), d, wrong), "")
	wantStatus(t, unk, 401, "bad_signature")
	if bodyOf(bad) != bodyOf(unk) {
		t.Errorf("既知の失敗と未知の失敗が区別できる: %q / %q", bodyOf(bad), bodyOf(unk))
	}
	// 署名は正しいがチャレンジが未発行
	rec := e.post("/v1/auth/enroll-device", enrollBody(member.memberID, b64s(make([]byte, 32)), d, member.authPriv), "")
	wantStatus(t, rec, 401, "bad_signature")
	if bodyOf(rec) != bodyOf(bad) {
		t.Errorf("チャレンジ不正の応答が違う")
	}
	// 署名を正しく作っても、別の端末鍵に差し替えると署名不正(本文に束縛されている)
	c := chal(member.memberID)
	b := enrollBody(member.memberID, c, d, member.authPriv)
	b["device"] = e.newDev().info()
	wantStatus(t, e.post("/v1/auth/enroll-device", b, ""), 401, "bad_signature")
	// 使い捨て: 正しく使った後の再利用は 401
	c = chal(member.memberID)
	wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, d, member.authPriv), ""), 200, "")
	d2 := e.newDev()
	wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, d2, member.authPriv), ""), 401, "bad_signature")
	// 有効期限 120 秒
	c = chal(member.memberID)
	e.clock.advance(service.ChallengeTTL + time.Second)
	wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, d2, member.authPriv), ""), 401, "bad_signature")
	c = chal(member.memberID)
	e.clock.advance(service.ChallengeTTL - time.Second)
	wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, d2, member.authPriv), ""), 200, "")
	// 用途別: recovery-challenge のチャレンジは enroll-device で使えない
	rc := e.recoveryChallenge(member.memberID)["challenge"].(string)
	d3 := e.newDev()
	wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, rc, d3, member.authPriv), ""), 401, "bad_signature")
	// 逆(auth/challenge のチャレンジを recover で使う)も不可
	ec := chal(member.memberID)
	cr := newCredsFor(false)
	wantStatus(t, e.post("/v1/auth/recover", recoverBody(member.memberID, ec, d3, cr, member.recPriv), ""), 401, "bad_signature")
	// 端末 ID の衝突は 409(署名が正しいときだけ)
	wantStatus(t, e.enroll(member, d, member.authPriv), 409, "already_exists")
	// 形式不正は 400
	wantStatus(t, e.post("/v1/auth/enroll-device", map[string]any{"member_id": member.memberID}, ""), 400, "bad_request")
}

func TestEnrollDeviceRejectsNonActiveMember(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	m := e.keyedActor(false) // 承認前(pending)
	wantStatus(t, e.redeem(m.onbActor, e.memberInvite(admin.onbActor), onbReq{}), 201, "")
	wantStatus(t, e.enroll(m, e.newDev(), m.authPriv), 403, "member_disabled")
	// 署名不正なら無効かどうかは分からない(401)
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	wantStatus(t, e.enroll(m, e.newDev(), wrong), 401, "bad_signature")
}

func TestEnrollRateLimits(t *testing.T) {
	e := newT16Env(t, AuthLimits{
		ChallengeIP: Limit{N: 100}, ChallengeMember: Limit{N: 4, Window: time.Minute}, EnrollIP: Limit{N: 100},
		EnrollFail: Limit{N: 3, Window: time.Minute},
	})
	admin := e.newAdmin()
	member := e.newMember(admin)
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	// 失敗 3 回。4 回目は(正しい署名でも)429
	for i := 0; i < 3; i++ {
		c := e.challenge(member.memberID)["challenge"].(string)
		wantStatus(t, e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, e.newDev(), wrong), ""), 401, "bad_signature")
	}
	// この時点で challenge は 3 回取得済み。もう 1 回取れる
	c := e.challenge(member.memberID)["challenge"].(string)
	rec := e.post("/v1/auth/enroll-device", enrollBody(member.memberID, c, e.newDev(), member.authPriv), "")
	wantStatus(t, rec, 429, "rate_limited")
	if rec.Header().Get("Retry-After") == "" {
		t.Error("Retry-After が無い")
	}
	// challenge 自体もメンバー単位で制限(未知のメンバーも同じ)
	wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": member.memberID}, ""), 429, "rate_limited")
	ghost := uuidV4(t)
	for i := 0; i < 4; i++ {
		e.challenge(ghost)
	}
	wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": ghost}, ""), 429, "rate_limited")
	// 窓が過ぎれば復帰し、正しい署名が通る
	e.clock.advance(61 * time.Second)
	wantStatus(t, e.enroll(member, e.newDev(), member.authPriv), 200, "")
	// 別のメンバーには影響しない
	wantStatus(t, e.enroll(admin, e.newDev(), admin.authPriv), 200, "")
}

func TestChallengeIPRateLimit(t *testing.T) {
	e := newT16Env(t, AuthLimits{ChallengeIP: Limit{N: 3, Window: time.Minute}, RecoveryChallengeIP: Limit{N: 2, Window: time.Minute}})
	for i := 0; i < 3; i++ {
		wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": uuidV4(t)}, "192.0.2.9:1"), 200, "")
	}
	wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": uuidV4(t)}, "192.0.2.9:2"), 429, "rate_limited")
	// 別 IP は通る。X-Forwarded-For は見ない
	wantStatus(t, e.post("/v1/auth/challenge", map[string]string{"member_id": uuidV4(t)}, "192.0.2.10:1"), 200, "")
	for i := 0; i < 2; i++ {
		wantStatus(t, e.post("/v1/auth/recovery-challenge", map[string]string{"member_id": uuidV4(t)}, "192.0.2.9:1"), 200, "")
	}
	wantStatus(t, e.post("/v1/auth/recovery-challenge", map[string]string{"member_id": uuidV4(t)}, "192.0.2.9:1"), 429, "rate_limited")
}

// ---- recover ----

func TestRecoverFlow(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	before, _ := e.st.R.GetMember(context.Background(), member.memberID)

	d := e.newDev()
	nc := newCredsFor(false)
	rec := e.recoverWith(member, d, nc, member.recPriv)
	wantStatus(t, rec, 200, "")
	resp := decodeMap(t, rec)
	if resp["device_id"] != d.id || resp["member"].(map[string]any)["account_auth_pk"] != b64s(nc.pub) {
		t.Fatalf("recover の応答: %s", rec.Body.String())
	}
	// 資格情報が置き換わり、recovery_wrap / recovery_auth_pk は変わらない
	after, _ := e.st.R.GetMember(context.Background(), member.memberID)
	var p service.KDFParams
	json.Unmarshal([]byte(after.KDFParams), &p)
	if b64s(after.KDFSalt) != nc.salt || b64s(after.EWrapPersonalSK) != nc.ewrap || b64s(after.AccountAuthPK) != b64s(nc.pub) || p.OpsLimit != 2 || p.MemLimit != 67108864 {
		t.Fatalf("資格情報が置き換わっていない: %+v", after)
	}
	if !bytes.Equal(after.RecoveryWrap, before.RecoveryWrap) || !bytes.Equal(after.RecoveryAuthPK, before.RecoveryAuthPK) {
		t.Fatal("recovery_wrap / recovery_auth_pk が変わった")
	}
	// 新端末で /me が通り、新しいソルトが返る。管理者の承認は要らなかった(member は承認済みだが pending でも可能)
	me := decodeMap(t, e.as(d, member.memberID, "GET", "/v1/me", nil))
	if me["kdf_salt"] != nc.salt || me["e_wrap_personal_sk"] != nc.ewrap {
		t.Fatalf("/me: %v", me)
	}
	// 新しいパスワード(新しい account_auth)で enroll-device が通り、旧パスワードでは通らない
	nc2 := nc
	wantStatus(t, e.enroll(member, e.newDev(), member.authPriv), 401, "bad_signature") // 旧
	wantStatus(t, e.enroll(member, e.newDev(), nc2.priv), 200, "")                     // 新
	// 同じチャレンジは使い捨て。recover をもう一度(別の端末 ID)しても RC は変わらず有効
	d2 := e.newDev()
	chal := e.recoveryChallenge(member.memberID)["challenge"].(string)
	body := recoverBody(member.memberID, chal, d2, newCredsFor(false), member.recPriv)
	wantStatus(t, e.post("/v1/auth/recover", body, ""), 200, "")
	wantStatus(t, e.post("/v1/auth/recover", body, ""), 401, "bad_signature") // チャレンジ使用済み
	// ops_event に member_recovered(秘密を含まない)
	evs, _ := e.st.R.ListOpsEvents(context.Background(), 0, 100)
	n := 0
	for _, ev := range evs {
		if ev.Kind == "member_recovered" {
			n++
			if !strings.HasPrefix(ev.Detail, "member_id="+member.memberID+" device_id=") || strings.Contains(ev.Detail, nc.ewrap) {
				t.Errorf("detail: %q", ev.Detail)
			}
		}
	}
	if n != 2 {
		t.Errorf("member_recovered の件数 %d", n)
	}
}

func TestRecoverFailuresAreIndistinguishable(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	d, nc := e.newDev(), newCredsFor(false)
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)

	rc := func(id string) string { return e.recoveryChallenge(id)["challenge"].(string) }
	bad := e.post("/v1/auth/recover", recoverBody(member.memberID, rc(member.memberID), d, nc, wrong), "")
	wantStatus(t, bad, 401, "bad_signature")
	ghost := uuidV4(t)
	unk := e.post("/v1/auth/recover", recoverBody(ghost, rc(ghost), d, nc, wrong), "")
	wantStatus(t, unk, 401, "bad_signature")
	if bad.Body.String() != unk.Body.String() {
		t.Errorf("既知の失敗と未知の失敗が区別できる")
	}
	// AK(account_auth)の鍵では復旧できない(RC の鍵だけ)
	wantStatus(t, e.post("/v1/auth/recover", recoverBody(member.memberID, rc(member.memberID), d, nc, member.authPriv), ""), 401, "bad_signature")
	// 資格情報を差し替えると署名が合わない(束縛)
	b := recoverBody(member.memberID, rc(member.memberID), d, nc, member.recPriv)
	b["credentials"].(map[string]any)["e_wrap_personal_sk"] = rb64(72)
	wantStatus(t, e.post("/v1/auth/recover", b, ""), 401, "bad_signature")
	// 期限切れ
	c := rc(member.memberID)
	e.clock.advance(service.ChallengeTTL + time.Second)
	wantStatus(t, e.post("/v1/auth/recover", recoverBody(member.memberID, c, d, nc, member.recPriv), ""), 401, "bad_signature")
	// 失敗した試行では何も変わっていない(端末も増えていない)
	devs, _ := e.st.R.ListDevices(context.Background(), member.memberID)
	if len(devs) != 1 {
		t.Errorf("端末数 %d", len(devs))
	}
	// 形式不正 400(credentials なし)
	b = recoverBody(member.memberID, rc(member.memberID), d, nc, member.recPriv)
	delete(b, "credentials")
	wantStatus(t, e.post("/v1/auth/recover", b, ""), 400, "bad_request")
}

func TestRecoverRoleRules(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	// 管理者は admin_sign_wrap が必須(署名が正しいときだけ 400 になる)
	nc := newCredsFor(false)
	wantStatus(t, e.recoverWith(admin, e.newDev(), nc, admin.recPriv), 400, "bad_request")
	// member は admin_sign_wrap を付けられない
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(true), member.recPriv), 400, "bad_request")
	// 管理者自身も復旧できる
	d := e.newDev()
	wantStatus(t, e.recoverWith(admin, d, newCredsFor(true), admin.recPriv), 200, "")
	am, _ := e.st.R.GetMember(context.Background(), admin.memberID)
	if len(am.AdminSignWrap) != 72 {
		t.Errorf("admin_sign_wrap が置き換わっていない")
	}
	me := decodeMap(t, e.as(d, admin.memberID, "GET", "/v1/me", nil))
	if me["admin_sign_wrap"] == admin.body["admin_sign_wrap"] || me["admin_sign_wrap"] == nil {
		t.Errorf("admin の /me: %v", me["admin_sign_wrap"])
	}
}

func TestRecoverDisabledMember(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.SetMemberStatus(context.Background(), member.memberID, "disabled")
	}); err != nil {
		t.Fatal(err)
	}
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(false), member.recPriv), 403, "member_disabled")
	// 署名が間違っていれば 401(無効かどうかを教えない)
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(false), wrong), 401, "bad_signature")
}

func TestRecoverFailureRateLimit(t *testing.T) {
	e := newT16Env(t, AuthLimits{
		ChallengeIP: Limit{N: 1000}, RecoveryChallengeIP: Limit{N: 1000}, RecoveryChallengeMember: Limit{N: 1000}, RecoverIP: Limit{N: 1000},
		RecoverFail: Limit{N: 5, Window: time.Hour},
	})
	admin := e.newAdmin()
	member := e.newMember(admin)
	ghost := &t16Member{onbActor: &onbActor{memberID: uuidV4(t)}}
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	for _, m := range []*t16Member{member, ghost} { // 既知も未知も同じ表で数える
		for i := 0; i < 5; i++ {
			wantStatus(t, e.recoverWith(m, e.newDev(), newCredsFor(false), wrong), 401, "bad_signature")
		}
		// 6 回目は(正しい署名でも)429 + Retry-After
		signer := wrong
		if m == member {
			signer = m.recPriv
		}
		rec := e.recoverWith(m, e.newDev(), newCredsFor(false), signer)
		wantStatus(t, rec, 429, "rate_limited")
		if rec.Header().Get("Retry-After") == "" {
			t.Error("Retry-After が無い")
		}
	}
	// 1 時間後に復帰し、正しい署名が通る。別のメンバーは影響を受けない
	wantStatus(t, e.recoverWith(admin, e.newDev(), newCredsFor(true), admin.recPriv), 200, "")
	e.clock.advance(time.Hour + time.Second)
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(false), member.recPriv), 200, "")
}

func TestRecoverIPRateLimit(t *testing.T) {
	e := newT16Env(t, AuthLimits{RecoveryChallengeIP: Limit{N: 1000}, ChallengeIP: Limit{N: 1000}, RecoverIP: Limit{N: 3, Window: time.Minute}, RecoverFail: Limit{N: 1000}})
	admin := e.newAdmin()
	_, wrong, _ := ed25519.GenerateKey(rand.Reader)
	for i := 0; i < 3; i++ {
		wantStatus(t, e.recoverWith(admin, e.newDev(), newCredsFor(true), wrong), 401, "bad_signature")
	}
	wantStatus(t, e.recoverWith(admin, e.newDev(), newCredsFor(true), admin.recPriv), 429, "rate_limited")
}

// ---- PUT /v1/me/credentials ----

func credChangeBody(m *t16Member, deviceID string, c *newCreds, rec map[string]string, signer ed25519.PrivateKey) map[string]any {
	b := map[string]any{}
	credsCanon, recCanon := "", ""
	if c != nil {
		b["credentials"] = c.body()
		credsCanon = c.canonical()
	}
	if rec != nil {
		b["recovery"] = rec
		recCanon = auth.RecoveryCanonical(rec["recovery_wrap"], rec["recovery_auth_pk"])
	}
	if signer != nil {
		b["current_auth_sig"] = b64s(ed25519.Sign(signer, auth.CredChangeMessage(m.memberID, deviceID, credsCanon, recCanon)))
	}
	return b
}

func (e *t16Env) put(m *t16Member, body map[string]any) *httptest.ResponseRecorder {
	b, _ := json.Marshal(body)
	return e.send(m.priv, m.deviceID, "PUT", "/v1/me/credentials", b, onbReq{})
}

func newRecoveryBody(admin bool) (map[string]string, ed25519.PrivateKey) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	n := 72
	if admin {
		n = 104
	}
	return map[string]string{"recovery_wrap": rb64(n), "recovery_auth_pk": b64s(pub)}, priv
}

func TestUpdateCredentialsRequiresCurrentAuth(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)

	nc := newCredsFor(false)
	// current_auth_sig が無ければ 400(端末署名があっても書き換えられない)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, nil)), 400, "bad_request")
	// 別の鍵(旧パスワードを知らない)の署名は 403 current_auth_invalid
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, other)), 403, "current_auth_invalid")
	// recovery_auth(RC の鍵)でも不可
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, member.recPriv)), 403, "current_auth_invalid")
	// 別の端末 ID で作った署名は流用できない(device_id に束縛)
	wantStatus(t, e.put(member, credChangeBody(member, uuidV4(t), &nc, nil, member.authPriv)), 403, "current_auth_invalid")
	// 本文を差し替えると署名が合わない
	b := credChangeBody(member, member.deviceID, &nc, nil, member.authPriv)
	b["credentials"].(map[string]any)["account_auth_pk"] = b64s(newCredsFor(false).pub)
	wantStatus(t, e.put(member, b), 403, "current_auth_invalid")
	// ここまでで何も変わっていない
	m, _ := e.st.R.GetMember(context.Background(), member.memberID)
	if b64s(m.AccountAuthPK) != member.body["account_auth_pk"] {
		t.Fatal("拒否されたのに書き換わった")
	}
	// 正しい current_auth_sig で通る
	rec := e.put(member, credChangeBody(member, member.deviceID, &nc, nil, member.authPriv))
	wantStatus(t, rec, 200, "")
	if decodeMap(t, rec)["account_auth_pk"] != b64s(nc.pub) {
		t.Fatalf("応答: %s", rec.Body.String())
	}
	m, _ = e.st.R.GetMember(context.Background(), member.memberID)
	if b64s(m.KDFSalt) != nc.salt || b64s(m.EWrapPersonalSK) != nc.ewrap {
		t.Fatal("資格情報が置き換わっていない")
	}
	// 変更後は旧い鍵の署名は通らず、新しい鍵が「現在の」鍵になる
	nc2 := newCredsFor(false)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc2, nil, member.authPriv)), 403, "current_auth_invalid")
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc2, nil, nc.priv)), 200, "")
	// 新しいパスワードで新端末登録が通る
	wantStatus(t, e.enroll(member, e.newDev(), nc2.priv), 200, "")
	wantStatus(t, e.enroll(member, e.newDev(), member.authPriv), 401, "bad_signature")
}

func TestUpdateCredentialsRecoveryRegeneration(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)

	// credentials も recovery も無ければ 400(署名があっても)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, nil, nil, member.authPriv)), 400, "bad_request")
	// 復旧コードの作り直しだけ。古い RC の鍵は復旧に使えなくなる
	rec, newRC := newRecoveryBody(false)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, nil, rec, member.authPriv)), 200, "")
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(false), member.recPriv), 401, "bad_signature")
	// recovery-challenge は新しい recovery_wrap を返し、新しい RC の鍵で復旧できる
	if e.recoveryChallenge(member.memberID)["recovery_wrap"] != rec["recovery_wrap"] {
		t.Fatal("recovery_wrap が置き換わっていない")
	}
	wantStatus(t, e.recoverWith(member, e.newDev(), newCredsFor(false), newRC), 200, "")
	m, _ := e.st.R.GetMember(context.Background(), member.memberID)
	if len(m.RecoveryWrap) != 72 {
		t.Fatal("recovery_wrap の長さ")
	}
	// 長さの検査: member に 104 バイトは 400、admin に 72 バイトは 400(署名が正しいときだけ)
	bad, _ := newRecoveryBody(true)
	wantStatus(t, e.put(admin, credChangeBody(admin, admin.deviceID, nil, map[string]string{"recovery_wrap": rb64(72), "recovery_auth_pk": bad["recovery_auth_pk"]}, admin.authPriv)), 400, "bad_request")
	good, _ := newRecoveryBody(true)
	wantStatus(t, e.put(admin, credChangeBody(admin, admin.deviceID, nil, good, admin.authPriv)), 200, "")
	// 管理者: credentials に admin_sign_wrap が無ければ 400。両方同時は通る
	ncNoWrap := newCredsFor(false)
	wantStatus(t, e.put(admin, credChangeBody(admin, admin.deviceID, &ncNoWrap, nil, admin.authPriv)), 400, "bad_request")
	ncAdmin := newCredsFor(true)
	both, _ := newRecoveryBody(true)
	wantStatus(t, e.put(admin, credChangeBody(admin, admin.deviceID, &ncAdmin, both, admin.authPriv)), 200, "")
	am, _ := e.st.R.GetMember(context.Background(), admin.memberID)
	if b64s(am.AdminSignWrap) != *ncAdmin.adminWrap || b64s(am.RecoveryWrap) != both["recovery_wrap"] {
		t.Fatal("管理者の同時変更が反映されていない")
	}
}

func TestUpdateCredentialsFailureRateLimit(t *testing.T) {
	e := newT16Env(t, AuthLimits{CredChangeFail: Limit{N: 3, Window: time.Hour}})
	admin := e.newAdmin()
	member := e.newMember(admin)
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	nc := newCredsFor(false)
	for i := 0; i < 3; i++ {
		wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, other)), 403, "current_auth_invalid")
	}
	// 上限後は正しい証明でも 429
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, member.authPriv)), 429, "rate_limited")
	e.clock.advance(time.Hour + time.Second)
	wantStatus(t, e.put(member, credChangeBody(member, member.deviceID, &nc, nil, member.authPriv)), 200, "")
}

// ---- admin status の直近の復旧 ----

func TestAdminStatusShowsLastRecovery(t *testing.T) {
	e := newT16Env(t, bigLimits)
	admin := e.newAdmin()
	member := e.newMember(admin)
	status := func() map[string]any {
		rec := e.send(admin.priv, admin.deviceID, "GET", "/v1/admin/status", nil, onbReq{})
		wantStatus(t, rec, 200, "")
		return decodeMap(t, rec)
	}
	if v, ok := status()["last_recovery"]; !ok || v != nil {
		t.Fatalf("復旧前は last_recovery が null: %v", v)
	}
	d := e.newDev()
	wantStatus(t, e.recoverWith(member, d, newCredsFor(false), member.recPriv), 200, "")
	lr := status()["last_recovery"].(map[string]any)
	if lr["member_id"] != member.memberID || lr["device_id"] != d.id || int64(lr["ts"].(float64)) != e.clock.Now().Unix() {
		t.Fatalf("last_recovery: %v", lr)
	}
	// 新しい復旧が優先される。管理者自身の復旧も出る
	e.clock.advance(10 * time.Second)
	da := e.newDev()
	wantStatus(t, e.recoverWith(admin, da, newCredsFor(true), admin.recPriv), 200, "")
	lr = status2(t, e, da, admin)["last_recovery"].(map[string]any)
	if lr["member_id"] != admin.memberID || lr["device_id"] != da.id {
		t.Fatalf("管理者の復旧: %v", lr)
	}
	// 一般メンバーは見られない
	rec := e.send(member.priv, member.deviceID, "GET", "/v1/admin/status", nil, onbReq{})
	wantStatus(t, rec, 403, "not_admin")
}

// status2 は復旧後の新端末(da)で admin status を読む。
func status2(t *testing.T, e *t16Env, da newDev, admin *t16Member) map[string]any {
	t.Helper()
	rec := e.send(da.priv, da.id, "GET", "/v1/admin/status", nil, onbReq{})
	wantStatus(t, rec, 200, "")
	return decodeMap(t, rec)
}
