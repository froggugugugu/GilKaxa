package auth

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

const vectorsDir = "../../../protocol/vectors/"

type testClock struct{ now atomic.Int64 }

func (c *testClock) Now() time.Time          { return time.Unix(c.now.Load(), 0) }
func (c *testClock) set(unix int64)          { c.now.Store(unix) }
func (c *testClock) advance(d time.Duration) { c.now.Add(int64(d / time.Second)) }

type sigVector struct {
	ID    string `json:"id"`
	Input struct {
		Method   string `json:"method"`
		Path     string `json:"path_and_query"`
		BodyHex  string `json:"body_hex"`
		Ts       int64  `json:"ts"`
		Nonce    string `json:"nonce_b64"`
		Proto    int64  `json:"proto"`
		DeviceID string `json:"device_id"`
		SeedHex  string `json:"device_seed_hex"`
	} `json:"input"`
	Expected struct {
		BodySHA   string `json:"body_sha256_hex"`
		Canonical string `json:"canonical_utf8"`
		PKHex     string `json:"device_pk_hex"`
		SigHex    string `json:"signature_hex"`
		SigB64    string `json:"signature_b64"`
		Verifies  bool   `json:"signature_verifies"`
	} `json:"expected"`
}

func loadSigVectors(t testing.TB) []sigVector {
	t.Helper()
	raw, err := os.ReadFile(vectorsDir + "request_signature.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []sigVector `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) == 0 {
		t.Fatal("ベクタが空")
	}
	return f.Vectors
}

func (v sigVector) body() []byte {
	b, _ := hex.DecodeString(v.Input.BodyHex)
	return b
}

func TestCanonicalAndSignatureVectors(t *testing.T) {
	for _, v := range loadSigVectors(t) {
		t.Run(v.ID, func(t *testing.T) {
			canon := Canonical(v.Input.Method, v.Input.Path, v.body(), v.Input.Ts, v.Input.Nonce, v.Input.Proto)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			pk, _ := hex.DecodeString(v.Expected.PKHex)
			if v.Expected.Verifies {
				if string(canon) != v.Expected.Canonical {
					t.Fatalf("canonical 不一致:\n got %q\nwant %q", canon, v.Expected.Canonical)
				}
				seed, _ := hex.DecodeString(v.Input.SeedHex)
				priv := ed25519.NewKeyFromSeed(seed)
				if hex.EncodeToString(priv.Public().(ed25519.PublicKey)) != v.Expected.PKHex {
					t.Fatal("公開鍵が seed から導出した値と違う")
				}
				if hex.EncodeToString(ed25519.Sign(priv, canon)) != v.Expected.SigHex {
					t.Fatal("署名が決定論の期待値と違う")
				}
			}
			if got := VerifyRequest(pk, canon, sig); got != v.Expected.Verifies {
				t.Fatalf("VerifyRequest = %v, want %v", got, v.Expected.Verifies)
			}
		})
	}
}

