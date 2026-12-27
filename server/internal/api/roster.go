package api

import (
	"encoding/json"
	"errors"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// rosterMemberJSON / rosterJSON は OpenAPI の RosterMember / Roster(管理者が署名した名簿。ADR-020 判断 3)。
type rosterMemberJSON struct {
	MemberID    string `json:"member_id"`
	PersonalPK  string `json:"personal_pk"`
	DisplayName string `json:"display_name"`
	Status      string `json:"status"`
}

type rosterJSON struct {
	Version  int64              `json:"version"`
	Members  []rosterMemberJSON `json:"members"`
	Sig      string             `json:"sig"`
	PostedAt int64              `json:"posted_at,omitempty"`
}

// toInput は ID と Base64 の形を確かめてサービスの入力にする(並び・人数・状態・表示名はサービスが確かめる)。
func (r rosterJSON) toInput() (service.RosterInput, bool) {
	sig, ok := b64Fixed(r.Sig, 64)
	if !ok {
		return service.RosterInput{}, false
	}
	in := service.RosterInput{Version: r.Version, Sig: sig, Members: make([]service.RosterMember, 0, len(r.Members))}
	for _, m := range r.Members {
		if _, ok := b64Fixed(m.PersonalPK, 32); !ok || !auth.IsLowerUUID(m.MemberID) {
			return service.RosterInput{}, false
		}
		in.Members = append(in.Members, service.RosterMember{MemberID: m.MemberID, PersonalPK: m.PersonalPK, DisplayName: m.DisplayName, Status: m.Status})
	}
	return in, true
}

func toRosterJSON(r service.Roster) rosterJSON {
	out := rosterJSON{Version: r.Version, Sig: b64(r.Sig), PostedAt: r.PostedAt, Members: make([]rosterMemberJSON, 0, len(r.Members))}
	for _, m := range r.Members {
		out.Members = append(out.Members, rosterMemberJSON{m.MemberID, m.PersonalPK, m.DisplayName, m.Status})
	}
	return out
}

type rosterConflictResponse struct {
	Error   errorBody `json:"error"`
	Version int64     `json:"version"`
}

func writeRosterConflict(w http.ResponseWriter, current int64) {
	WriteJSON(w, http.StatusConflict, rosterConflictResponse{
		Error:   errorBody{Code: "roster_version_conflict", Message: "roster version is not newer than the current one"},
		Version: current,
	})
}

// RosterModule は GET /v1/members(名簿の取得。認証済みなら誰でも)と PUT /v1/admin/roster(名簿の置き換え。管理者だけ)を登録する Module。
// サーバーは署名を検証しない(検証は端末)。
func RosterModule(svc *service.RosterService, a *auth.Authenticator) Module {
	return func(mux *http.ServeMux, d Deps) {
		mux.Handle("GET /v1/members", a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ro, err := svc.Get(r.Context())
			if err != nil {
				failRoster(w, d, err)
				return
			}
			WriteJSON(w, http.StatusOK, toRosterJSON(ro))
		})))
		mux.Handle("PUT /v1/admin/roster", a.Require()(adminGate(func(w http.ResponseWriter, r *http.Request, admin store.Member) {
			body, ok := ReadBody(w, r)
			if !ok {
				return
			}
			var req rosterJSON
			if err := json.Unmarshal(body, &req); err != nil {
				WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
				return
			}
			in, ok := req.toInput()
			if !ok {
				WriteError(w, http.StatusBadRequest, "bad_request", "invalid roster")
				return
			}
			p, _ := auth.FromContext(r.Context())
			ro, err := svc.Put(r.Context(), admin, in, p.Device.ID)
			if err != nil {
				failRoster(w, d, err)
				return
			}
			WriteJSON(w, http.StatusOK, toRosterJSON(ro))
		})))
	}
}

func failRoster(w http.ResponseWriter, d Deps, err error) {
	var ie *service.InputError
	var rc *service.RosterConflictError
	switch {
	case errors.As(err, &rc):
		writeRosterConflict(w, rc.Current)
	case errors.Is(err, service.ErrRosterNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	case errors.Is(err, service.ErrNotAdmin):
		WriteError(w, http.StatusForbidden, "not_admin", "admin required")
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		d.Logger.Error("api: roster request failed", "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}
