package api

import (
	"errors"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// AdminDevicesModule は POST /v1/admin/devices/{device_id}/revoke(T18)を登録するモジュール。
// 署名認証が必要で、管理者以外は 403 not_admin。無効化済みの端末の以後のリクエストは認証層が 401 device_revoked にする。
func AdminDevicesModule(svc *service.DeviceService, a *auth.Authenticator) Module {
	return func(mux *http.ServeMux, d Deps) {
		mux.Handle("POST /v1/admin/devices/{device_id}/revoke", a.Require()(adminGate(func(w http.ResponseWriter, r *http.Request, admin store.Member) {
			id := r.PathValue("device_id")
			if !auth.IsLowerUUID(id) {
				WriteError(w, http.StatusBadRequest, "bad_request", "invalid id")
				return
			}
			dev, err := svc.Revoke(r.Context(), admin, id)
			if err != nil {
				failAdminT18(w, d, err)
				return
			}
			WriteJSON(w, http.StatusOK, devicePublicJSON(dev))
		})))
	}
}

type adminFunc func(w http.ResponseWriter, r *http.Request, admin store.Member)

// adminGate は署名認証済みの呼び出し元が管理者のときだけ next を呼ぶ(403 not_admin。admin_members / admin_devices / admin_status で共用)。
func adminGate(next adminFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p, ok := auth.FromContext(r.Context())
		if !ok {
			WriteError(w, http.StatusUnauthorized, "missing_auth_headers", "authentication required")
			return
		}
		if p.Member.Role != "admin" {
			WriteJSON(w, http.StatusForbidden, map[string]any{
				"error":         errorBody{Code: "not_admin", Message: "admin required"},
				"required_role": "admin",
			})
			return
		}
		next(w, r, p.Member)
	})
}

func failAdminT18(w http.ResponseWriter, d Deps, err error) {
	switch {
	case errors.Is(err, service.ErrNotAdmin):
		WriteError(w, http.StatusForbidden, "not_admin", "admin required")
	case errors.Is(err, service.ErrDeviceNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	case errors.Is(err, service.ErrLastAdminDevice):
		WriteError(w, http.StatusForbidden, "last_active_device", "cannot revoke the last active device of the admin")
	default:
		if d.Logger != nil {
			d.Logger.Error("admin request failed", "err", err)
		}
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

// devicePublicJSON は OpenAPI の DevicePublic(sign_pk を含まない)。
func devicePublicJSON(d store.Device) map[string]any {
	return map[string]any{"id": d.ID, "member_id": d.MemberID, "name": d.Name, "status": d.Status, "last_seen": d.LastSeen}
}
