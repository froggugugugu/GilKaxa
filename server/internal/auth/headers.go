package auth

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"net/http"
	"strconv"
)

// ヘッダ名。
const (
	HeaderDevice = "X-GK-Device"
	HeaderTs     = "X-GK-Ts"
	HeaderNonce  = "X-GK-Nonce"
	HeaderSig    = "X-GK-Sig"
	HeaderProto  = "X-GK-Proto"
)

// Headers は解析済みの署名ヘッダ。Nonce は canonical に入れるため文字列のまま持つ。
type Headers struct {
	DeviceID string
	Ts       int64
	Nonce    string // 16 バイトの標準 Base64(24 文字)
	Sig      []byte // 64 バイト
	Proto    int64
}

// ParseHeaders は 5 つのヘッダを厳密に解析する。欠落・重複・形式違反は 401 missing_auth_headers。
// 受理する形は OpenAPI に合わせる(UUID は小文字ハイフン区切り、ts / proto は正規の 10 進、
// nonce は 16 バイトの標準 Base64 パディングあり、sig は 64 バイトの同 Base64)。
func ParseHeaders(h http.Header) (Headers, *Error) {
	bad := func(what string) (Headers, *Error) {
		return Headers{}, unauthorized(CodeMissingHeaders, "missing or malformed "+what+" header")
	}
	get := func(name string) (string, bool) {
		v := h.Values(name)
		if len(v) != 1 || v[0] == "" {
			return "", false
		}
		return v[0], true
	}
	var out Headers
	dev, ok := get(HeaderDevice)
	if !ok || !IsLowerUUID(dev) {
		return bad(HeaderDevice)
	}
	out.DeviceID = dev
	tsS, ok := get(HeaderTs)
	if !ok {
		return bad(HeaderTs)
	}
	ts, ok := parseCanonicalInt(tsS)
	if !ok {
		return bad(HeaderTs)
	}
	out.Ts = ts
	nonce, ok := get(HeaderNonce)
	if !ok || !validBase64Len(nonce, 16) {
		return bad(HeaderNonce)
	}
	out.Nonce = nonce
	sigS, ok := get(HeaderSig)
	if !ok || !validBase64Len(sigS, ed25519.SignatureSize) {
		return bad(HeaderSig)
	}
	out.Sig, _ = base64.StdEncoding.Strict().DecodeString(sigS)
	protoS, ok := get(HeaderProto)
	if !ok {
		return bad(HeaderProto)
	}
	proto, ok := parseCanonicalInt(protoS)
	if !ok || proto < 0 {
		return bad(HeaderProto)
	}
	out.Proto = proto
	return out, nil
}

// parseCanonicalInt は strconv.FormatInt で往復できる整数だけを受理する(先頭の + / 0 / 空白を拒否)。
func parseCanonicalInt(s string) (int64, bool) {
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil || strconv.FormatInt(n, 10) != s {
		return 0, false
	}
	return n, true
}

func validBase64Len(s string, rawLen int) bool {
	b, err := base64.StdEncoding.Strict().DecodeString(s)
	return err == nil && len(b) == rawLen && base64.StdEncoding.EncodeToString(b) == s
}

// IsLowerUUID は小文字ハイフン区切りの UUID(OpenAPI の Uuid)だけを受理する。api など他パッケージもこれを使う。
func IsLowerUUID(s string) bool {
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

// Canonical は署名対象を組み立てる(付録 B.1):
// method \n path+query \n hex(sha256(body)) \n ts \n nonce \n proto(末尾改行なし)。
func Canonical(method, pathAndQuery string, body []byte, ts int64, nonceB64 string, proto int64) []byte {
	sum := sha256.Sum256(body)
	out := make([]byte, 0, len(method)+len(pathAndQuery)+64+len(nonceB64)+48)
	out = append(out, method...)
	out = append(out, '\n')
	out = append(out, pathAndQuery...)
	out = append(out, '\n')
	out = append(out, hex.EncodeToString(sum[:])...)
	out = append(out, '\n')
	out = strconv.AppendInt(out, ts, 10)
	out = append(out, '\n')
	out = append(out, nonceB64...)
	out = append(out, '\n')
	out = strconv.AppendInt(out, proto, 10)
	return out
}

// VerifyRequest は端末の署名公開鍵 pk(32 バイト)で canonical への署名を検証する。
func VerifyRequest(pk, canonical, sig []byte) bool {
	if len(pk) != ed25519.PublicKeySize || len(sig) != ed25519.SignatureSize {
		return false
	}
	return ed25519.Verify(pk, canonical, sig)
}

// EnrollMessage は enroll-device の account_auth 署名の対象:
// "GKX-ENROLL-v1" \n member_id \n challenge_b64 \n device_id \n device_sign_pk_b64。
func EnrollMessage(memberID, challengeB64, deviceID, deviceSignPKB64 string) []byte {
	return []byte("GKX-ENROLL-v1\n" + memberID + "\n" + challengeB64 + "\n" + deviceID + "\n" + deviceSignPKB64)
}

// VerifyEnroll は account_auth 公開鍵 authPK で enroll-device の署名を検証する(T16 向け)。
func VerifyEnroll(authPK []byte, memberID, challengeB64, deviceID, deviceSignPKB64 string, sig []byte) bool {
	return VerifyRequest(authPK, EnrollMessage(memberID, challengeB64, deviceID, deviceSignPKB64), sig)
}
