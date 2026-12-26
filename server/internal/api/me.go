package api

import (
	"encoding/json"
	"errors"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// MeModule は GET /v1/me と PUT /v1/me/credentials(T16)を登録する。どちらも端末署名の認証が必要。
func MeModule(ed EnrollDeps) Module {
	return func(mux *http.ServeMux, d Deps) {
		h := newEnrollHandler(ed, d)
		mux.Handle("GET /v1/me", ed.Auth.Require()(http.HandlerFunc(h.me)))
		mux.Handle("PUT /v1/me/credentials", ed.Auth.Require()(http.HandlerFunc(h.updateCredentials)))
	}
}

// me は自分のメンバー情報・端末・暗号化された個人秘密鍵(E_wrap)・役割を返す。他メンバーの値は含まない。
func (h *enrollHandler) me(w http.ResponseWriter, r *http.Request) {
	p, ok := auth.FromContext(r.Context())
	if !ok {
		WriteError(w, http.StatusUnauthorized, "missing_auth_headers", "authentication required")
		return
	}
	var params service.KDFParams
	if err := json.Unmarshal([]byte(p.Member.KDFParams), &params); err != nil {
		h.internal(w, "me", err)
		return
	}
	var admin any
	if len(p.Member.AdminSignWrap) > 0 {
		admin = b64(p.Member.AdminSignWrap)
	}
	WriteJSON(w, http.StatusOK, map[string]any{
		"member": memberPublicT15(p.Member), "device": devicePublicJSON(p.Device),
		"e_wrap_personal_sk": b64(p.Member.EWrapPersonalSK), "admin_sign_wrap": admin,
		"kdf_salt": b64(p.Member.KDFSalt), "kdf_params": params,
	})
}

type recoveryBody struct {
	RecoveryWrap   string `json:"recovery_wrap"`
	RecoveryAuthPK string `json:"recovery_auth_pk"`
}

type updateCredentialsRequest struct {
	CurrentAuthSig string           `json:"current_auth_sig"`
	Credentials    *credentialsBody `json:"credentials"`
	Recovery       *recoveryBody    `json:"recovery"`
}

// parsedCredChange は PUT /v1/me/credentials の形式検証済み入力。
type parsedCredChange struct {
	sig                []byte
	creds              *service.NewCredentials
	rec                *service.NewRecovery
	credsCanon, recCan string
}

func parseUpdateCredentials(body []byte) (parsedCredChange, string) {
	var req updateCredentialsRequest
	var out parsedCredChange
	if err := json.Unmarshal(body, &req); err != nil {
		return out, "malformed JSON body"
	}
	if req.Credentials == nil && req.Recovery == nil {
		return out, "credentials or recovery is required"
	}
	var ok bool
	if out.sig, ok = b64Fixed(req.CurrentAuthSig, 64); !ok {
		return out, "current_auth_sig is required"
	}
	if req.Credentials != nil {
		c, canon, ok := req.Credentials.parse()
		if !ok {
			return out, "invalid credentials"
		}
		out.creds, out.credsCanon = &c, canon
	}
	if req.Recovery != nil {
		wrap, ok1 := b64Max(req.Recovery.RecoveryWrap, maxOpaqueBlobLen)
		pk, ok2 := b64Fixed(req.Recovery.RecoveryAuthPK, 32)
		if !ok1 || !ok2 || (len(wrap) != recoveryWrapMemberLen && len(wrap) != recoveryWrapAdminLen) {
			return out, "invalid recovery"
		}
		out.rec = &service.NewRecovery{RecoveryWrap: wrap, RecoveryAuthPK: pk}
		out.recCan = auth.RecoveryCanonical(req.Recovery.RecoveryWrap, req.Recovery.RecoveryAuthPK)
	}
	return out, ""
}

const (
	recoveryWrapMemberLen = 72
	recoveryWrapAdminLen  = 104
)

// updateCredentials は資格情報の置き換え(パスワード変更)と復旧コードの作り直し。端末署名に加えて、
// 現在の account_auth 鍵による current_auth_sig(旧パスワードを知っている証明)を必須にする。
func (h *enrollHandler) updateCredentials(w http.ResponseWriter, r *http.Request) {
	p, ok := auth.FromContext(r.Context())
	if !ok {
		WriteError(w, http.StatusUnauthorized, "missing_auth_headers", "authentication required")
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	pc, msg := parseUpdateCredentials(body)
	if msg != "" {
		WriteError(w, http.StatusBadRequest, "bad_request", msg)
		return
	}
	key := p.Member.ID
	res, ok, wait := h.credFail.Reserve(key)
	if limited(w, ok, wait) {
		return
	}
	failed := false
	defer func() {
		if !failed {
			res.Release()
		}
	}()
	m, err := h.Enroll.UpdateCredentials(r.Context(), key, pc.creds, pc.rec, func(m store.Member) bool {
		return auth.VerifyCredChange(m.AccountAuthPK, m.ID, p.Device.ID, pc.credsCanon, pc.recCan, pc.sig)
	})
	var ie *service.InputError
	switch {
	case err == nil:
		WriteJSON(w, http.StatusOK, memberPublicT15(m))
	case errors.Is(err, service.ErrCurrentAuthInvalid):
		failed = true
		WriteError(w, http.StatusForbidden, "current_auth_invalid", "current password proof is invalid")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.internal(w, "update credentials", err)
	}
}
