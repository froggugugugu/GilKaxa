package api

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// restoreDeclarationJSON は OpenAPI の RestoreDeclaration。
type restoreDeclarationJSON struct {
	ServerID      string `json:"server_id"`
	RestoreID     string `json:"restore_id"`
	BaseRestoreID string `json:"base_restore_id"`
	HeadSeq       *int64 `json:"head_seq"`
	DeclaredAt    *int64 `json:"declared_at"`
	Sig           string `json:"sig"`
}

func validIDLen(s string) bool { return len(s) > 0 && len(s) <= 64 }

func isLowerHex32(s string) bool {
	if len(s) != 32 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

// RestoreDeclarationModule は GET /v1/restore-declaration と POST /v1/admin/restore-declaration(T71)を登録する。
// どちらも署名認証が必要。POST は管理者のみ(403 not_admin)。サーバーは宣言の署名を検証しない(端末が検証する)。
func RestoreDeclarationModule(svc *service.RestoreDeclarationService, a *auth.Authenticator) Module {
	return func(mux *http.ServeMux, d Deps) {
		mux.Handle("GET /v1/restore-declaration", a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			dec, err := svc.Get(r.Context())
			if errors.Is(err, service.ErrNoRestoreDeclaration) {
				WriteError(w, http.StatusNotFound, "not_found", "not found")
				return
			}
			if err != nil {
				d.Logger.Error("api: get restore declaration failed", "err", err)
				WriteError(w, http.StatusInternalServerError, "internal", "internal error")
				return
			}
			WriteJSON(w, http.StatusOK, toRestoreDeclarationJSON(dec))
		})))
		mux.Handle("POST /v1/admin/restore-declaration", a.Require()(adminGate(func(w http.ResponseWriter, r *http.Request, admin store.Member) {
			body, ok := ReadBody(w, r)
			if !ok {
				return
			}
			dec, ok := parseRestoreDeclaration(body)
			if !ok {
				WriteError(w, http.StatusBadRequest, "bad_request", "invalid restore declaration")
				return
			}
			p, _ := auth.FromContext(r.Context())
			err := svc.Post(r.Context(), admin, p.Device.ID, dec)
			switch {
			case err == nil:
				WriteJSON(w, http.StatusOK, toRestoreDeclarationJSON(dec))
			case errors.Is(err, service.ErrNotAdmin):
				WriteError(w, http.StatusForbidden, "not_admin", "admin required")
			case errors.Is(err, service.ErrNotRestored):
				WriteError(w, http.StatusConflict, "not_restored", "server has not been restored")
			case errors.Is(err, service.ErrRestoreMismatch):
				WriteError(w, http.StatusConflict, "restore_mismatch", "declaration does not match the current restore")
			default:
				d.Logger.Error("api: post restore declaration failed", "err", err)
				WriteError(w, http.StatusInternalServerError, "internal", "internal error")
			}
		})))
	}
}

func toRestoreDeclarationJSON(d service.RestoreDeclaration) restoreDeclarationJSON {
	return restoreDeclarationJSON{ServerID: d.ServerID, RestoreID: d.RestoreID, BaseRestoreID: d.BaseRestoreID,
		HeadSeq: &d.HeadSeq, DeclaredAt: &d.DeclaredAt, Sig: base64.StdEncoding.EncodeToString(d.Sig)}
}

// parseRestoreDeclaration は本文を厳密に検査する(形式だけ。署名の中身は見ない)。
func parseRestoreDeclaration(body []byte) (service.RestoreDeclaration, bool) {
	var in restoreDeclarationJSON
	dec := json.NewDecoder(bytes.NewReader(body))
	if err := dec.Decode(&in); err != nil || dec.More() {
		return service.RestoreDeclaration{}, false
	}
	// restore_id は小文字 16 進 32 文字。server_id / base_restore_id は meta との一致検査で見るので、ここでは長さだけ。
	if !validIDLen(in.ServerID) || !isLowerHex32(in.RestoreID) || !validIDLen(in.BaseRestoreID) ||
		in.HeadSeq == nil || *in.HeadSeq < 0 || in.DeclaredAt == nil || *in.DeclaredAt < 0 {
		return service.RestoreDeclaration{}, false
	}
	sig, err := base64.StdEncoding.DecodeString(in.Sig)
	if err != nil || len(sig) != 64 {
		return service.RestoreDeclaration{}, false
	}
	return service.RestoreDeclaration{ServerID: in.ServerID, RestoreID: in.RestoreID, BaseRestoreID: in.BaseRestoreID,
		HeadSeq: *in.HeadSeq, DeclaredAt: *in.DeclaredAt, Sig: sig}, true
}
