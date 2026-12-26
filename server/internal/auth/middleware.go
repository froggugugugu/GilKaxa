package auth

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"time"

	"gilkaxa/server/internal/store"
)

// MaxBodyBytes は署名対象にする本文の上限(OpenAPI: 1 MiB)。
const MaxBodyBytes = 1 << 20

// DefaultWindow は時刻窓(±300 秒、付録 B.1)。
const DefaultWindow = 300 * time.Second

// Config は Authenticator の設定。
type Config struct {
	Store *store.Store
	// Clock が nil なら実時計。
	Clock store.Clock
	// Window が 0 なら DefaultWindow。
	Window time.Duration
	// Limiter が nil なら NewRateLimiter(RateLimit, RateWindow, Clock)。
	Limiter    *RateLimiter
	RateLimit  int
	RateWindow time.Duration
	// PreAuthLimiter は署名の検証より前に接続元 IP 単位で数える(署名が不正な要求も数える)。
	// nil なら NewRateLimiter(DefaultPreAuthRateLimit, DefaultRateWindow, Clock)。
	PreAuthLimiter *RateLimiter
	Logger         *slog.Logger
}

// Authenticator は署名認証の本体。
type Authenticator struct {
	st      *store.Store
	clock   store.Clock
	window  time.Duration
	limiter *RateLimiter
	preAuth *RateLimiter
	log     *slog.Logger
}

// New は Authenticator を作る。
func New(c Config) *Authenticator {
	if c.Clock == nil {
		c.Clock = store.SystemClock
	}
	if c.Window <= 0 {
		c.Window = DefaultWindow
	}
	if c.Limiter == nil {
		c.Limiter = NewRateLimiter(c.RateLimit, c.RateWindow, c.Clock)
	}
	if c.PreAuthLimiter == nil {
		c.PreAuthLimiter = NewRateLimiter(DefaultPreAuthRateLimit, DefaultRateWindow, c.Clock)
	}
	if c.Logger == nil {
		c.Logger = slog.New(slog.NewTextHandler(io.Discard, nil))
	}
	return &Authenticator{st: c.Store, clock: c.Clock, window: c.Window, limiter: c.Limiter, preAuth: c.PreAuthLimiter, log: c.Logger}
}

// Principal は検証済みの端末とメンバー。
type Principal struct {
	Device store.Device
	Member store.Member
}

type ctxKey struct{}

// FromContext は Require を通ったリクエストから Principal を取り出す。
func FromContext(ctx context.Context) (Principal, bool) {
	p, ok := ctx.Value(ctxKey{}).(Principal)
	return p, ok
}

// Require は署名認証を要求するミドルウェア。失敗は JSON(401 / 403 / 429 / 413 / 500)。
// 本文は署名のために読み切り、ハンドラには読み直せる形で渡す。
func (a *Authenticator) Require() func(http.Handler) http.Handler {
	return a.require(0)
}

// revokedPass は、無効化された端末を通す例外の種類(足し合わせる)。
type revokedPass int

const (
	passRecoveryWatch revokedPass = 1 << iota // 自分への進行中の要求が有る(M-3)
	passRecoveryUndo                          // 取り消せる完了が有り、無効化がその完了の時か後
)

// RequireRecoveryWatch は Require と同じだが、無効化された端末でも、持ち主への家族リカバリーの要求が進行中で、
// 無効化がその要求の開始の少し前(store.RecoveryRevokedDeviceGrace)より後なら通す(2026-12-25 人間の決定 M-3)。
// **復旧の状態の確認と停止の 2 つの口にだけ使う。** 通った端末は Principal.Device.Status が "revoked" のまま渡るので、
// ハンドラは、自分のアカウントへの要求の確認と停止だけを許す。それ以外の無効化された端末は、今までどおり 401 device_revoked。
func (a *Authenticator) RequireRecoveryWatch() func(http.Handler) http.Handler {
	return a.require(passRecoveryWatch)
}

// RequireRecoveryUndo は Require と同じだが、無効化された端末でも、持ち主に取り消せる家族リカバリーの完了(30 日以内)が有り、
// 端末の登録がその完了より前で、無効化がその完了の時か後なら通す(2026-12-25 人間の決定。乗っ取った相手が、
// 管理者として本人の端末を無効にしても、本人が取り消せるようにする)。**完了の取り消しの口にだけ使う。**
// 通った端末は Principal.Device.Status が "revoked" のまま渡る。完了より前に無効化された端末は、今までどおり 401 device_revoked。
func (a *Authenticator) RequireRecoveryUndo() func(http.Handler) http.Handler {
	return a.require(passRecoveryUndo)
}

// RequireRecoveryWatchOrUndo は、RequireRecoveryWatch と RequireRecoveryUndo のどちらかの条件で通す。
// **復旧の状態の確認の口にだけ使う**(止める要求と、取り消せる完了の両方を、そこで知るため)。
func (a *Authenticator) RequireRecoveryWatchOrUndo() func(http.Handler) http.Handler {
	return a.require(passRecoveryWatch | passRecoveryUndo)
}

