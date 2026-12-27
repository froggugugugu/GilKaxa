package auth

import (
	"encoding/json"
	"net/http"
	"strconv"
)

// Error は認証失敗。HTTP ステータスと error.code を持つ。
type Error struct {
	Status  int
	Code    string
	Message string
	// RetryAfter は 429 のときの再試行までの秒数。
	RetryAfter int
}

func (e *Error) Error() string { return e.Code + ": " + e.Message }

// error.code(OpenAPI の Unauthorized / Forbidden / RateLimited)。
const (
	CodeMissingHeaders = "missing_auth_headers"
	CodeUnknownDevice  = "unknown_device"
	CodeDeviceRevoked  = "device_revoked"
	CodeTsOutOfWindow  = "ts_out_of_window"
	CodeNonceReused    = "nonce_reused"
	CodeBadSignature   = "bad_signature"
	CodeMemberDisabled = "member_disabled"
	CodeRateLimited    = "rate_limited"
	CodeTooLarge       = "payload_too_large"
	CodeInternal       = "internal"
)

func unauthorized(code, msg string) *Error {
	return &Error{Status: http.StatusUnauthorized, Code: code, Message: msg}
}

// writeError は {"error":{"code","message"}} を返す(internal/api と同じ形式。import 循環を避けて複製)。
func writeError(w http.ResponseWriter, e *Error) {
	b, _ := json.Marshal(map[string]any{"error": map[string]string{"code": e.Code, "message": e.Message}})
	h := w.Header()
	h.Set("Content-Type", "application/json")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Cache-Control", "no-store")
	if e.Status == http.StatusTooManyRequests {
		h.Set("Retry-After", strconv.Itoa(e.RetryAfter))
	}
	w.WriteHeader(e.Status)
	_, _ = w.Write(append(b, '\n'))
}
