package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

type onbClock struct{ now atomic.Int64 }

func (c *onbClock) Now() time.Time          { return time.Unix(c.now.Load(), 0) }
func (c *onbClock) advance(d time.Duration) { c.now.Add(int64(d / time.Second)) }

type onbEnv struct {
	t       *testing.T
	clock   *onbClock
	st      *store.Store
	h       http.Handler
	limiter *auth.RateLimiter
}

func newOnbEnv(t *testing.T, redeemLimit int) *onbEnv {
	t.Helper()
	clock := &onbClock{}
	clock.now.Store(1_800_000_000)
	st, err := store.Open(context.Background(), filepath.Join(t.TempDir(), "gk.db"), store.Options{Clock: clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	od := OnboardingDeps{
		Members: service.NewMemberService(st, clock),
		Invites: service.NewInviteService(st, clock, rand.Reader),
		Auth:    auth.New(auth.Config{Store: st, Clock: clock}),
		Clock:   clock,
	}
	if redeemLimit <= 0 {
		redeemLimit = 1000 // 既定の 10 回 / 分では多数のケースを回せない。制限の検証は専用のテストで行う
	}
	od.RedeemLimiter = auth.NewRateLimiter(redeemLimit, time.Minute, clock)
	h := NewRouter(Deps{Proto: 1, MinProto: 1}, InvitesModule(od), AdminMembersModule(od))
	return &onbEnv{t: t, clock: clock, st: st, h: h}
}

type onbActor struct {
	memberID, deviceID string
	priv               ed25519.PrivateKey
	body               map[string]any
}

func uuidV4(t *testing.T) string {
	t.Helper()
	b := make([]byte, 16)
	rand.Read(b)
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	h := make([]byte, 32)
	const hexd = "0123456789abcdef"
	for i, c := range b {
		h[i*2], h[i*2+1] = hexd[c>>4], hexd[c&15]
	}
	s := string(h)
	return s[:8] + "-" + s[8:12] + "-" + s[12:16] + "-" + s[16:20] + "-" + s[20:]
}

func rb64(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return base64.StdEncoding.EncodeToString(b)
}

// newActor は redeem 本文を作る。admin=true なら admin_sign_wrap を付ける。
func (e *onbEnv) newActor(admin bool) *onbActor {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	a := &onbActor{memberID: uuidV4(e.t), deviceID: uuidV4(e.t), priv: priv}
	a.body = map[string]any{
		"member_id": a.memberID, "display_name": "太郎", "personal_pk": rb64(32), "account_auth_pk": rb64(32),
		"kdf_salt": rb64(16), "kdf_params": map[string]any{"alg": "argon2id13", "opslimit": 3, "memlimit": 268435456},
		"e_wrap_personal_sk": rb64(72), "recovery_wrap": rb64(72), "recovery_auth_pk": rb64(32),
		"device":         map[string]any{"id": a.deviceID, "sign_pk": base64.StdEncoding.EncodeToString(pub), "name": "iPhone"},
		"personal_vault": map[string]any{"id": uuidV4(e.t), "meta_blob": rb64(40), "wrapped_vk": rb64(80)},
	}
	if admin {
		a.body["admin_sign_wrap"] = rb64(72)
		a.body["recovery_wrap"] = rb64(104) // 個人秘密鍵 + 管理者署名鍵の種
	}
	return a
}

type onbReq struct {
	remote string
	xff    string
	ts     int64
	badSig bool
	devID  string
	proto  int64 // 0 なら 1(M1 の端末)
}

func (e *onbEnv) send(priv ed25519.PrivateKey, devID, method, uri string, body []byte, o onbReq) *httptest.ResponseRecorder {
	e.t.Helper()
	if o.ts == 0 {
		o.ts = e.clock.Now().Unix()
	}
	nonce := rb64(16)
	if o.devID != "" {
		devID = o.devID
	}
	if o.proto == 0 {
		o.proto = 1
	}
	canon := auth.Canonical(method, uri, body, o.ts, nonce, o.proto)
	sig := ed25519.Sign(priv, canon)
	if o.badSig {
		sig[0] ^= 0xff
	}
	req := httptest.NewRequest(method, uri, bytes.NewReader(body))
	req.Header.Set("X-GK-Proto", strconv.FormatInt(o.proto, 10))
	req.Header.Set("X-GK-Device", devID)
	req.Header.Set("X-GK-Ts", strconv.FormatInt(o.ts, 10))
	req.Header.Set("X-GK-Nonce", nonce)
	req.Header.Set("X-GK-Sig", base64.StdEncoding.EncodeToString(sig))
	if o.remote != "" {
		req.RemoteAddr = o.remote
	}
	if o.xff != "" {
		req.Header.Set("X-Forwarded-For", o.xff)
	}
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	return rec
}

func (e *onbEnv) redeem(a *onbActor, token string, o onbReq) *httptest.ResponseRecorder {
	b, _ := json.Marshal(a.body)
	return e.send(a.priv, a.deviceID, "POST", "/v1/invites/"+token+"/redeem", b, o)
}

func (e *onbEnv) signed(a *onbActor, path string, body any) *httptest.ResponseRecorder {
	var b []byte
	if body != nil {
		b, _ = json.Marshal(body)
	}
	return e.send(a.priv, a.deviceID, "POST", path, b, onbReq{})
}

func decodeMap(t *testing.T, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatalf("JSON でない: %q", rec.Body.String())
	}
	return m
}

func errCode(t *testing.T, rec *httptest.ResponseRecorder) string {
	t.Helper()
	m := decodeMap(t, rec)
	eb, _ := m["error"].(map[string]any)
	c, _ := eb["code"].(string)
	return c
}

func wantStatus(t *testing.T, rec *httptest.ResponseRecorder, status int, code string) {
	t.Helper()
	if rec.Code != status || (code != "" && errCode(t, rec) != code) {
		t.Fatalf("status=%d code=%q body=%s, want %d %q", rec.Code, errCode(t, rec), rec.Body.String(), status, code)
	}
}

// bootstrapAdmin は初回招待で管理者を登録して返す。
func (e *onbEnv) bootstrapAdmin() *onbActor {
	e.t.Helper()
	tok, issued, err := ops.IssueBootstrapInvite(context.Background(), e.st, e.clock.Now(), rand.Reader)
	if err != nil || !issued {
		e.t.Fatalf("bootstrap: %v %v", issued, err)
	}
	a := e.newActor(true)
	rec := e.redeem(a, tok, onbReq{})
	wantStatus(e.t, rec, 201, "")
	return a
}

func (e *onbEnv) memberInvite(admin *onbActor) string {
	e.t.Helper()
	rec := e.signed(admin, "/v1/admin/invites", nil)
	wantStatus(e.t, rec, 201, "")
	return decodeMap(e.t, rec)["token"].(string)
}

func TestRedeemAdminRegistersEncryptedBundle(t *testing.T) {
	e := newOnbEnv(t, 0)
	ctx := context.Background()
	tok, _, _ := ops.IssueBootstrapInvite(ctx, e.st, e.clock.Now(), rand.Reader)
	a := e.newActor(true)
	rec := e.redeem(a, tok, onbReq{})
	wantStatus(t, rec, 201, "")
	got := decodeMap(t, rec)
	vault := a.body["personal_vault"].(map[string]any)
	if got["role"] != "admin" || got["status"] != "active" || got["member_id"] != a.memberID ||
		got["device_id"] != a.deviceID || got["personal_vault_id"] != vault["id"] {
		t.Fatalf("応答: %v", got)
	}
	m, err := e.st.R.GetMember(ctx, a.memberID)
	if err != nil {
		t.Fatal(err)
	}
	b := func(k string) []byte { x, _ := base64.StdEncoding.DecodeString(a.body[k].(string)); return x }
	if !bytes.Equal(m.PersonalPK, b("personal_pk")) || !bytes.Equal(m.AccountAuthPK, b("account_auth_pk")) ||
		!bytes.Equal(m.KDFSalt, b("kdf_salt")) || !bytes.Equal(m.EWrapPersonalSK, b("e_wrap_personal_sk")) ||
		!bytes.Equal(m.AdminSignWrap, b("admin_sign_wrap")) ||
		!bytes.Equal(m.RecoveryWrap, b("recovery_wrap")) || !bytes.Equal(m.RecoveryAuthPK, b("recovery_auth_pk")) || m.Role != "admin" || m.Status != "active" ||
		m.ApprovalSig != nil || m.DisplayName != "太郎" || m.CreatedAt != e.clock.Now().Unix() {
		t.Fatalf("member: %+v", m)
	}
	var kp service.KDFParams
	if err := json.Unmarshal([]byte(m.KDFParams), &kp); err != nil || kp.Alg != "argon2id13" || kp.OpsLimit != 3 || kp.MemLimit != 268435456 {
		t.Fatalf("kdf_params: %q %v", m.KDFParams, err)
	}
	dev, err := e.st.R.GetDevice(ctx, a.deviceID)
	pk, _ := base64.StdEncoding.DecodeString(a.body["device"].(map[string]any)["sign_pk"].(string))
	if err != nil || dev.MemberID != a.memberID || dev.Status != "active" || !bytes.Equal(dev.SignPK, pk) || dev.Name != "iPhone" {
		t.Fatalf("device: %+v %v", dev, err)
	}
	v, err := e.st.R.GetVault(ctx, vault["id"].(string))
	if err != nil || v.Kind != "personal" {
		t.Fatalf("vault: %+v %v", v, err)
	}
	ms, err := e.st.R.GetMembership(ctx, v.ID, a.memberID)
	if err != nil || ms.Role != "editor" || ms.KeyGeneration != 1 {
		t.Fatalf("membership: %+v %v", ms, err)
	}
	wraps, err := e.st.R.ListKeyWraps(ctx, a.memberID, v.ID)
	wk, _ := base64.StdEncoding.DecodeString(vault["wrapped_vk"].(string))
	if err != nil || len(wraps) != 1 || wraps[0].KeyGeneration != 1 || !bytes.Equal(wraps[0].WrappedVK, wk) {
		t.Fatalf("key wrap(包みはそのまま保存): %+v %v", wraps, err)
	}
	// 平文トークンは保存されず、招待は使用済みになる。
	inv, err := e.st.R.GetInvite(ctx, store.HashInviteToken(tok))
	if err != nil || inv.UsedAt == nil {
		t.Fatalf("invite: %+v %v", inv, err)
	}
}

func TestInviteFlowMemberRedeemAndApprove(t *testing.T) {
	e := newOnbEnv(t, 0)
	ctx := context.Background()
	admin := e.bootstrapAdmin()
	tok := e.memberInvite(admin)
	inv, _ := e.st.R.GetInvite(ctx, store.HashInviteToken(tok))
	if inv.Role != "member" || inv.CreatedBy == nil || *inv.CreatedBy != admin.memberID || inv.ExpiresAt != e.clock.Now().Add(24*time.Hour).Unix() {
		t.Fatalf("発行した招待: %+v", inv)
	}
	m := e.newActor(false)
	rec := e.redeem(m, tok, onbReq{})
	wantStatus(t, rec, 201, "")
	if got := decodeMap(t, rec); got["role"] != "member" || got["status"] != "pending" {
		t.Fatalf("応答: %v", got)
	}
	// 承認前は pending で approval_sig なし。
	row, _ := e.st.R.GetMember(ctx, m.memberID)
	if row.Status != "pending" || row.ApprovalSig != nil || row.AdminSignWrap != nil {
		t.Fatalf("承認前: %+v", row)
	}
	sig := rb64(64)
	rec = e.signed(admin, "/v1/admin/members/"+m.memberID+"/approve", map[string]any{"approval_sig": sig})
	wantStatus(t, rec, 200, "")
	got := decodeMap(t, rec)
	if got["status"] != "active" || got["approval_sig"] != sig || got["id"] != m.memberID || got["role"] != "member" {
		t.Fatalf("承認応答: %v", got)
	}
	if _, leak := got["e_wrap_personal_sk"]; leak {
		t.Fatal("秘密になりうる値を返している")
	}
	// 冪等: 別の署名で再度呼んでも最初の承認を保つ。
	rec = e.signed(admin, "/v1/admin/members/"+m.memberID+"/approve", map[string]any{"approval_sig": rb64(64)})
	wantStatus(t, rec, 200, "")
	if decodeMap(t, rec)["approval_sig"] != sig {
		t.Fatal("承認済みの署名が書き換わった")
	}
}

func TestRedeemRejectsUsedExpiredUnknownIndistinguishably(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	used := e.memberInvite(admin)
	wantStatus(t, e.redeem(e.newActor(false), used, onbReq{}), 201, "")
	// 使用済み
	usedRec := e.redeem(e.newActor(false), used, onbReq{})
	wantStatus(t, usedRec, 403, "invite_invalid")
	// 期限切れ
	exp := e.memberInvite(admin)
	e.clock.advance(25 * time.Hour)
	expRec := e.redeem(e.newActor(false), exp, onbReq{})
	wantStatus(t, expRec, 403, "invite_invalid")
	// 未知
	unkRec := e.redeem(e.newActor(false), strings.Repeat("A", 43), onbReq{})
	wantStatus(t, unkRec, 403, "invite_invalid")
	if usedRec.Body.String() != expRec.Body.String() || expRec.Body.String() != unkRec.Body.String() {
		t.Fatalf("応答が区別できる:\n%s%s%s", usedRec.Body, expRec.Body, unkRec.Body)
	}
	// 失敗した redeem でメンバーは増えない(管理者 + 1 人)。
	ms, _ := e.st.R.ListMembers(context.Background())
	if len(ms) != 2 {
		t.Fatalf("メンバー数 %d", len(ms))
	}
}

func TestRedeemReplayOfSignedRequestIsRejected(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	tok := e.memberInvite(admin)
	m := e.newActor(false)
	b, _ := json.Marshal(m.body)
	uri := "/v1/invites/" + tok + "/redeem"
	wantStatus(t, e.send(m.priv, m.deviceID, "POST", uri, b, onbReq{}), 201, "")
	wantStatus(t, e.send(m.priv, m.deviceID, "POST", uri, b, onbReq{}), 403, "invite_invalid")
}

func TestAdminEndpointsForbidNonAdmin(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	m := e.newActor(false)
	wantStatus(t, e.redeem(m, e.memberInvite(admin), onbReq{}), 201, "")
	// pending のメンバーも、承認済みのメンバーも 403(FR-011)。
	for round := 0; round < 2; round++ {
		rec := e.signed(m, "/v1/admin/invites", nil)
		wantStatus(t, rec, 403, "not_admin")
		rec = e.signed(m, "/v1/admin/members/"+admin.memberID+"/approve", map[string]any{"approval_sig": rb64(64)})
		wantStatus(t, rec, 403, "not_admin")
		e.signed(admin, "/v1/admin/members/"+m.memberID+"/approve", map[string]any{"approval_sig": rb64(64)})
	}
	// 署名なしは 401(403 ではない)。
	req := httptest.NewRequest("POST", "/v1/admin/invites", nil)
	req.Header.Set("X-GK-Proto", "1")
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	wantStatus(t, rec, 401, "missing_auth_headers")
	// 管理者以外が招待を作れていない(使われていない member 招待は 1 件だけ + 使用済み 1 件)。
}

func TestSecondAdminIsRejected(t *testing.T) {
	e := newOnbEnv(t, 0)
	ctx := context.Background()
	e.bootstrapAdmin()
	// 万一 admin 招待が残っていても 2 人目は作れない(A-01)。DB 直書きで状況を作る。
	tok := "second-admin-invite-token-0123456789abcdef"
	if err := e.st.Update(ctx, func(q *store.Queries) error {
		return q.InsertInvite(ctx, store.Invite{TokenHash: store.HashInviteToken(tok), Role: "admin", ExpiresAt: e.clock.Now().Add(time.Hour).Unix()})
	}); err != nil {
		t.Fatal(err)
	}
	a2 := e.newActor(true)
	wantStatus(t, e.redeem(a2, tok, onbReq{}), 409, "admin_exists")
	if _, err := e.st.R.GetMember(ctx, a2.memberID); err == nil {
		t.Fatal("2 人目の管理者が登録された")
	}
	inv, _ := e.st.R.GetInvite(ctx, store.HashInviteToken(tok))
	if inv.UsedAt != nil {
		t.Fatal("失敗した redeem が招待を消費した")
	}
	// 管理者発行の招待は member 固定で、admin 招待を作る手段が API にない。
	var n int
	ms, _ := e.st.R.ListMembers(ctx)
	for _, m := range ms {
		if m.Role == "admin" {
			n++
		}
	}
	if n != 1 {
		t.Fatalf("admin 数 %d", n)
	}
}

func TestRedeemAdminSignWrapRules(t *testing.T) {
	e := newOnbEnv(t, 0)
	ctx := context.Background()
	// admin 招待 + admin_sign_wrap なし → 400(招待は消費されない)。
	adminTok, _, _ := ops.IssueBootstrapInvite(ctx, e.st, e.clock.Now(), rand.Reader)
	noWrap := e.newActor(false)
	noWrap.body["recovery_wrap"] = rb64(104) // recovery_wrap の長さは admin 向けにそろえ、admin_sign_wrap の欠落だけを確かめる
	wantStatus(t, e.redeem(noWrap, adminTok, onbReq{}), 400, "bad_request")
	inv, _ := e.st.R.GetInvite(ctx, store.HashInviteToken(adminTok))
	if inv.UsedAt != nil {
		t.Fatal("400 で招待が消費された")
	}
	admin := e.newActor(true)
	wantStatus(t, e.redeem(admin, adminTok, onbReq{}), 201, "")
	// member 招待 + admin_sign_wrap あり → 400。
	memTok := e.memberInvite(admin)
	withWrap := e.newActor(true)
	withWrap.body["recovery_wrap"] = rb64(72) // member 向けの長さにそろえ、admin_sign_wrap の混入だけを確かめる
	wantStatus(t, e.redeem(withWrap, memTok, onbReq{}), 400, "bad_request")
	wantStatus(t, e.redeem(e.newActor(false), memTok, onbReq{}), 201, "")
}

func TestRedeemValidation(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	tok := e.memberInvite(admin)
	cases := map[string]func(b map[string]any){
		"member_id が大文字":       func(b map[string]any) { b["member_id"] = strings.ToUpper(b["member_id"].(string)) },
		"personal_pk が短い":      func(b map[string]any) { b["personal_pk"] = rb64(31) },
		"kdf_salt が 16 バイトでない": func(b map[string]any) { b["kdf_salt"] = rb64(15) },
		"kdf alg 不正": func(b map[string]any) {
			b["kdf_params"] = map[string]any{"alg": "md5", "opslimit": 3, "memlimit": 9999}
		},
		"memlimit が小さい": func(b map[string]any) {
			b["kdf_params"] = map[string]any{"alg": "argon2id13", "opslimit": 3, "memlimit": 1}
		},
		"display_name 空":       func(b map[string]any) { b["display_name"] = "" },
		"display_name 101 文字":  func(b map[string]any) { b["display_name"] = strings.Repeat("あ", 101) },
		"wrapped_vk が 80 でない":  func(b map[string]any) { b["personal_vault"].(map[string]any)["wrapped_vk"] = rb64(79) },
		"e_wrap が空":            func(b map[string]any) { b["e_wrap_personal_sk"] = "" },
		"recovery_wrap が欠落":    func(b map[string]any) { delete(b, "recovery_wrap") },
		"recovery_wrap が空":     func(b map[string]any) { b["recovery_wrap"] = "" },
		"recovery_wrap の長さ違反":  func(b map[string]any) { b["recovery_wrap"] = rb64(104) }, // member は 72 バイト
		"recovery_auth_pk が短い": func(b map[string]any) { b["recovery_auth_pk"] = rb64(31) },
		"recovery_auth_pk が欠落": func(b map[string]any) { delete(b, "recovery_auth_pk") },
		"Base64 が壊れている":        func(b map[string]any) { b["account_auth_pk"] = "!!!" },
		"device が欠落":           func(b map[string]any) { delete(b, "device") },
	}
	for name, mut := range cases {
		t.Run(name, func(t *testing.T) {
			a := e.newActor(false)
			mut(a.body)
			wantStatus(t, e.redeem(a, tok, onbReq{}), 400, "bad_request")
		})
	}
	// 不正な JSON。
	req := httptest.NewRequest("POST", "/v1/invites/"+tok+"/redeem", strings.NewReader("{"))
	req.Header.Set("X-GK-Proto", "1")
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	wantStatus(t, rec, 400, "bad_request")
	// すべて失敗なので、招待は未使用のまま使える。
	wantStatus(t, e.redeem(e.newActor(false), tok, onbReq{}), 201, "")
}

func TestRedeemSignatureChecks(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	tok := e.memberInvite(admin)
	a := e.newActor(false)
	wantStatus(t, e.redeem(a, tok, onbReq{badSig: true}), 401, "bad_signature")
	wantStatus(t, e.redeem(a, tok, onbReq{ts: e.clock.Now().Unix() - 301}), 401, "ts_out_of_window")
	wantStatus(t, e.redeem(a, tok, onbReq{ts: e.clock.Now().Unix() + 301}), 401, "ts_out_of_window")
	wantStatus(t, e.redeem(a, tok, onbReq{devID: uuidV4(t)}), 401, "unknown_device")
	// 他人の鍵で署名しても本文の sign_pk と合わないので拒否。
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	b, _ := json.Marshal(a.body)
	wantStatus(t, e.send(other, a.deviceID, "POST", "/v1/invites/"+tok+"/redeem", b, onbReq{}), 401, "bad_signature")
	// 署名ヘッダなし。
	req := httptest.NewRequest("POST", "/v1/invites/"+tok+"/redeem", bytes.NewReader(b))
	req.Header.Set("X-GK-Proto", "1")
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, req)
	wantStatus(t, rec, 401, "missing_auth_headers")
	// 失敗では招待を消費しない。
	wantStatus(t, e.redeem(a, tok, onbReq{}), 201, "")
}

