package api

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 未認証の redeem に対する IP 単位のレート制限の既定値(試行はすべて数える。【仮定】10 回 / 分)。
const (
	DefaultRedeemRateLimit  = 10
	DefaultRedeemRateWindow = time.Minute
)

// OnboardingDeps は T15 のモジュール(InvitesModule / AdminMembersModule)の依存。main から NewRouter の追加モジュールとして渡す。
type OnboardingDeps struct {
	Members *service.MemberService
	Invites *service.InviteService
	// Auth は /v1/admin/* の署名認証。
	Auth *auth.Authenticator
	// Clock が nil なら実時計。redeem の時刻窓の判定に使う。
	Clock store.Clock
	// Window が 0 なら auth.DefaultWindow(±300 秒)。
	Window time.Duration
	// RedeemLimiter が nil なら 10 回 / 分の IP 単位(NewRateLimiter(DefaultRedeemRateLimit, DefaultRedeemRateWindow, Clock))。
	RedeemLimiter *auth.RateLimiter
}

// InvitesModule は POST /v1/invites/{token}/redeem を登録するモジュール。
func InvitesModule(od OnboardingDeps) Module {
	if od.Clock == nil {
		od.Clock = store.SystemClock
	}
	if od.Window <= 0 {
		od.Window = auth.DefaultWindow
	}
	if od.RedeemLimiter == nil {
		od.RedeemLimiter = auth.NewRateLimiter(DefaultRedeemRateLimit, DefaultRedeemRateWindow, od.Clock)
	}
	return func(mux *http.ServeMux, d Deps) {
		h := &redeemHandler{OnboardingDeps: od, d: d}
		mux.HandleFunc("POST /v1/invites/{token}/redeem", h.redeem)
	}
}

type redeemHandler struct {
	OnboardingDeps
	d Deps
}

type redeemRequest struct {
	MemberID       string    `json:"member_id"`
	DisplayName    string    `json:"display_name"`
	PersonalPK     string    `json:"personal_pk"`
	AccountAuthPK  string    `json:"account_auth_pk"`
	KDFSalt        string    `json:"kdf_salt"`
	KDFParams      kdfParams `json:"kdf_params"`
	EWrap          string    `json:"e_wrap_personal_sk"`
	AdminSignWrap  *string   `json:"admin_sign_wrap"`
	RecoveryWrap   string    `json:"recovery_wrap"`
	RecoveryAuthPK string    `json:"recovery_auth_pk"`
	Device         struct {
		ID     string `json:"id"`
		SignPK string `json:"sign_pk"`
		Name   string `json:"name"`
	} `json:"device"`
	PersonalVault struct {
		ID        string `json:"id"`
		MetaBlob  string `json:"meta_blob"`
		WrappedVK string `json:"wrapped_vk"`
	} `json:"personal_vault"`
}

type kdfParams struct {
	Alg      string `json:"alg"`
	OpsLimit int64  `json:"opslimit"`
	MemLimit int64  `json:"memlimit"`
}

const (
	// 封筒(nonce 24 ‖ XChaCha20-Poly1305。32 バイトの秘密を包むと 72 バイト)と crypto_box_seal(32 バイトの鍵で 80 バイト)の長さ。
	wrapLen          = 72
	sealedVKLen      = 80
	maxOpaqueBlobLen = 64 << 10 // meta_blob / e_wrap の上限【仮定】
	maxNameRunes     = 100
)

