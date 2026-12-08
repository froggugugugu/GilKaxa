package api

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// itemJSON は OpenAPI の ItemVersion。blob は標準 Base64(tombstone は空文字列)。
type itemJSON struct {
	VaultID      string `json:"vault_id"`
	ItemID       string `json:"item_id"`
	Version      int64  `json:"version"`
	Seq          int64  `json:"seq"`
	Blob         string `json:"blob"`
	Deleted      bool   `json:"deleted"`
	AuthorMember string `json:"author_member"`
	CreatedAt    int64  `json:"created_at"`
}

func toItemJSON(v store.ItemVersion) itemJSON {
	return itemJSON{v.VaultID, v.ItemID, v.Version, v.Seq, base64.StdEncoding.EncodeToString(v.Blob), v.Deleted, v.AuthorMember, v.CreatedAt}
}

type putItemResponse struct {
	Version   int64 `json:"version"`
	Seq       int64 `json:"seq"`
	CreatedAt int64 `json:"created_at"`
}

type itemConflictResponse struct {
	Error  errorBody `json:"error"`
	Latest itemJSON  `json:"latest"`
}

type itemForbiddenResponse struct {
	Error        errorBody `json:"error"`
	RequiredRole string    `json:"required_role,omitempty"`
}

type itemVersionListResponse struct {
	Versions []itemJSON `json:"versions"`
}

// ItemsModule は PUT / DELETE /v1/vaults/{v}/items/{i} と GET .../versions を登録する Module。
// main から NewRouter(deps, api.ItemsModule(svc, authenticator, logger)) で渡す(署名認証は Require で適用)。
func ItemsModule(svc *service.ItemService, a *auth.Authenticator, logger *slog.Logger) Module {
	return func(mux *http.ServeMux, d Deps) {
		if logger == nil {
			logger = d.Logger
		}
		h := &itemsHandler{svc: svc, log: logger}
		req := a.Require()
		mux.Handle("PUT /v1/vaults/{vault_id}/items/{item_id}", req(http.HandlerFunc(h.put)))
		mux.Handle("DELETE /v1/vaults/{vault_id}/items/{item_id}", req(http.HandlerFunc(h.del)))
		mux.Handle("GET /v1/vaults/{vault_id}/items/{item_id}/versions", req(http.HandlerFunc(h.versions)))
	}
}

type itemsHandler struct {
	svc *service.ItemService
	log *slog.Logger
}

// itemPathIDs はパスの vault_id / item_id を検証する(小文字 UUID)。不正なら 400 を書いて ok=false。
func itemPathIDs(w http.ResponseWriter, r *http.Request) (vaultID, itemID string, ok bool) {
	vaultID, itemID = r.PathValue("vault_id"), r.PathValue("item_id")
	if !auth.IsLowerUUID(vaultID) || !auth.IsLowerUUID(itemID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault or item id")
		return "", "", false
	}
	return vaultID, itemID, true
}

func (h *itemsHandler) put(w http.ResponseWriter, r *http.Request) {
	vaultID, itemID, ok := itemPathIDs(w, r)
	if !ok {
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	base, blob, err := ParsePutItemRequest(body)
	if errors.Is(err, errItemBlobTooLarge) {
		WriteError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "blob too large")
		return
	}
	if err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid request body")
		return
	}
	p, _ := auth.FromContext(r.Context())
	v, err := h.svc.Put(r.Context(), p.Member, vaultID, itemID, base, blob)
	h.finish(w, r, v, err)
}

func (h *itemsHandler) del(w http.ResponseWriter, r *http.Request) {
	vaultID, itemID, ok := itemPathIDs(w, r)
	if !ok {
		return
	}
	q := r.URL.Query()
	vals := q["base_version"]
	if len(vals) != 1 {
		WriteError(w, http.StatusBadRequest, "bad_request", "base_version is required")
		return
	}
	base, ok := parseNonNegInt(vals[0])
	if !ok || base < 1 {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid base_version")
		return
	}
	p, _ := auth.FromContext(r.Context())
	v, err := h.svc.Delete(r.Context(), p.Member, vaultID, itemID, base)
	h.finish(w, r, v, err)
}

func (h *itemsHandler) finish(w http.ResponseWriter, r *http.Request, v store.ItemVersion, err error) {
	if err != nil {
		h.writeServiceError(w, r, err)
		return
	}
	WriteJSON(w, http.StatusOK, putItemResponse{Version: v.Version, Seq: v.Seq, CreatedAt: v.CreatedAt})
}