func TestRedeemIDConflict(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	tok := e.memberInvite(admin)
	dup := e.newActor(false)
	dup.body["member_id"] = admin.memberID
	wantStatus(t, e.redeem(dup, tok, onbReq{}), 409, "already_exists")
	// 巻き戻されて招待は残る。
	wantStatus(t, e.redeem(e.newActor(false), tok, onbReq{}), 201, "")
}

func TestRedeemRateLimitPerIP(t *testing.T) {
	e := newOnbEnv(t, 3)
	bad := func(o onbReq) *httptest.ResponseRecorder {
		return e.redeem(e.newActor(false), strings.Repeat("B", 43), o)
	}
	for i := 0; i < 3; i++ {
		wantStatus(t, bad(onbReq{remote: "192.0.2.10:1000"}), 403, "invite_invalid")
	}
	rec := bad(onbReq{remote: "192.0.2.10:2000"}) // ポートが違っても同じ IP
	wantStatus(t, rec, 429, "rate_limited")
	if ra, err := strconv.Atoi(rec.Header().Get("Retry-After")); err != nil || ra < 1 {
		t.Fatalf("Retry-After=%q", rec.Header().Get("Retry-After"))
	}
	// X-Forwarded-For を変えても回避できない。
	wantStatus(t, bad(onbReq{remote: "192.0.2.10:3000", xff: "203.0.113.9"}), 429, "rate_limited")
	// 別の IP は影響を受けない。
	wantStatus(t, bad(onbReq{remote: "192.0.2.11:1000", xff: "192.0.2.10"}), 403, "invite_invalid")
	// 窓が過ぎれば再び通る。
	e.clock.advance(61 * time.Second)
	wantStatus(t, bad(onbReq{remote: "192.0.2.10:1000"}), 403, "invite_invalid")
}

