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
			var familyRecovery any
			if st.LastFamilyRecovery != nil {
				familyRecovery = map[string]any{"member_id": st.LastFamilyRecovery.MemberID, "device_id": st.LastFamilyRecovery.DeviceID,
					"ts": st.LastFamilyRecovery.TS, "undone_at": st.LastFamilyRecovery.UndoneAt}
			}
			requests := make([]recoveryRequestJSON, 0, len(st.RecoveryRequests))
			for _, rr := range st.RecoveryRequests {
				requests = append(requests, toRecoveryRequestJSON(rr))
			}
			members := make([]map[string]any, 0, len(st.Members))
			for _, m := range st.Members {
				members = append(members, memberPublicT15(m))
			}
			devices := make([]map[string]any, 0, len(st.Devices))
			for _, dv := range st.Devices {
				devices = append(devices, devicePublicJSON(dv))
			}
			// restore: 一度も復元していなければ epoch = 0 で base / head_seq / restored_at は null。
			// declared は現在の restore_id に管理者の宣言があるか(restore_declaration の検索)。
			restore := map[string]any{
				"restore_epoch": st.Restore.Epoch, "restore_id": st.Restore.ID, "base_restore_id": st.Restore.BaseID,
				"head_seq": st.Restore.HeadSeq, "restored_at": st.Restore.RestoredAt, "declared": st.Restore.Declared,
			}
			WriteJSON(w, http.StatusOK, map[string]any{
				"self_check": selfCheckJSON(d),
				"server_id": d.ServerID, "server_version": d.ServerVersion, "schema_version": st.SchemaVersion, "proto": d.Proto,
				"checks": checks, "last_backup": last, "last_recovery": recovery,
				"last_family_recovery": familyRecovery, "recovery_requests": requests,
				"restore": restore, "members": members, "devices": devices,
			})
		})))
	}
}

// selfCheckJSON は self_check の値を作る。結果がまだ無ければ nil(JSON の null)。
func selfCheckJSON(d Deps) any {
	if d.SelfCheck == nil {
		return nil
	}
	sc := d.SelfCheck()
	if sc == nil {
		return nil
	}
	ok := true
	items := make([]map[string]any, 0, len(sc.Items))
	for _, it := range sc.Items {
		m := map[string]any{"id": it.ID, "ok": it.OK, "code": it.Code, "message": it.Message}
		if !it.OK {
			ok = false
			m["fix"] = it.Fix
		}
		items = append(items, m)
	}
	return map[string]any{"checked_at": sc.CheckedAt, "ok": ok, "items": items}
}
