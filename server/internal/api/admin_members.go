package api

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// AdminMembersModule は POST /v1/admin/invites と POST /v1/admin/members/{member_id}/approve を登録するモジュール。
// どちらも端末署名の認証が必要で、管理者以外は 403 not_admin。
func AdminMembersModule(od OnboardingDeps) Module {
	return func(mux *http.ServeMux, d Deps) {
		h := &adminHandler{OnboardingDeps: od, d: d}
		mux.Handle("POST /v1/admin/invites", od.Auth.Require()(adminGate(h.createInvite)))
		mux.Handle("POST /v1/admin/members/{member_id}/approve", od.Auth.Require()(adminGate(h.approve)))
		mux.Handle("POST /v1/admin/members/{member_id}/disable", od.Auth.Require()(adminGate(h.disable)))
	}
}

type adminHandler struct {
	OnboardingDeps
	d Deps
}

func (h *adminHandler) createInvite(w http.ResponseWriter, r *http.Request, admin store.Member) {
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		ExpiresIn *int64 `json:"expires_in"`
	}
	if len(body) > 0 {
		if err := json.Unmarshal(body, &req); err != nil {
			WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
			return
		}
	}
	var ttl time.Duration
	if req.ExpiresIn != nil {
		if *req.ExpiresIn < int64(service.MinInviteTTL/time.Second) || *req.ExpiresIn > int64(service.MaxInviteTTL/time.Second) {
			WriteError(w, http.StatusBadRequest, "bad_request", "expires_in out of range")
			return
		}
		ttl = time.Duration(*req.ExpiresIn) * time.Second
	}
	token, exp, err := h.Invites.Create(r.Context(), admin, ttl)
	if err != nil {
		h.fail(w, err)
		return
	}
	WriteJSON(w, http.StatusCreated, map[string]any{"token": token, "expires_at": exp})
}

func (h *adminHandler) approve(w http.ResponseWriter, r *http.Request, admin store.Member) {
	id := r.PathValue("member_id")
	if !auth.IsLowerUUID(id) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid id")
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		ApprovalSig string      `json:"approval_sig"`
		Roster      *rosterJSON `json:"roster"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	sig, ok := b64Fixed(req.ApprovalSig, 64)
	if !ok {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid approval_sig")
		return
	}
	// roster があれば、承認と名簿の置き換えを 1 トランザクションで行う(ADR-020 判断 3)。
	var roster *service.RosterInput
	if req.Roster != nil {
		in, ok := req.Roster.toInput()
		if !ok {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid roster")
			return
		}
		roster = &in
	}
	p, _ := auth.FromContext(r.Context())
	m, err := h.Members.ApproveWithRoster(r.Context(), admin, id, sig, roster, p.Device.ID)
	if err != nil {
		h.fail(w, err)
		return
	}
	WriteJSON(w, http.StatusOK, memberPublicT15(m))
}

// disable は家族の削除(FR-023。ADR-020 判断 6)。新しい名簿(roster)が必須。取り消す操作は無い。
func (h *adminHandler) disable(w http.ResponseWriter, r *http.Request, admin store.Member) {
	id := r.PathValue("member_id")
	if !auth.IsLowerUUID(id) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid member id")
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		Roster *rosterJSON `json:"roster"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	if req.Roster == nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "roster is required")
		return
	}
	in, ok := req.Roster.toInput()
	if !ok {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid roster")
		return
	}
	p, _ := auth.FromContext(r.Context())
	m, err := h.Members.Disable(r.Context(), admin, id, in, p.Device.ID)
	if err != nil {
		h.fail(w, err)
		return
	}
	WriteJSON(w, http.StatusOK, memberPublicT15(m))
}

func (h *adminHandler) fail(w http.ResponseWriter, err error) {
	var ie *service.InputError
	var rc *service.RosterConflictError
	switch {
	case errors.As(err, &rc):
		writeRosterConflict(w, rc.Current)
	case errors.Is(err, service.ErrNotAdmin):
		WriteError(w, http.StatusForbidden, "not_admin", "admin required")
	case errors.Is(err, service.ErrMemberNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	case errors.Is(err, service.ErrCannotDisableAdmin):
		WriteError(w, http.StatusConflict, "cannot_disable_admin", "an admin cannot be disabled")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.d.Logger.Error("admin request failed", "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

// memberPublicT15 は OpenAPI の MemberPublic(e_wrap_* などの秘密になりうる値を含まない)。
func memberPublicT15(m store.Member) map[string]any {
	var sig any
	if m.ApprovalSig != nil {
		sig = base64.StdEncoding.EncodeToString(m.ApprovalSig)
	}
	return map[string]any{
		"id": m.ID, "display_name": m.DisplayName, "role": m.Role,
		"personal_pk":     base64.StdEncoding.EncodeToString(m.PersonalPK),
		"account_auth_pk": base64.StdEncoding.EncodeToString(m.AccountAuthPK),
		"approval_sig":    sig, "status": m.Status, "created_at": m.CreatedAt,
	}
}
