package api

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"time"
	"unicode/utf8"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// Limit は「window あたり limit 回」の制限。0 値は既定値になる。
type Limit struct {
	N      int
	Window time.Duration
}

// AuthLimits は T16 のエンドポイントのレート制限(【仮定】。ARCH A.4)。IP 単位は RemoteAddr の IP(X-Forwarded-For は見ない)。
// メンバー単位は未知のメンバー ID も同じ表で数える(存在を知らせないため)。
type AuthLimits struct {
	ChallengeIP, ChallengeMember                 Limit // /v1/auth/challenge: IP 30 回 / 10 分、メンバー 10 回 / 10 分
	EnrollIP, EnrollFail                         Limit // enroll-device: IP 30 回 / 10 分、メンバー単位で失敗 10 回 / 10 分
	RecoveryChallengeIP, RecoveryChallengeMember Limit // recovery-challenge: IP 10 回 / 10 分、メンバー 10 回 / 1 時間
	RecoverIP, RecoverFail                       Limit // recover: IP 10 回 / 10 分、メンバー単位で失敗 5 回 / 1 時間
	CredChangeFail                               Limit // PUT /v1/me/credentials の current_auth_sig の失敗: メンバー単位 5 回 / 1 時間
}

func (l Limit) or(n int, w time.Duration) Limit {
	if l.N <= 0 {
		l.N = n
	}
	if l.Window <= 0 {
		l.Window = w
	}
	return l
}

func (l AuthLimits) withDefaults() AuthLimits {
	const m10, h1 = 10 * time.Minute, time.Hour
	l.ChallengeIP = l.ChallengeIP.or(30, m10)
	l.ChallengeMember = l.ChallengeMember.or(10, m10)
	l.EnrollIP = l.EnrollIP.or(30, m10)
	l.EnrollFail = l.EnrollFail.or(10, m10)
	l.RecoveryChallengeIP = l.RecoveryChallengeIP.or(10, m10)
	l.RecoveryChallengeMember = l.RecoveryChallengeMember.or(10, h1)
	l.RecoverIP = l.RecoverIP.or(10, m10)
	l.RecoverFail = l.RecoverFail.or(5, h1)
	l.CredChangeFail = l.CredChangeFail.or(5, h1)
	return l
}

// EnrollDeps は T16 のモジュール(AuthEnrollModule / MeModule)の依存。
type EnrollDeps struct {
	Enroll *service.EnrollService
	// Auth は /v1/me 系の端末署名認証。
	Auth *auth.Authenticator
	// Secret は偽ソルト・偽 recovery_wrap の鍵(ops.LoadOrCreateServerSecret)。
	Secret []byte
	// Clock が nil なら実時計。
	Clock  store.Clock
	Limits AuthLimits
}

// defaultKDFParams は未知のメンバーに返す既定の kdf_params(ARCH A.2 の目標値)。
var defaultKDFParams = service.KDFParams{Alg: "argon2id13", OpsLimit: 3, MemLimit: 268435456}

type enrollHandler struct {
	EnrollDeps
	d Deps

	challengeIP, challengeMember, enrollIP *auth.RateLimiter
	rchallengeIP, rchallengeMember         *auth.RateLimiter
	recoverIP                              *auth.RateLimiter
	enrollFail, recoverFail, credFail      *auth.FailureLimiter
}

func newEnrollHandler(ed EnrollDeps, d Deps) *enrollHandler {
	if ed.Clock == nil {
		ed.Clock = store.SystemClock
	}
	l := ed.Limits.withDefaults()
	rl := func(x Limit) *auth.RateLimiter { return auth.NewRateLimiter(x.N, x.Window, ed.Clock) }
	fl := func(x Limit) *auth.FailureLimiter { return auth.NewFailureLimiter(x.N, x.Window, ed.Clock) }
	return &enrollHandler{
		EnrollDeps: ed, d: d,
		challengeIP: rl(l.ChallengeIP), challengeMember: rl(l.ChallengeMember), enrollIP: rl(l.EnrollIP),
		rchallengeIP: rl(l.RecoveryChallengeIP), rchallengeMember: rl(l.RecoveryChallengeMember), recoverIP: rl(l.RecoverIP),
		enrollFail: fl(l.EnrollFail), recoverFail: fl(l.RecoverFail), credFail: fl(l.CredChangeFail),
	}
}

