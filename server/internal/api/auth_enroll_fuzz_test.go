package api

import (
	"strings"
	"testing"

	"gilkaxa/server/internal/auth"
)

// FuzzParseRecoverRequest は recover の本文の解析がどんな入力でも panic せず、受理した値が仕様の形(長さ・UUID)を満たすことを確かめる。
func FuzzParseRecoverRequest(f *testing.F) {
	good := `{"member_id":"9fdf2a54-b217-48db-9420-a6466e98b451","challenge":"/y7wSeKfVLqfc8lEs1NgtzbzInegFWMB7GaZSpGCc3I=",` +
		`"signature":"` + strings.Repeat("A", 86) + `==","device":{"id":"73e53b8d-a422-4c92-bdbe-43aebe07aeca","sign_pk":"tfKnzLk3gD5HyltERhASCOYruPdbuDQ7gCwzhkq+csY=","name":"端末"},` +
		`"credentials":{"kdf_salt":"fk/SKlB4d2opMlCMt+coUg==","kdf_params":{"alg":"argon2id13","opslimit":3,"memlimit":268435456},` +
		`"account_auth_pk":"JiX6qJgDS2xGiCdbuBrcj0f+zO+fdiP3xqUgf7SG5v4=","e_wrap_personal_sk":"W2lBX1W8wx1gBCjKe2rUI9EN/3m9ynvJMsCMLcjLqa4hJlogkOj6TYEz2OvvNj+K98s12pgcdM/moaRdnwPkIkEeMMnpkm02","admin_sign_wrap":null}}`
	f.Add([]byte(good))
	f.Add([]byte(`{}`))
	f.Add([]byte(`null`))
	f.Add([]byte(`{"credentials":{"admin_sign_wrap":"=="}}`))
	f.Add([]byte("\x00\xff{"))
	f.Fuzz(func(t *testing.T, body []byte) {
		p, msg := parseRecoverRequest(body)
		if msg != "" {
			return
		}
		if !auth.IsLowerUUID(p.in.MemberID) || !auth.IsLowerUUID(p.in.DeviceID) || len(p.in.Challenge) != 32 || len(p.sig) != 64 ||
			len(p.in.DeviceSignPK) != 32 || len(p.creds.KDFSalt) != 16 || len(p.creds.AccountAuthPK) != 32 || len(p.creds.EWrap) == 0 ||
			p.creds.KDFParams.Alg != "argon2id13" || p.creds.KDFParams.OpsLimit < 1 || p.creds.KDFParams.MemLimit < 8192 ||
			(p.creds.AdminSignWrap != nil && len(p.creds.AdminSignWrap) != wrapLen) || p.credsCanonical == "" {
			t.Fatalf("受理した値が仕様の形でない: %+v", p)
		}
		// 署名に使う Base64 は復号して再エンコードすると同じ(正規形だけを受理している)
		if b64(p.in.Challenge) != p.challengeB64 || b64(p.in.DeviceSignPK) != p.deviceSignPKB64 {
			t.Fatalf("Base64 が正規形でない")
		}
	})
}

// FuzzParseUpdateCredentials は PUT /v1/me/credentials の本文の解析でも同様に panic しないことを確かめる。
func FuzzParseUpdateCredentials(f *testing.F) {
	f.Add([]byte(`{}`))
	f.Add([]byte(`{"current_auth_sig":"` + strings.Repeat("A", 86) + `==","recovery":{"recovery_wrap":"","recovery_auth_pk":""}}`))
	f.Fuzz(func(t *testing.T, body []byte) {
		p, msg := parseUpdateCredentials(body)
		if msg == "" && (len(p.sig) != 64 || (p.creds == nil && p.rec == nil)) {
			t.Fatalf("受理した値が不正: %+v", p)
		}
	})
}