func TestEnrollVectors(t *testing.T) {
	raw, err := os.ReadFile(vectorsDir + "enroll_signature.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			ID    string `json:"id"`
			Input struct {
				MemberID  string `json:"member_id"`
				Challenge string `json:"challenge_b64"`
				DeviceID  string `json:"device_id"`
				DevicePK  string `json:"device_sign_pk_b64"`
			} `json:"input"`
			Expected struct {
				Message string `json:"message_utf8"`
				PKHex   string `json:"auth_pk_hex"`
				SigHex  string `json:"signature_hex"`
			} `json:"expected"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) == 0 {
		t.Fatal("ベクタが空")
	}
	for _, v := range f.Vectors {
		t.Run(v.ID, func(t *testing.T) {
			i := v.Input
			if got := string(EnrollMessage(i.MemberID, i.Challenge, i.DeviceID, i.DevicePK)); got != v.Expected.Message {
				t.Fatalf("message 不一致: %q", got)
			}
			pk, _ := hex.DecodeString(v.Expected.PKHex)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			if !VerifyEnroll(pk, i.MemberID, i.Challenge, i.DeviceID, i.DevicePK, sig) {
				t.Fatal("有効な署名が通らない")
			}
			if VerifyEnroll(pk, i.MemberID, i.Challenge, "00000000-0000-0000-0000-000000000000", i.DevicePK, sig) {
				t.Fatal("device_id 改ざんが通った")
			}
			sig[0] ^= 1
			if VerifyEnroll(pk, i.MemberID, i.Challenge, i.DeviceID, i.DevicePK, sig) {
				t.Fatal("署名改ざんが通った")
			}
		})
	}
}

// --- ミドルウェア ---

type env struct {
	t     *testing.T
	st    *store.Store
	clock *testClock
	a     *Authenticator
	h     http.Handler
	priv  ed25519.PrivateKey
	devID string
	memID string
	calls int
}

const (
	nowUnix = 1_796_000_000
	devA    = "11111111-2222-4333-8444-555555555555"
	memA    = "62ea2248-c646-482a-a1e7-5c1101686550"
)

func newEnv(t *testing.T, limit int) *env {
	t.Helper()
	e := &env{t: t, clock: &testClock{}, devID: devA, memID: memA}
	e.clock.set(nowUnix)
	var err error
	e.st, err = store.Open(context.Background(), filepath.Join(t.TempDir(), "t.db"), store.Options{Clock: e.clock})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { e.st.Close() })
	seed := make([]byte, 32)
	seed[0] = 7
	e.priv = ed25519.NewKeyFromSeed(seed)
	e.addMember(memA, "active")
	e.addDevice(devA, memA, "active", e.priv.Public().(ed25519.PublicKey))
	e.a = New(Config{Store: e.st, Clock: e.clock, RateLimit: limit, RateWindow: time.Minute})
	e.h = e.a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		e.calls++
		p, ok := FromContext(r.Context())
		if !ok {
			t.Error("Principal が context に無い")
		}
		b := make([]byte, 64)
		n, _ := r.Body.Read(b)
		w.Header().Set("X-Dev", p.Device.ID)
		w.Header().Set("X-Mem", p.Member.ID)
		w.Header().Set("X-Body", string(b[:n]))
		w.WriteHeader(200)
	}))
	return e
}

func (e *env) addMember(id, status string) {
	err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.InsertMember(context.Background(), store.Member{ID: id, DisplayName: id, Role: "member", PersonalPK: []byte{1},
			AccountAuthPK: []byte{2}, KDFSalt: []byte{3}, RecoveryWrap: []byte{5}, RecoveryAuthPK: []byte{6}, KDFParams: "{}", EWrapPersonalSK: []byte{4}, CreatedAt: 1, Status: status})
	})
	if err != nil {
		e.t.Fatal(err)
	}
}

func (e *env) addDevice(id, member, status string, pk []byte) {
	err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.InsertDevice(context.Background(), store.Device{ID: id, MemberID: member, SignPK: pk, Name: "d", Status: status})
	})
	if err != nil {
		e.t.Fatal(err)
	}
}

type req struct {
	method, path, body string
	ts                 int64
	nonce              string
	proto              int64
	dev                string
	priv               ed25519.PrivateKey
	mutate             func(h http.Header)
}

func (e *env) newReq(nonce string) req {
	return req{method: "POST", path: "/v1/x?a=1", body: `{"k":1}`, ts: e.clock.now.Load(), nonce: nonce, proto: 1, dev: e.devID, priv: e.priv}
}

func nonceN(n int) string {
	raw := make([]byte, 16)
	raw[0], raw[1] = byte(n), byte(n>>8)
	return base64.StdEncoding.EncodeToString(raw)
}

func (e *env) do(r req) *httptest.ResponseRecorder {
	hr := httptest.NewRequest(r.method, r.path, strings.NewReader(r.body))
	canon := Canonical(r.method, r.path, []byte(r.body), r.ts, r.nonce, r.proto)
	hr.Header.Set(HeaderDevice, r.dev)
	hr.Header.Set(HeaderTs, itoa(r.ts))
	hr.Header.Set(HeaderNonce, r.nonce)
	hr.Header.Set(HeaderSig, base64.StdEncoding.EncodeToString(ed25519.Sign(r.priv, canon)))
	hr.Header.Set(HeaderProto, itoa(r.proto))
	if r.mutate != nil {
		r.mutate(hr.Header)
	}
	rec := httptest.NewRecorder()
	e.h.ServeHTTP(rec, hr)
	return rec
}

func itoa(n int64) string { return strconv.FormatInt(n, 10) }

func errCode(t *testing.T, rec *httptest.ResponseRecorder) string {
	t.Helper()
	var b struct {
		Error struct{ Code, Message string } `json:"error"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &b); err != nil || b.Error.Code == "" || b.Error.Message == "" {
		t.Fatalf("エラー本文が不正: %q (%v)", rec.Body.String(), err)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
		t.Fatalf("Content-Type = %q", ct)
	}
	return b.Error.Code
}

func (e *env) expect(rec *httptest.ResponseRecorder, status int, code string) {
	e.t.Helper()
	if rec.Code != status {
		e.t.Fatalf("status %d, want %d (%s)", rec.Code, status, rec.Body.String())
	}
	if code != "" {
		if got := errCode(e.t, rec); got != code {
			e.t.Fatalf("code %q, want %q", got, code)
		}
	}
}