func (h *redeemHandler) redeem(w http.ResponseWriter, r *http.Request) {
	// 1. 未認証なので最初に IP 単位で数える。tailscale の背後なので X-Forwarded-For は信用せず RemoteAddr だけを見る。
	if ok, wait := h.RedeemLimiter.Allow(remoteIP(r)); !ok {
		w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)))
		WriteError(w, http.StatusTooManyRequests, "rate_limited", "rate limit exceeded")
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req redeemRequest
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	token := pathSegment(r, "/v1/invites/", "/redeem")
	if len(token) < 16 || len(token) > 128 {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid token")
		return
	}
	in, msg := req.toInput(token)
	if msg != "" {
		WriteError(w, http.StatusBadRequest, "bad_request", msg)
		return
	}
	// 2. 端末署名(未登録の端末なので本文の sign_pk で検証する)。
	hd, aerr := auth.ParseHeaders(r.Header)
	if aerr != nil {
		WriteError(w, aerr.Status, aerr.Code, aerr.Message)
		return
	}
	if hd.DeviceID != in.DeviceID {
		WriteError(w, http.StatusUnauthorized, "unknown_device", "unknown device")
		return
	}
	win := int64(h.Window / time.Second)
	if d := h.Clock.Now().Unix() - hd.Ts; d > win || -d > win {
		WriteError(w, http.StatusUnauthorized, "ts_out_of_window", "timestamp out of window")
		return
	}
	canon := auth.Canonical(r.Method, requestURI(r), body, hd.Ts, hd.Nonce, hd.Proto)
	if !auth.VerifyRequest(in.DeviceSignPK, canon, hd.Sig) {
		WriteError(w, http.StatusUnauthorized, "bad_signature", "bad signature")
		return
	}
	in.Nonce, in.Ts = hd.Nonce, hd.Ts
	// 3. 登録。
	res, err := h.Members.Redeem(r.Context(), in)
	var ie *service.InputError
	switch {
	case err == nil:
		WriteJSON(w, http.StatusCreated, map[string]any{
			"member_id": res.MemberID, "device_id": res.DeviceID, "personal_vault_id": res.PersonalVaultID,
			"role": res.Role, "status": res.Status,
		})
	case errors.Is(err, service.ErrInviteInvalid):
		WriteError(w, http.StatusForbidden, "invite_invalid", "invite is not valid")
	case errors.Is(err, service.ErrAdminExists):
		WriteError(w, http.StatusConflict, "admin_exists", "an admin already exists")
	case errors.Is(err, service.ErrIDConflict):
		WriteError(w, http.StatusConflict, "already_exists", "id already exists")
	case errors.Is(err, service.ErrNonceReused):
		WriteError(w, http.StatusUnauthorized, "nonce_reused", "nonce already used")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.d.Logger.Error("redeem failed", "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

// toInput は形式を検証してサービス入力にする。不正なら 400 用の定型文を返す(内容は含めない)。
func (q *redeemRequest) toInput(token string) (service.RedeemInput, string) {
	var in service.RedeemInput
	in.Token = token
	if !validUUID(q.MemberID) || !validUUID(q.Device.ID) || !validUUID(q.PersonalVault.ID) {
		return in, "invalid id"
	}
	if n := utf8.RuneCountInString(q.DisplayName); !utf8.ValidString(q.DisplayName) || n < 1 || n > maxNameRunes {
		return in, "invalid display_name"
	}
	if n := utf8.RuneCountInString(q.Device.Name); !utf8.ValidString(q.Device.Name) || n < 1 || n > maxNameRunes {
		return in, "invalid device name"
	}
	if q.KDFParams.Alg != "argon2id13" || q.KDFParams.OpsLimit < 1 || q.KDFParams.MemLimit < 8192 {
		return in, "invalid kdf_params"
	}
	var ok [9]bool
	in.PersonalPK, ok[0] = b64Fixed(q.PersonalPK, 32)
	in.AccountAuthPK, ok[1] = b64Fixed(q.AccountAuthPK, 32)
	in.KDFSalt, ok[2] = b64Fixed(q.KDFSalt, 16)
	in.DeviceSignPK, ok[3] = b64Fixed(q.Device.SignPK, ed25519.PublicKeySize)
	in.WrappedVK, ok[4] = b64Fixed(q.PersonalVault.WrappedVK, sealedVKLen)
	in.EWrapPersonalSK, ok[5] = b64Max(q.EWrap, maxOpaqueBlobLen)
	in.VaultMetaBlob, ok[6] = b64Max(q.PersonalVault.MetaBlob, maxOpaqueBlobLen)
	in.RecoveryWrap, ok[7] = b64Max(q.RecoveryWrap, maxOpaqueBlobLen)
	in.RecoveryAuthPK, ok[8] = b64Fixed(q.RecoveryAuthPK, ed25519.PublicKeySize)
	for _, v := range ok {
		if !v {
			return in, "invalid binary field"
		}
	}
	if q.AdminSignWrap != nil {
		if in.AdminSignWrap, ok[0] = b64Fixed(*q.AdminSignWrap, wrapLen); !ok[0] {
			return in, "invalid admin_sign_wrap"
		}
	}
	in.MemberID, in.DisplayName = q.MemberID, q.DisplayName
	in.KDFParams = service.KDFParams{Alg: q.KDFParams.Alg, OpsLimit: q.KDFParams.OpsLimit, MemLimit: q.KDFParams.MemLimit}
	in.DeviceID, in.DeviceName = q.Device.ID, q.Device.Name
	in.VaultID = q.PersonalVault.ID
	return in, ""
}

// remoteIP は接続元 IP(ポートを除く)。X-Forwarded-For は見ない。
func remoteIP(r *http.Request) string {
	if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
		return host
	}
	return r.RemoteAddr
}

// b64Fixed は標準 Base64(パディングあり・正規形)を復号し、長さが n バイトちょうどのときだけ ok。
func b64Fixed(s string, n int) ([]byte, bool) {
	b, ok := b64Max(s, n)
	return b, ok && len(b) == n
}

// b64Max は標準 Base64(パディングあり・正規形)を復号し、1 バイト以上 max バイト以下のときだけ ok。
func b64Max(s string, max int) ([]byte, bool) {
	b, err := base64.StdEncoding.Strict().DecodeString(s)
	if err != nil || len(b) == 0 || len(b) > max || base64.StdEncoding.EncodeToString(b) != s {
		return nil, false
	}
	return b, true
}

// validUUID は小文字ハイフン区切りの UUID(OpenAPI の Uuid)だけを受理する。
func validUUID(s string) bool {
	if len(s) != 36 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return false
			}
		default:
			if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
				return false
			}
		}
	}
	return true
}

// requestURI は送信された path+query をそのまま返す(auth と同じ。再エンコードしない)。
func requestURI(r *http.Request) string {
	if r.RequestURI != "" {
		return r.RequestURI
	}
	return r.URL.RequestURI()
}

// pathSegment は r.URL.Path から prefix と suffix の間の 1 区間を返す(区間に "/" を含むなら空)。
// NewRouter は mux.Handler で選んだハンドラを直接呼ぶため r.PathValue が空になる。パターンが
// "METHOD <prefix>{x}<suffix>" なので prefix / suffix は必ず付いている。
func pathSegment(r *http.Request, prefix, suffix string) string {
	p := strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, prefix), suffix)
	if strings.Contains(p, "/") {
		return ""
	}
	return p
}