// AuthEnrollModule は POST /v1/auth/challenge・/v1/auth/enroll-device・/v1/auth/recovery-challenge・/v1/auth/recover(T16)を登録する。
// 4 つとも署名ヘッダなし(本文の署名で認証する)。
func AuthEnrollModule(ed EnrollDeps) Module {
	return func(mux *http.ServeMux, d Deps) {
		h := newEnrollHandler(ed, d)
		mux.HandleFunc("POST /v1/auth/challenge", h.challenge)
		mux.HandleFunc("POST /v1/auth/enroll-device", h.enrollDevice)
		mux.HandleFunc("POST /v1/auth/recovery-challenge", h.recoveryChallenge)
		mux.HandleFunc("POST /v1/auth/recover", h.recover)
	}
}

// limited は制限に掛かったら 429 を書いて true を返す。
func limited(w http.ResponseWriter, ok bool, wait time.Duration) bool {
	if ok {
		return false
	}
	w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)))
	WriteError(w, http.StatusTooManyRequests, "rate_limited", "rate limit exceeded")
	return true
}

// rateLimited は l.Allow(key) が拒否なら 429 を書いて true を返す。
func rateLimited(w http.ResponseWriter, l *auth.RateLimiter, key string) bool {
	ok, wait := l.Allow(key)
	return limited(w, ok, wait)
}

// authFail は認証失敗の統一応答(401 bad_signature)。
func authFail(w http.ResponseWriter) {
	WriteError(w, http.StatusUnauthorized, "bad_signature", "bad signature")
}

type memberIDRequest struct {
	MemberID string `json:"member_id"`
}

func readMemberID(w http.ResponseWriter, r *http.Request) (string, bool) {
	body, ok := ReadBody(w, r)
	if !ok {
		return "", false
	}
	var req memberIDRequest
	if err := json.Unmarshal(body, &req); err != nil || !auth.IsLowerUUID(req.MemberID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid member_id")
		return "", false
	}
	return req.MemberID, true
}

type challengeResponse struct {
	Challenge string            `json:"challenge"`
	ExpiresAt int64             `json:"expires_at"`
	KDFSalt   string            `json:"kdf_salt"`
	KDFParams service.KDFParams `json:"kdf_params"`
}

type recoveryChallengeResponse struct {
	Challenge    string `json:"challenge"`
	ExpiresAt    int64  `json:"expires_at"`
	RecoveryWrap string `json:"recovery_wrap"`
}

// challenge は POST /v1/auth/challenge。未知のメンバーにも同じ形・同じ状態コードで偽ソルトを返す。
func (h *enrollHandler) challenge(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.challengeIP, remoteIP(r)) {
		return
	}
	id, ok := readMemberID(w, r)
	if !ok {
		return
	}
	if rateLimited(w, h.challengeMember, id) {
		return
	}
	ic, err := h.Enroll.IssueChallenge(r.Context(), store.ChallengeEnroll, id)
	if err != nil {
		h.internal(w, "challenge", err)
		return
	}
	resp := challengeResponse{Challenge: b64(ic.Challenge), ExpiresAt: ic.ExpiresAt}
	if ic.Known {
		resp.KDFSalt = b64(ic.Member.KDFSalt)
		var p service.KDFParams
		if err := json.Unmarshal([]byte(ic.Member.KDFParams), &p); err != nil {
			h.internal(w, "challenge kdf_params", err)
			return
		}
		resp.KDFParams = p
	} else {
		resp.KDFSalt = b64(auth.FakeSalt(h.Secret, id))
		resp.KDFParams = defaultKDFParams
	}
	WriteJSON(w, http.StatusOK, resp)
}

// recoveryChallenge は POST /v1/auth/recovery-challenge。未知のメンバーには保存せず偽の recovery_wrap を返す。
func (h *enrollHandler) recoveryChallenge(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.rchallengeIP, remoteIP(r)) {
		return
	}
	id, ok := readMemberID(w, r)
	if !ok {
		return
	}
	if rateLimited(w, h.rchallengeMember, id) {
		return
	}
	ic, err := h.Enroll.IssueChallenge(r.Context(), store.ChallengeRecover, id)
	if err != nil {
		h.internal(w, "recovery-challenge", err)
		return
	}
	wrap := auth.FakeRecoveryWrap(h.Secret, id)
	if ic.Known {
		wrap = ic.Member.RecoveryWrap
	}
	WriteJSON(w, http.StatusOK, recoveryChallengeResponse{Challenge: b64(ic.Challenge), ExpiresAt: ic.ExpiresAt, RecoveryWrap: b64(wrap)})
}