func TestValidRequestPasses(t *testing.T) {
	e := newEnv(t, 0)
	rec := e.do(e.newReq(nonceN(1)))
	e.expect(rec, 200, "")
	if rec.Header().Get("X-Dev") != devA || rec.Header().Get("X-Mem") != memA || rec.Header().Get("X-Body") != `{"k":1}` {
		t.Fatalf("Principal / 本文の引き渡しが不正: %v", rec.Header())
	}
	d, _ := e.st.R.GetDevice(context.Background(), devA)
	if d.LastSeen == nil || *d.LastSeen != nowUnix {
		t.Fatalf("last_seen = %v", d.LastSeen)
	}
}

func TestVectorsThroughMiddleware(t *testing.T) {
	// ベクタの各端末を登録し、正例は通り、負例(署名は元の入力のもの)は 401 bad_signature になる。
	for _, v := range loadSigVectors(t) {
		t.Run(v.ID, func(t *testing.T) {
			e := newEnv(t, 0)
			pk, _ := hex.DecodeString(v.Expected.PKHex)
			sig, _ := hex.DecodeString(v.Expected.SigHex)
			e.addDevice(v.Input.DeviceID, memA, "active", pk)
			e.clock.set(v.Input.Ts)
			hr := httptest.NewRequest(v.Input.Method, v.Input.Path, strings.NewReader(string(v.body())))
			hr.Header.Set(HeaderDevice, v.Input.DeviceID)
			hr.Header.Set(HeaderTs, itoa(v.Input.Ts))
			hr.Header.Set(HeaderNonce, v.Input.Nonce)
			hr.Header.Set(HeaderSig, base64.StdEncoding.EncodeToString(sig))
			hr.Header.Set(HeaderProto, itoa(v.Input.Proto))
			rec := httptest.NewRecorder()
			e.h.ServeHTTP(rec, hr)
			if v.Expected.Verifies {
				e.expect(rec, 200, "")
			} else {
				e.expect(rec, 401, CodeBadSignature)
			}
		})
	}
}

func TestTamperedSignatureRejected(t *testing.T) {
	e := newEnv(t, 0)
	r := e.newReq(nonceN(1))
	r.mutate = func(h http.Header) {
		s, _ := base64.StdEncoding.DecodeString(h.Get(HeaderSig))
		s[10] ^= 0x80
		h.Set(HeaderSig, base64.StdEncoding.EncodeToString(s))
	}
	e.expect(e.do(r), 401, CodeBadSignature)
	// 署名者が別の鍵
	r = e.newReq(nonceN(2))
	_, other, _ := ed25519.GenerateKey(nil)
	r.priv = other
	e.expect(e.do(r), 401, CodeBadSignature)
	// 本文・パス・メソッド・ts・proto の改ざん(署名後に変える)
	for name, mut := range map[string]func(*http.Request){
		"body":   func(hr *http.Request) { hr.Body = http.NoBody },
		"path":   func(hr *http.Request) { hr.RequestURI = "/v1/y?a=1" },
		"method": func(hr *http.Request) { hr.Method = "PUT" },
	} {
		hr := httptest.NewRequest("POST", "/v1/x?a=1", strings.NewReader(`{"k":1}`))
		n := nonceN(100 + len(name))
		canon := Canonical("POST", "/v1/x?a=1", []byte(`{"k":1}`), nowUnix, n, 1)
		hr.Header.Set(HeaderDevice, devA)
		hr.Header.Set(HeaderTs, itoa(nowUnix))
		hr.Header.Set(HeaderNonce, n)
		hr.Header.Set(HeaderSig, base64.StdEncoding.EncodeToString(ed25519.Sign(e.priv, canon)))
		hr.Header.Set(HeaderProto, "1")
		mut(hr)
		rec := httptest.NewRecorder()
		e.h.ServeHTTP(rec, hr)
		if rec.Code != 401 || errCode(t, rec) != CodeBadSignature {
			t.Errorf("%s 改ざん: %d %s", name, rec.Code, rec.Body.String())
		}
	}
	if e.calls != 0 {
		t.Fatalf("ハンドラが %d 回呼ばれた", e.calls)
	}
}