func (a *Authenticator) require(recoveryWatch revokedPass) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// 署名の検証(DB 読み取り + Ed25519)より前に IP 単位で数える。tailscale の背後なので RemoteAddr だけを見る。
			if ok, wait := a.preAuth.Allow(RemoteIP(r)); !ok {
				writeError(w, rateLimited(wait))
				return
			}
			body, aerr := readBody(w, r)
			if aerr == nil {
				var p Principal
				if p, aerr = a.authenticate(r.Context(), r.Method, RequestURI(r), body, r.Header, recoveryWatch); aerr == nil {
					r.Body = io.NopCloser(bytes.NewReader(body))
					next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), ctxKey{}, p)))
					return
				}
			}
			writeError(w, aerr)
		})
	}
}

// Authenticate は 1 リクエストを検証する(ミドルウェアの本体。ハンドラ外から使うこともできる)。
func (a *Authenticator) Authenticate(ctx context.Context, method, pathAndQuery string, body []byte, h http.Header) (Principal, *Error) {
	return a.authenticate(ctx, method, pathAndQuery, body, h, 0)
}

func (a *Authenticator) authenticate(ctx context.Context, method, pathAndQuery string, body []byte, h http.Header, pass revokedPass) (Principal, *Error) {
	hd, aerr := ParseHeaders(h)
	if aerr != nil {
		return Principal{}, aerr
	}
	dev, err := a.st.R.GetDevice(ctx, hd.DeviceID)
	if errors.Is(err, store.ErrNotFound) {
		return Principal{}, unauthorized(CodeUnknownDevice, "unknown device")
	} else if err != nil {
		return Principal{}, a.internal(err)
	}
	now := a.clock.Now().Unix()
	if d := now - hd.Ts; d > int64(a.window/time.Second) || -d > int64(a.window/time.Second) {
		return Principal{}, unauthorized(CodeTsOutOfWindow, "timestamp out of window")
	}
	if !VerifyRequest(dev.SignPK, Canonical(method, pathAndQuery, body, hd.Ts, hd.Nonce, hd.Proto), hd.Sig) {
		return Principal{}, unauthorized(CodeBadSignature, "bad signature")
	}
	// 無効化は署名が正しい要求にだけ伝える(署名を持たない相手に端末の状態を教えない)。
	if dev.Status != "active" {
		watch := false
		if pass&passRecoveryWatch != 0 && dev.RevokedAt != nil {
			if watch, err = a.st.R.RevokedDeviceMayWatchRecovery(ctx, dev.MemberID, *dev.RevokedAt); err != nil {
				return Principal{}, a.internal(err)
			}
		}
		if !watch && pass&passRecoveryUndo != 0 && dev.RevokedAt != nil {
			if watch, err = a.st.R.RevokedDeviceMayUndoRecovery(ctx, dev.MemberID, dev.CreatedAt, *dev.RevokedAt); err != nil {
				return Principal{}, a.internal(err)
			}
		}
		if !watch {
			return Principal{}, unauthorized(CodeDeviceRevoked, "device revoked")
		}
	}
	// 署名が正しい場合だけ書く。ノンス記録と last_seen 更新は 1 トランザクション(無効化された端末の last_seen は進めない)。
	err = a.st.Update(ctx, func(q *store.Queries) error {
		if err := q.ConsumeNonce(ctx, dev.ID, hd.Nonce, hd.Ts); err != nil {
			return err
		}
		if dev.Status != "active" {
			return nil
		}
		return q.TouchDevice(ctx, dev.ID)
	})
	if errors.Is(err, store.ErrNonceReused) {
		return Principal{}, unauthorized(CodeNonceReused, "nonce already used")
	} else if err != nil {
		return Principal{}, a.internal(err)
	}
	m, err := a.st.R.GetMember(ctx, dev.MemberID)
	if err != nil {
		return Principal{}, a.internal(err)
	}
	if m.Status == "disabled" {
		return Principal{}, &Error{Status: http.StatusForbidden, Code: CodeMemberDisabled, Message: "member disabled"}
	}
	if ok, wait := a.limiter.Allow(m.ID); !ok {
		return Principal{}, rateLimited(wait)
	}
	return Principal{Device: dev, Member: m}, nil
}

func rateLimited(wait time.Duration) *Error {
	return &Error{Status: http.StatusTooManyRequests, Code: CodeRateLimited, Message: "rate limit exceeded",
		RetryAfter: int(wait / time.Second)}
}

// RemoteIP は接続元 IP(ポートを除く)。X-Forwarded-For は見ない。
func RemoteIP(r *http.Request) string {
	if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
		return host
	}
	return r.RemoteAddr
}

func (a *Authenticator) internal(err error) *Error {
	a.log.Error("auth: store error", "err", err)
	return &Error{Status: http.StatusInternalServerError, Code: CodeInternal, Message: "internal error"}
}

// RequestURI は送信された path+query をそのまま返す(再エンコードしない)。署名対象の組み立てで api も使う。
func RequestURI(r *http.Request) string {
	if r.RequestURI != "" {
		return r.RequestURI
	}
	return r.URL.RequestURI()
}

func readBody(w http.ResponseWriter, r *http.Request) ([]byte, *Error) {
	if r.Body == nil {
		return nil, nil
	}
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, MaxBodyBytes))
	if err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			return nil, &Error{Status: http.StatusRequestEntityTooLarge, Code: CodeTooLarge, Message: "request body too large"}
		}
		return nil, &Error{Status: http.StatusBadRequest, Code: "bad_request", Message: "could not read request body"}
	}
	return b, nil
}
