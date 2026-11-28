package api

import "net/http"

type helloResponse struct {
	Proto         int    `json:"proto"`
	MinProto      int    `json:"min_proto"`
	ServerID      string `json:"server_id"`
	ServerVersion string `json:"server_version"`
}

// registerHello は GET /v1/hello(認証なし・X-GK-Proto 不要。FR-013)。
func registerHello(mux *http.ServeMux, d Deps) {
	mux.HandleFunc(helloPattern, func(w http.ResponseWriter, r *http.Request) {
		WriteJSON(w, http.StatusOK, helloResponse{
			Proto: d.Proto, MinProto: d.MinProto,
			ServerID: d.ServerID, ServerVersion: d.ServerVersion,
		})
	})
}
