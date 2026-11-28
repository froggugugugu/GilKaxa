package api

import (
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// AdminStatusModule は GET /v1/admin/status(T18)を登録するモジュール。管理者以外は 403 not_admin。
// 返すのは運用情報・メンバーの公開情報・端末の公開情報だけ。item の blob・鍵の包み・E_wrap は含めない(FR-004)。
func AdminStatusModule(svc *service.DeviceService, a *auth.Authenticator) Module {
	return func(mux *http.ServeMux, d Deps) {
		mux.Handle("GET /v1/admin/status", a.Require()(adminGate(func(w http.ResponseWriter, r *http.Request, admin store.Member) {
			st, err := svc.Status(r.Context(), admin)
			if err != nil {
				failAdminT18(w, d, err)
				return
			}
			checks := make([]map[string]any, 0, len(st.Checks))
			for _, c := range st.Checks {
				m := map[string]any{"ts": c.TS, "kind": c.Kind, "ok": c.OK}
				if c.Detail != "" {
					m["detail"] = c.Detail
				}
				checks = append(checks, m)
			}
			var last any
			if st.LastBackup != nil {
				last = map[string]any{"ts": st.LastBackup.TS, "ok": st.LastBackup.OK}
			}
			var recovery any
			if st.LastRecovery != nil {
				recovery = map[string]any{"member_id": st.LastRecovery.MemberID, "device_id": st.LastRecovery.DeviceID, "ts": st.LastRecovery.TS}
			}
			members := make([]map[string]any, 0, len(st.Members))
			for _, m := range st.Members {
				members = append(members, memberPublicT15(m))
			}
			devices := make([]map[string]any, 0, len(st.Devices))
			for _, dv := range st.Devices {
				devices = append(devices, devicePublicJSON(dv))
			}
			WriteJSON(w, http.StatusOK, map[string]any{
				"server_id": d.ServerID, "server_version": d.ServerVersion, "schema_version": st.SchemaVersion, "proto": d.Proto,
				"checks": checks, "last_backup": last, "last_recovery": recovery, "members": members, "devices": devices,
			})
		})))
	}
}