// ---- 本文の解析 ----

type deviceInfoBody struct {
	ID     string `json:"id"`
	SignPK string `json:"sign_pk"`
	Name   string `json:"name"`
}

// parsed は enroll-device / recover の共通部分(形式の検証済み)。
type parsedEnroll struct {
	in              service.EnrollInput
	challengeB64    string
	deviceSignPKB64 string
	sig             []byte
}

func (d deviceInfoBody) valid() bool {
	n := utf8.RuneCountInString(d.Name)
	return auth.IsLowerUUID(d.ID) && utf8.ValidString(d.Name) && n >= 1 && n <= maxNameRunes
}

func parseEnrollCommon(memberID, challenge, signature string, dev deviceInfoBody) (parsedEnroll, string) {
	var p parsedEnroll
	if !auth.IsLowerUUID(memberID) || !dev.valid() {
		return p, "invalid id or device"
	}
	ch, ok1 := b64Fixed(challenge, 32)
	sig, ok2 := b64Fixed(signature, ed25519.SignatureSize)
	pk, ok3 := b64Fixed(dev.SignPK, ed25519.PublicKeySize)
	if !ok1 || !ok2 || !ok3 {
		return p, "invalid binary field"
	}
	p.in = service.EnrollInput{MemberID: memberID, Challenge: ch, DeviceID: dev.ID, DeviceName: dev.Name, DeviceSignPK: pk}
	p.challengeB64, p.deviceSignPKB64, p.sig = challenge, dev.SignPK, sig
	return p, ""
}

type enrollRequest struct {
	MemberID  string         `json:"member_id"`
	Challenge string         `json:"challenge"`
	Signature string         `json:"signature"`
	Device    deviceInfoBody `json:"device"`
}

func parseEnrollRequest(body []byte) (parsedEnroll, string) {
	var req enrollRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return parsedEnroll{}, "malformed JSON body"
	}
	return parseEnrollCommon(req.MemberID, req.Challenge, req.Signature, req.Device)
}

type credentialsBody struct {
	KDFSalt       string    `json:"kdf_salt"`
	KDFParams     kdfParams `json:"kdf_params"`
	AccountAuthPK string    `json:"account_auth_pk"`
	EWrap         string    `json:"e_wrap_personal_sk"`
	AdminSignWrap *string   `json:"admin_sign_wrap"`
}

// parse は形式を検証し、サービス入力と canonical(auth.CredentialsCanonical)を返す。
func (c *credentialsBody) parse() (service.NewCredentials, string, bool) {
	var out service.NewCredentials
	if c.KDFParams.Alg != "argon2id13" || c.KDFParams.OpsLimit < 1 || c.KDFParams.MemLimit < 8192 {
		return out, "", false
	}
	var ok [3]bool
	out.KDFSalt, ok[0] = b64Fixed(c.KDFSalt, 16)
	out.AccountAuthPK, ok[1] = b64Fixed(c.AccountAuthPK, 32)
	out.EWrap, ok[2] = b64Max(c.EWrap, maxOpaqueBlobLen)
	if !ok[0] || !ok[1] || !ok[2] {
		return out, "", false
	}
	adminB64 := ""
	if c.AdminSignWrap != nil {
		var good bool
		if out.AdminSignWrap, good = b64Fixed(*c.AdminSignWrap, wrapLen); !good {
			return out, "", false
		}
		adminB64 = *c.AdminSignWrap
	}
	out.KDFParams = service.KDFParams{Alg: c.KDFParams.Alg, OpsLimit: c.KDFParams.OpsLimit, MemLimit: c.KDFParams.MemLimit}
	return out, auth.CredentialsCanonical(c.KDFSalt, c.KDFParams.Alg, c.KDFParams.OpsLimit, c.KDFParams.MemLimit, c.AccountAuthPK, c.EWrap, adminB64), true
}

type recoverRequest struct {
	enrollRequest
	Credentials *credentialsBody `json:"credentials"`
}

