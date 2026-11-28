package auth

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"strconv"
	"sync"
	"time"

	"golang.org/x/crypto/blake2b"

	"gilkaxa/server/internal/store"
)

// 署名対象の組み立て(T16)。形式の正は protocol/vectors/(recover_signature / credentials_change / auth_challenge)。

// CredentialsCanonical は recover と credentials_change が束縛する新しい資格情報の canonical:
// kdf_salt_b64・"alg:opslimit:memlimit"・account_auth_pk_b64・e_wrap_b64・admin_sign_wrap_b64(無ければ空)を LF で連結する。
func CredentialsCanonical(kdfSaltB64, alg string, opsLimit, memLimit int64, accountAuthPKB64, eWrapB64, adminSignWrapB64 string) string {
	return kdfSaltB64 + "\n" + alg + ":" + strconv.FormatInt(opsLimit, 10) + ":" + strconv.FormatInt(memLimit, 10) + "\n" +
		accountAuthPKB64 + "\n" + eWrapB64 + "\n" + adminSignWrapB64
}

// RecoveryCanonical は復旧コード作り直しの canonical: recovery_wrap_b64 と recovery_auth_pk_b64 を LF で連結する。
func RecoveryCanonical(recoveryWrapB64, recoveryAuthPKB64 string) string {
	return recoveryWrapB64 + "\n" + recoveryAuthPKB64
}

func sha256Hex(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

// RecoverMessage は recover の署名対象:
// "GKX-RECOVER-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64 ‖ "\n" ‖ sha256hex(credentials canonical)。
func RecoverMessage(memberID, challengeB64, deviceID, deviceSignPKB64, credentialsCanonical string) []byte {
	return []byte("GKX-RECOVER-v1\n" + memberID + "\n" + challengeB64 + "\n" + deviceID + "\n" + deviceSignPKB64 + "\n" + sha256Hex(credentialsCanonical))
}

// VerifyRecover は recovery_auth_pk(K_rc_auth の公開鍵)で recover の署名を検証する。
func VerifyRecover(recoveryAuthPK []byte, memberID, challengeB64, deviceID, deviceSignPKB64, credentialsCanonical string, sig []byte) bool {
	return VerifyRequest(recoveryAuthPK, RecoverMessage(memberID, challengeB64, deviceID, deviceSignPKB64, credentialsCanonical), sig)
}

// CredChangeMessage は PUT /v1/me/credentials の current_auth_sig の署名対象:
// "GKX-CREDCHANGE-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖ sha256hex(credentials canonical) ‖ "\n" ‖ sha256hex(recovery canonical)。
// 無い側の canonical は空文字列として SHA-256 を取る。
func CredChangeMessage(memberID, deviceID, credentialsCanonical, recoveryCanonical string) []byte {
	return []byte("GKX-CREDCHANGE-v1\n" + memberID + "\n" + deviceID + "\n" + sha256Hex(credentialsCanonical) + "\n" + sha256Hex(recoveryCanonical))
}

// VerifyCredChange は現在の account_auth_pk で current_auth_sig を検証する。
func VerifyCredChange(accountAuthPK []byte, memberID, deviceID, credentialsCanonical, recoveryCanonical string, sig []byte) bool {
	return VerifyRequest(accountAuthPK, CredChangeMessage(memberID, deviceID, credentialsCanonical, recoveryCanonical), sig)
}

// FakeSalt は未知のメンバーに返す偽ソルト: BLAKE2b-128(key = secret, "GKX-FAKESALT-v1" ‖ member_id)。
func FakeSalt(secret []byte, memberID string) []byte {
	h, err := blake2b.New(16, secret)
	if err != nil {
		panic(err) // secret が 64 バイト超のときだけ(呼び出し側は 32 バイト)
	}
	h.Write([]byte("GKX-FAKESALT-v1" + memberID))
	return h.Sum(nil)
}

// FakeRecoveryWrap は未知のメンバーに返す偽 recovery_wrap。長さは SHA-256(member_id) の最終バイトの最下位ビットが 1 なら 104、0 なら 72。
// 本体は BLAKE2b-512(key = secret, "GKX-FAKERECOVERY-v1" ‖ member_id ‖ 0x00) ‖ BLAKE2b-512(同 ‖ 0x01) の先頭。
func FakeRecoveryWrap(secret []byte, memberID string) []byte {
	n := 72
	if sum := sha256.Sum256([]byte(memberID)); sum[31]&1 == 1 {
		n = 104
	}
	out := make([]byte, 0, 128)
	for i := byte(0); i < 2; i++ {
		h, err := blake2b.New512(secret)
		if err != nil {
			panic(err)
		}
		h.Write([]byte("GKX-FAKERECOVERY-v1" + memberID))
		h.Write([]byte{i})
		out = h.Sum(out)
	}
	return out[:n]
}

// ConstantTimeEqual は秘密に近い値の比較用。
func ConstantTimeEqual(a, b []byte) bool { return subtle.ConstantTimeCompare(a, b) == 1 }

// FailureLimiter は「失敗した回数」だけを数える固定窓の制限(メモリ内。再起動で消える)。
// Check で上限に達していれば拒否し(正しい署名でも通さない)、失敗のたびに Fail で数える。時計は注入。
type FailureLimiter struct {
	limit  int
	window time.Duration
	clock  store.Clock

	mu      sync.Mutex
	buckets map[string]*bucket
	lastGC  time.Time
}

// NewFailureLimiter は window あたり limit 回の失敗まで許す。clock が nil なら実時計。
func NewFailureLimiter(limit int, window time.Duration, clock store.Clock) *FailureLimiter {
	if clock == nil {
		clock = store.SystemClock
	}
	return &FailureLimiter{limit: limit, window: window, clock: clock, buckets: map[string]*bucket{}}
}

func (f *FailureLimiter) gc(now time.Time) {
	if now.Sub(f.lastGC) >= f.window {
		for k, b := range f.buckets {
			if now.Sub(b.start) >= f.window {
				delete(f.buckets, k)
			}
		}
		f.lastGC = now
	}
}

// Check は key が上限に達していなければ ok=true。達していれば再試行までの秒数(最小 1)を返す。数えは増やさない。
func (f *FailureLimiter) Check(key string) (ok bool, retryAfter time.Duration) {
	now := f.clock.Now()
	f.mu.Lock()
	defer f.mu.Unlock()
	f.gc(now)
	b := f.buckets[key]
	if b == nil || now.Sub(b.start) >= f.window || b.n < f.limit {
		return true, 0
	}
	wait := b.start.Add(f.window).Sub(now)
	if wait < time.Second {
		wait = time.Second
	}
	return false, wait.Truncate(time.Second) + ceilSecond(wait)
}

// Fail は key の失敗を 1 回数える。
func (f *FailureLimiter) Fail(key string) {
	now := f.clock.Now()
	f.mu.Lock()
	defer f.mu.Unlock()
	f.gc(now)
	b := f.buckets[key]
	if b == nil || now.Sub(b.start) >= f.window {
		b = &bucket{start: now}
		f.buckets[key] = b
	}
	b.n++
}