func (h *itemsHandler) versions(w http.ResponseWriter, r *http.Request) {
	vaultID, itemID, ok := itemPathIDs(w, r)
	if !ok {
		return
	}
	p, _ := auth.FromContext(r.Context())
	vs, err := h.svc.Versions(r.Context(), p.Member, vaultID, itemID)
	if err != nil {
		h.writeServiceError(w, r, err)
		return
	}
	out := itemVersionListResponse{Versions: make([]itemJSON, 0, len(vs))}
	for _, v := range vs {
		out.Versions = append(out.Versions, toItemJSON(v))
	}
	WriteJSON(w, http.StatusOK, out)
}

// writeServiceError はサービス層のエラーを OpenAPI のステータスとコードに対応づける。
// message は定型文のみ(アイテムの内容や ID を含めない。FR-029)。
func (h *itemsHandler) writeServiceError(w http.ResponseWriter, r *http.Request, err error) {
	writeItemError(w, r, h.log, err)
}

func writeItemError(w http.ResponseWriter, r *http.Request, log *slog.Logger, err error) {
	var ce *service.ItemConflictError
	switch {
	case errors.As(err, &ce):
		WriteJSON(w, http.StatusConflict, itemConflictResponse{
			Error:  errorBody{Code: "version_conflict", Message: "base_version does not match the latest version"},
			Latest: toItemJSON(ce.Latest),
		})
	case errors.Is(err, service.ErrViewerCannotWrite):
		WriteJSON(w, http.StatusForbidden, itemForbiddenResponse{
			Error: errorBody{Code: "viewer_cannot_write", Message: "viewers cannot write"}, RequiredRole: "editor"})
	case errors.Is(err, service.ErrVaultNotMember):
		WriteJSON(w, http.StatusForbidden, itemForbiddenResponse{Error: errorBody{Code: "not_member", Message: "not a member of this vault"}})
	case errors.Is(err, service.ErrMemberNotApproved):
		WriteJSON(w, http.StatusForbidden, itemForbiddenResponse{Error: errorBody{Code: "member_not_approved", Message: "member is not approved"}})
	case errors.Is(err, service.ErrItemNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	default:
		log.Error("api: item request failed", "method", r.Method, "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

// ParsePutItemRequest は PUT の本文({"base_version": N, "blob": "<標準 Base64>"})を厳密に解析する。
// base_version は 0 以上の整数で必須、blob は標準 Base64(パディングあり)で空は不可、復号後 512 KiB 以下(超過は errItemBlobTooLarge)。未知のフィールドは無視し、
// 末尾に余分な JSON があれば拒否する。受理したとき blob を再エンコードすると入力と一致する。
func ParsePutItemRequest(body []byte) (baseVersion int64, blob []byte, err error) {
	var req struct {
		BaseVersion *int64  `json:"base_version"`
		Blob        *string `json:"blob"`
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	if err := dec.Decode(&req); err != nil {
		return 0, nil, err
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		return 0, nil, errBadItemBody
	}
	if req.BaseVersion == nil || *req.BaseVersion < 0 || req.Blob == nil || *req.Blob == "" {
		return 0, nil, errBadItemBody
	}
	if strings.ContainsAny(*req.Blob, "\r\n") { // 標準デコーダは改行を読み飛ばすので明示的に拒否する
		return 0, nil, errBadItemBody
	}
	b, err := base64.StdEncoding.Strict().DecodeString(*req.Blob)
	if err != nil || len(b) == 0 {
		return 0, nil, errBadItemBody
	}
	if len(b) > MaxItemBlobBytes {
		return 0, nil, errItemBlobTooLarge
	}
	return *req.BaseVersion, b, nil
}

var (
	errBadItemBody      = errors.New("api: invalid request body")
	errItemBlobTooLarge = errors.New("api: blob too large")
)

// MaxItemBlobBytes は blob の上限(Base64 前で 512 KiB。OpenAPI の「サイズ上限」。超過は 413)。
const MaxItemBlobBytes = 512 << 10

// parseNonNegInt は先頭ゼロ・符号・空白のない 10 進の非負整数だけを受理する。
func parseNonNegInt(s string) (int64, bool) {
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil || n < 0 || s != strconv.FormatInt(n, 10) {
		return 0, false
	}
	return n, true
}