func TestTimeWindow(t *testing.T) {
	e := newEnv(t, 0)
	cases := []struct {
		name  string
		delta int64
		ok    bool
	}{{"+300", 300, true}, {"-300", -300, true}, {"+301", 301, false}, {"-301", -301, false}, {"+1h", 3600, false}}
	for i, c := range cases {
		r := e.newReq(nonceN(i))
		r.ts = nowUnix + c.delta
		rec := e.do(r)
		if c.ok {
			e.expect(rec, 200, "")
		} else {
			e.expect(rec, 401, CodeTsOutOfWindow)
		}
	}
	// 時計を進めると、以前は窓内だった ts が窓外になる
	r := e.newReq(nonceN(50))
	r.ts = nowUnix
	e.clock.advance(301 * time.Second)
	e.expect(e.do(r), 401, CodeTsOutOfWindow)
}

func TestNonceReuseRejected(t *testing.T) {
	e := newEnv(t, 0)
	r := e.newReq(nonceN(1))
	e.expect(e.do(r), 200, "")
	e.expect(e.do(r), 401, CodeNonceReused) // 完全な再送
	r2 := e.newReq(nonceN(1))
	r2.body = `{"k":2}`
	e.expect(e.do(r2), 401, CodeNonceReused) // 同じノンスで本文だけ違う(署名は正しい)
	e.expect(e.do(e.newReq(nonceN(2))), 200, "")
	// 別の端末なら同じノンスでも通る
	seed := make([]byte, 32)
	seed[0] = 9
	p2 := ed25519.NewKeyFromSeed(seed)
	e.addDevice("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", memA, "active", p2.Public().(ed25519.PublicKey))
	r3 := e.newReq(nonceN(1))
	r3.dev, r3.priv = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", p2
	e.expect(e.do(r3), 200, "")
	if e.calls != 3 {
		t.Fatalf("ハンドラ呼び出し %d", e.calls)
	}
}

func TestBadSignatureDoesNotConsumeNonce(t *testing.T) {
	e := newEnv(t, 0)
	r := e.newReq(nonceN(1))
	_, other, _ := ed25519.GenerateKey(nil)
	r.priv = other
	e.expect(e.do(r), 401, CodeBadSignature)
	e.expect(e.do(e.newReq(nonceN(1))), 200, "") // 偽造者に本物のノンスを潰されない
}

func TestRevokedAndUnknownDevice(t *testing.T) {
	e := newEnv(t, 0)
	e.expect(e.do(e.newReq(nonceN(1))), 200, "")
	if err := e.st.Update(context.Background(), func(q *store.Queries) error { return q.RevokeDevice(context.Background(), devA) }); err != nil {
		t.Fatal(err)
	}
	e.expect(e.do(e.newReq(nonceN(2))), 401, CodeDeviceRevoked)
	// 無効化された端末の正しい署名の要求はノンスを消費しない(同じノンスで送り直しても nonce_reused にならない)
	e.expect(e.do(e.newReq(nonceN(2))), 401, CodeDeviceRevoked)
	// 署名が不正なら、無効化された端末でも bad_signature(状態を教えない)
	bad := e.newReq(nonceN(4))
	bad.mutate = func(hd http.Header) { hd.Set(HeaderSig, base64.StdEncoding.EncodeToString(make([]byte, 64))) }
	e.expect(e.do(bad), 401, CodeBadSignature)
	r := e.newReq(nonceN(3))
	r.dev = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
	e.expect(e.do(r), 401, CodeUnknownDevice)
}

func TestDisabledMemberForbidden(t *testing.T) {
	e := newEnv(t, 0)
	if err := e.st.Update(context.Background(), func(q *store.Queries) error {
		return q.SetMemberStatus(context.Background(), memA, "disabled")
	}); err != nil {
		t.Fatal(err)
	}
	e.expect(e.do(e.newReq(nonceN(1))), 403, CodeMemberDisabled)
}

func TestMissingAndMalformedHeaders(t *testing.T) {
	e := newEnv(t, 0)
	for _, h := range []string{HeaderDevice, HeaderTs, HeaderNonce, HeaderSig, HeaderProto} {
		r := e.newReq(nonceN(1))
		r.mutate = func(hd http.Header) { hd.Del(h) }
		e.expect(e.do(r), 401, CodeMissingHeaders)
	}
	bad := map[string]string{
		HeaderDevice: "3F5952A5-FFB5-49F8-AFB5-C2F1E8415E7E",
		HeaderTs:     "+1796000000",
		HeaderNonce:  "AAAA",
		HeaderSig:    "AAAA",
		HeaderProto:  "01",
	}
	for h, v := range bad {
		r := e.newReq(nonceN(1))
		r.mutate = func(hd http.Header) { hd.Set(h, v) }
		e.expect(e.do(r), 401, CodeMissingHeaders)
	}
	// 重複ヘッダ
	r := e.newReq(nonceN(1))
	r.mutate = func(hd http.Header) { hd.Add(HeaderNonce, nonceN(2)) }
	e.expect(e.do(r), 401, CodeMissingHeaders)
}

