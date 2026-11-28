package api

import (
	"net/http"

	"gilkaxa/server/internal/service"
)

type helloResponse struct {
	Proto         int    `json:"proto"`
	MinProto      int    `json:"min_proto"`
	ServerID      string `json:"server_id"`
	ServerVersion string `json:"server_version"`
	// 系統の識別子(付録 B.3a)。restore_declared は T71 の実装までは常に false(service.RestoreState の注記)。
	RestoreEpoch    int64  `json:"restore_epoch"`
	RestoreID       string `json:"restore_id"`
	RestoreDeclared bool   `json:"restore_declared"`
}

// noRestoreID は Deps.Restore が未設定(テストなど)のときの restore_id。本番は必ず設定する。
const noRestoreID = service.NoRestoreID

// registerHello は GET /v1/hello(認証なし・X-GK-Proto 不要。FR-013)。
func registerHello(mux *http.ServeMux, d Deps) {
	mux.HandleFunc(helloPattern, func(w http.ResponseWriter, r *http.Request) {
		resp := helloResponse{
			Proto: d.Proto, MinProto: d.MinProto,
			ServerID: d.ServerID, ServerVersion: d.ServerVersion,
			RestoreID: noRestoreID,
		}
		if d.Restore != nil {
			// 毎回 DB から読む(稼働中の mark-restored も反映する)。認証なしの経路なので失敗の詳細は返さない。
			rs, err := d.Restore.State(r.Context())
			if err != nil {
				if d.Logger != nil {
					d.Logger.Error("api: hello restore state failed", "err", err)
				}
				WriteError(w, http.StatusInternalServerError, "internal", "internal error")
				return
			}
			resp.RestoreEpoch, resp.RestoreID, resp.RestoreDeclared = rs.Epoch, rs.ID, rs.Declared
		}
		WriteJSON(w, http.StatusOK, resp)
	})
}