func TestAdminCreateInviteValidation(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	for _, bad := range []map[string]any{{"expires_in": 59}, {"expires_in": 604801}, {"expires_in": -1}} {
		wantStatus(t, e.signed(admin, "/v1/admin/invites", bad), 400, "bad_request")
	}
	rec := e.signed(admin, "/v1/admin/invites", map[string]any{"expires_in": 3600})
	wantStatus(t, rec, 201, "")
	got := decodeMap(t, rec)
	tok := got["token"].(string)
	if len(tok) != 43 || int64(got["expires_at"].(float64)) != e.clock.Now().Add(time.Hour).Unix() {
		t.Fatalf("応答: %v", got)
	}
	// 発行ごとに別のトークン。
	if tok2 := e.memberInvite(admin); tok2 == tok {
		t.Fatal("トークンが重複")
	}
}

func TestApproveErrors(t *testing.T) {
	e := newOnbEnv(t, 0)
	admin := e.bootstrapAdmin()
	m := e.newActor(false)
	wantStatus(t, e.redeem(m, e.memberInvite(admin), onbReq{}), 201, "")
	ap := func(id string, body any) *httptest.ResponseRecorder {
		return e.signed(admin, "/v1/admin/members/"+id+"/approve", body)
	}
	wantStatus(t, ap(uuidV4(t), map[string]any{"approval_sig": rb64(64)}), 404, "not_found")
	wantStatus(t, ap("not-a-uuid", map[string]any{"approval_sig": rb64(64)}), 400, "bad_request")
	wantStatus(t, ap(m.memberID, map[string]any{"approval_sig": rb64(63)}), 400, "bad_request")
	wantStatus(t, ap(m.memberID, map[string]any{}), 400, "bad_request")
	wantStatus(t, ap(admin.memberID, map[string]any{"approval_sig": rb64(64)}), 400, "bad_request")
	// 無効化されたメンバーは承認で復活させない。
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.SetMemberStatus(context.Background(), m.memberID, "disabled")
	}); err != nil {
		t.Fatal(err)
	}
	wantStatus(t, ap(m.memberID, map[string]any{"approval_sig": rb64(64)}), 400, "bad_request")
	row, _ := e.st.R.GetMember(context.Background(), m.memberID)
	if row.Status != "disabled" || row.ApprovalSig != nil {
		t.Fatalf("無効化が壊れた: %+v", row)
	}
}