func TestRateLimitWithClock(t *testing.T) {
	e := newEnv(t, 3)
	for i := 0; i < 3; i++ {
		e.expect(e.do(e.newReq(nonceN(i))), 200, "")
	}
	rec := e.do(e.newReq(nonceN(10)))
	e.expect(rec, 429, CodeRateLimited)
	if ra := rec.Header().Get("Retry-After"); ra != "60" {
		t.Fatalf("Retry-After = %q", ra)
	}
	e.clock.advance(30 * time.Second)
	rec = e.do(e.newReq(nonceN(11)))
	e.expect(rec, 429, CodeRateLimited)
	if ra := rec.Header().Get("Retry-After"); ra != "30" {
		t.Fatalf("Retry-After = %q", ra)
	}
	e.clock.advance(30 * time.Second) // 窓が明ける
	e.expect(e.do(e.newReq(nonceN(12))), 200, "")
}

func TestRateLimitIsPerAccount(t *testing.T) {
	e := newEnv(t, 1)
	e.addMember("cccccccc-cccc-cccc-cccc-cccccccccccc", "active")
	seed := make([]byte, 32)
	seed[0] = 11
	p2 := ed25519.NewKeyFromSeed(seed)
	e.addDevice("dddddddd-dddd-dddd-dddd-dddddddddddd", "cccccccc-cccc-cccc-cccc-cccccccccccc", "active", p2.Public().(ed25519.PublicKey))
	e.expect(e.do(e.newReq(nonceN(1))), 200, "")
	e.expect(e.do(e.newReq(nonceN(2))), 429, CodeRateLimited)
	r := e.newReq(nonceN(3))
	r.dev, r.priv = "dddddddd-dddd-dddd-dddd-dddddddddddd", p2
	e.expect(e.do(r), 200, "") // 別アカウントは影響されない
}

func TestRateLimiterUnit(t *testing.T) {
	c := &testClock{}
	c.set(1000)
	l := NewRateLimiter(2, 10*time.Second, c)
	for i := 0; i < 2; i++ {
		if ok, _ := l.Allow("k"); !ok {
			t.Fatal("拒否が早い")
		}
	}
	ok, wait := l.Allow("k")
	if ok || wait != 10*time.Second {
		t.Fatalf("ok=%v wait=%v", ok, wait)
	}
	if ok, _ := l.Allow("other"); !ok {
		t.Fatal("別キーが拒否された")
	}
	c.advance(10 * time.Second)
	if ok, _ := l.Allow("k"); !ok {
		t.Fatal("窓明けで許可されない")
	}
	if n := len(l.buckets); n > 2 {
		t.Fatalf("バケット %d", n)
	}
}

func TestBodyTooLarge(t *testing.T) {
	e := newEnv(t, 0)
	r := e.newReq(nonceN(1))
	r.body = strings.Repeat("a", MaxBodyBytes+1)
	e.expect(e.do(r), 413, CodeTooLarge)
}

func TestNoLibsodiumDependency(t *testing.T) {
	// 実体の検査は go list -deps(受け入れ条件)。ここでは公開鍵長の境界だけ確かめる。
	if VerifyRequest(make([]byte, 31), nil, make([]byte, 64)) || VerifyRequest(make([]byte, 32), nil, make([]byte, 63)) {
		t.Fatal("長さ違いが通った")
	}
}

// 署名の検証より前に IP 単位で数える。署名が不正な要求も数え、上限を超えたら 429。
func TestPreAuthLimitCountsBadSignatures(t *testing.T) {
	e := newEnv(t, 0)
	e.a = New(Config{Store: e.st, Clock: e.clock, PreAuthLimiter: NewRateLimiter(3, time.Minute, e.clock)})
	e.h = e.a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) }))
	for i := 1; i <= 3; i++ {
		bad := e.newReq(nonceN(i))
		bad.mutate = func(hd http.Header) { hd.Set(HeaderSig, base64.StdEncoding.EncodeToString(make([]byte, 64))) }
		e.expect(e.do(bad), 401, CodeBadSignature)
	}
	rec := e.do(e.newReq(nonceN(9)))
	e.expect(rec, 429, CodeRateLimited)
	if ra, err := strconv.Atoi(rec.Header().Get("Retry-After")); err != nil || ra < 1 || ra > 60 {
		t.Errorf("Retry-After = %q(1〜60 秒の整数)", rec.Header().Get("Retry-After"))
	}
	e.clock.set(nowUnix + 61)
	r := e.newReq(nonceN(10))
	e.expect(e.do(r), 200, "")
}