// parsedRecover は recover の形式検証済み入力。
type parsedRecover struct {
	parsedEnroll
	creds          service.NewCredentials
	credsCanonical string
}

func parseRecoverRequest(body []byte) (parsedRecover, string) {
	var req recoverRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return parsedRecover{}, "malformed JSON body"
	}
	// encoding/json は埋め込み構造体のフィールドを昇格させるため、そのまま読める。
	pe, msg := parseEnrollCommon(req.MemberID, req.Challenge, req.Signature, req.Device)
	if msg != "" {
		return parsedRecover{}, msg
	}
	if req.Credentials == nil {
		return parsedRecover{}, "credentials is required"
	}
	creds, canon, ok := req.Credentials.parse()
	if !ok {
		return parsedRecover{}, "invalid credentials"
	}
	return parsedRecover{parsedEnroll: pe, creds: creds, credsCanonical: canon}, ""
}

// ---- enroll-device / recover ----

func (h *enrollHandler) enrollDevice(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.enrollIP, remoteIP(r)) {
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	p, msg := parseEnrollRequest(body)
	if msg != "" {
		WriteError(w, http.StatusBadRequest, "bad_request", msg)
		return
	}
	key := p.in.MemberID
	// 判定と枠の確保を 1 回で行う(同時要求で上限をすり抜けさせない)。認証失敗以外は枠を返す。
	res, ok, wait := h.enrollFail.Reserve(key)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	m, err := h.Enroll.Enroll(r.Context(), p.in, func(m store.Member) bool {
		return auth.VerifyEnroll(m.AccountAuthPK, p.in.MemberID, p.challengeB64, p.in.DeviceID, p.deviceSignPKB64, p.sig)
	})
	switch {
	case err == nil:
		var admin any
		if len(m.AdminSignWrap) > 0 {
			admin = b64(m.AdminSignWrap)
		}
		WriteJSON(w, http.StatusOK, map[string]any{
			"device_id": p.in.DeviceID, "e_wrap_personal_sk": b64(m.EWrapPersonalSK), "admin_sign_wrap": admin, "member": memberPublicT15(m),
		})
	case errors.Is(err, service.ErrAuthFailed):
		failed = true
		authFail(w)
	default:
		h.failCommon(w, "enroll-device", err)
	}
}

func (h *enrollHandler) recover(w http.ResponseWriter, r *http.Request) {
	if rateLimited(w, h.recoverIP, remoteIP(r)) {
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	p, msg := parseRecoverRequest(body)
	if msg != "" {
		WriteError(w, http.StatusBadRequest, "bad_request", msg)
		return
	}
	key := p.in.MemberID
	// 失敗が上限に達したメンバーは、正しい署名でも 429(未知のメンバーも同じ表で数えるので区別できない)。
	res, ok, wait := h.recoverFail.Reserve(key)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	m, err := h.Enroll.Recover(r.Context(), service.RecoverInput{EnrollInput: p.in, Credentials: p.creds}, func(m store.Member) bool {
		return auth.VerifyRecover(m.RecoveryAuthPK, p.in.MemberID, p.challengeB64, p.in.DeviceID, p.deviceSignPKB64, p.credsCanonical, p.sig)
	})
	switch {
	case err == nil:
		WriteJSON(w, http.StatusOK, map[string]any{"device_id": p.in.DeviceID, "member": memberPublicT15(m)})
	case errors.Is(err, service.ErrAuthFailed):
		failed = true
		authFail(w)
	default:
		h.failCommon(w, "recover", err)
	}
}

// failCommon は署名が正しいときにだけ到達するエラーを書く。
func (h *enrollHandler) failCommon(w http.ResponseWriter, what string, err error) {
	var ie *service.InputError
	switch {
	case errors.Is(err, service.ErrMemberDisabled):
		WriteError(w, http.StatusForbidden, "member_disabled", "member disabled")
	case errors.Is(err, service.ErrIDConflict):
		WriteError(w, http.StatusConflict, "already_exists", "id already exists")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.internal(w, what, err)
	}
}

func (h *enrollHandler) internal(w http.ResponseWriter, what string, err error) {
	if h.d.Logger != nil {
		h.d.Logger.Error("auth request failed", "endpoint", what, "err", err)
	}
	WriteError(w, http.StatusInternalServerError, "internal", "internal error")
}

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }
