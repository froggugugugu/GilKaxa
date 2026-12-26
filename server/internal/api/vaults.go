package api

import (
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// 共有の保管庫(FR-020。ADR-020)。権限の判定はサービス層(持ち主だけがメンバーを出し入れできる。管理者の役割は何も持たない)。

const (
	// WrappedVKV2Len は送り主つきの保管庫の鍵の包みの長さ(nonce 24 + 平文 69 + MAC 16。ベクタ vault_key_wrap_v2)。
	WrappedVKV2Len = 109
	// MaxVaultMetaBytes は meta_blob の上限(保管庫名などの暗号文)。【仮定】4 KiB。
	MaxVaultMetaBytes = 4 << 10
	// MinVaultMetaBytes は meta_blob の下限(nonce 24 + MAC 16。これより短いものは暗号文ではありえない)。
	MinVaultMetaBytes = 40
	// maxMemberKeyWraps は 1 回の追加で送れる包み(世代)の数。版が残っている世代すべての包みが要るので、
	// 本文の上限(1 MiB)に収まる範囲で大きく取る。これを超える世代に版が残っている保管庫は、先に封じ直す。
	maxMemberKeyWraps = 1024
)

// VaultsModule は POST /v1/vaults、PUT / DELETE /v1/vaults/{vault_id}/members/{member_id}、GET /v1/vaults/{vault_id}/items を登録する Module。
func VaultsModule(svc *service.VaultService, a *auth.Authenticator, logger *slog.Logger) Module {
	return func(mux *http.ServeMux, d Deps) {
		if logger == nil {
			logger = d.Logger
		}
		h := &vaultsHandler{svc: svc, log: logger}
		// 共有の保管庫の口は規約バージョン 2 から。版 1 の要求は 426(同期で見せないのと同じ。ADR-020 D-8)。
		req := func(next http.Handler) http.Handler {
			return a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if requestProto(r) < service.ProtoSharing {
					WriteJSON(w, http.StatusUpgradeRequired, protoErrorResponse{
						Error: errorBody{Code: "unsupported_proto", Message: "shared vaults require protocol version 2"},
						Proto: d.Proto, MinProto: service.ProtoSharing})
					return
				}
				next.ServeHTTP(w, r)
			}))
		}
		mux.Handle("POST /v1/vaults", req(http.HandlerFunc(h.create)))
		mux.Handle("PUT /v1/vaults/{vault_id}/members/{member_id}", req(http.HandlerFunc(h.putMember)))
		mux.Handle("DELETE /v1/vaults/{vault_id}/members/{member_id}", req(http.HandlerFunc(h.removeMember)))
		mux.Handle("GET /v1/vaults/{vault_id}/items", req(http.HandlerFunc(h.items)))
		mux.Handle("POST /v1/vaults/{vault_id}/rotate", req(http.HandlerFunc(h.rotate)))
		mux.Handle("GET /v1/admin/ownerless-vaults", req(adminGate(h.ownerless)))
		mux.Handle("PUT /v1/admin/vaults/{vault_id}/owner", req(adminGate(h.appointOwner)))
	}
}

type vaultsHandler struct {
	svc *service.VaultService
	log *slog.Logger
}

func (h *vaultsHandler) create(w http.ResponseWriter, r *http.Request) {
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		ID        string `json:"id"`
		MetaBlob  string `json:"meta_blob"`
		WrappedVK string `json:"wrapped_vk"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	meta, okMeta := vaultMetaBlob(req.MetaBlob)
	wrapped, okWrap := b64Fixed(req.WrappedVK, WrappedVKV2Len)
	if !auth.IsLowerUUID(req.ID) || !okMeta || !okWrap {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault")
		return
	}
	p, _ := auth.FromContext(r.Context())
	v, err := h.svc.Create(r.Context(), p.Member, req.ID, meta, wrapped)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	WriteJSON(w, http.StatusCreated, toVaultJSON(v))
}

// vaultMetaBlob は meta_blob(保管庫名などの暗号文)を復号し、長さが MinVaultMetaBytes〜MaxVaultMetaBytes のときだけ ok。
func vaultMetaBlob(s string) ([]byte, bool) {
	b, ok := b64Max(s, MaxVaultMetaBytes)
	return b, ok && len(b) >= MinVaultMetaBytes
}

// vaultMemberPathIDs はパスの vault_id / member_id を検証する(小文字 UUID)。不正なら 400 を書いて ok=false。
func vaultMemberPathIDs(w http.ResponseWriter, r *http.Request) (vaultID, memberID string, ok bool) {
	vaultID, memberID = r.PathValue("vault_id"), r.PathValue("member_id")
	if !auth.IsLowerUUID(vaultID) || !auth.IsLowerUUID(memberID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault or member id")
		return "", "", false
	}
	return vaultID, memberID, true
}

func (h *vaultsHandler) putMember(w http.ResponseWriter, r *http.Request) {
	vaultID, memberID, ok := vaultMemberPathIDs(w, r)
	if !ok {
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		Role     string `json:"role"`
		KeyWraps []struct {
			KeyGeneration int64  `json:"key_generation"`
			WrappedVK     string `json:"wrapped_vk"`
		} `json:"key_wraps"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	if len(req.KeyWraps) > maxMemberKeyWraps {
		WriteError(w, http.StatusBadRequest, "bad_request", "too many key_wraps")
		return
	}
	wraps := make([]service.WrapInput, 0, len(req.KeyWraps))
	for _, kw := range req.KeyWraps {
		b, ok := b64Fixed(kw.WrappedVK, WrappedVKV2Len)
		if !ok {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid wrapped_vk")
			return
		}
		wraps = append(wraps, service.WrapInput{KeyGeneration: kw.KeyGeneration, WrappedVK: b})
	}
	p, _ := auth.FromContext(r.Context())
	ms, err := h.svc.PutMember(r.Context(), p.Member, vaultID, memberID, req.Role, wraps)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	WriteJSON(w, http.StatusOK, syncMembershipJSON{VaultID: ms.VaultID, MemberID: ms.MemberID, Role: ms.Role, KeyGeneration: ms.KeyGeneration})
}

func (h *vaultsHandler) removeMember(w http.ResponseWriter, r *http.Request) {
	vaultID, memberID, ok := vaultMemberPathIDs(w, r)
	if !ok {
		return
	}
	p, _ := auth.FromContext(r.Context())
	v, err := h.svc.RemoveMember(r.Context(), p.Member, vaultID, memberID)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	WriteJSON(w, http.StatusOK, toVaultJSON(v))
}

type vaultItemsResponse struct {
	Items   []itemJSON `json:"items"`
	HasMore bool       `json:"has_more"`
}

func (h *vaultsHandler) items(w http.ResponseWriter, r *http.Request) {
	vaultID := r.PathValue("vault_id")
	if !auth.IsLowerUUID(vaultID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault id")
		return
	}
	q := r.URL.Query()
	after, limit := "", service.DefaultVaultItemsLimit
	if vs, present := q["after"]; present {
		if len(vs) != 1 || !auth.IsLowerUUID(vs[0]) {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid after")
			return
		}
		after = vs[0]
	}
	if vs, present := q["limit"]; present {
		n, good := int64(0), len(vs) == 1
		if good {
			n, good = parseNonNegInt(vs[0])
		}
		if !good || n < 1 || n > service.MaxVaultItemsLimit {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid limit")
			return
		}
		limit = int(n)
	}
	p, _ := auth.FromContext(r.Context())
	items, hasMore, err := h.svc.CurrentItems(r.Context(), p.Member, vaultID, after, limit)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	out := vaultItemsResponse{Items: make([]itemJSON, 0, len(items)), HasMore: hasMore}
	for _, it := range items {
		out.Items = append(out.Items, toItemJSON(it))
	}
	WriteJSON(w, http.StatusOK, out)
}

// fail はサービス層のエラーを OpenAPI のステータスとコードに対応づける。message は定型文のみ(内容や ID を含めない。FR-029)。
func (h *vaultsHandler) fail(w http.ResponseWriter, r *http.Request, err error) {
	var ie *service.InputError
	var se *service.StaleKeyGenerationError
	var km *service.KeyWrapsMissingError
	forbidden := func(code, msg string) {
		WriteJSON(w, http.StatusForbidden, itemForbiddenResponse{Error: errorBody{Code: code, Message: msg}})
	}
	switch {
	case errors.Is(err, service.ErrVaultNotMember):
		forbidden("not_member", "not a member of this vault")
	case errors.Is(err, service.ErrNotOwner):
		forbidden("not_owner", "vault owner required")
	case errors.Is(err, service.ErrPersonalVault):
		forbidden("personal_vault", "not allowed on a personal vault")
	case errors.Is(err, service.ErrMemberNotApproved):
		forbidden("member_not_approved", "member is not approved")
	case errors.Is(err, service.ErrNotAdmin):
		WriteError(w, http.StatusForbidden, "not_admin", "admin required")
	case errors.Is(err, service.ErrVaultMemberNotFound), errors.Is(err, service.ErrVaultNotFound):
		WriteError(w, http.StatusNotFound, "not_found", "not found")
	case errors.As(err, &km):
		WriteJSON(w, http.StatusConflict, keyWrapsMissingResponse{
			Error:          errorBody{Code: "key_wraps_missing", Message: "key_wraps must cover every key generation that still has item versions"},
			KeyGenerations: km.Missing,
		})
	case errors.Is(err, service.ErrVaultLimit):
		WriteError(w, http.StatusConflict, "vault_limit_reached", "the member already has the maximum number of shared vaults")
	case errors.Is(err, service.ErrKeyWrapsMismatch):
		WriteError(w, http.StatusConflict, "key_wraps_mismatch", "key_wraps must cover exactly the remaining members")
	case errors.Is(err, service.ErrOwnerExists):
		WriteError(w, http.StatusConflict, "owner_exists", "the vault already has an owner")
	case errors.Is(err, service.ErrMemberNotActive):
		WriteError(w, http.StatusConflict, "member_not_active", "member is not active")
	case errors.Is(err, service.ErrOwnerCannotLeave):
		WriteError(w, http.StatusConflict, "owner_cannot_leave", "the owner cannot leave the vault")
	case errors.Is(err, service.ErrIDConflict):
		WriteError(w, http.StatusConflict, "already_exists", "id already exists")
	case errors.As(err, &se):
		writeStaleKeyGeneration(w, se.Current)
	case errors.As(err, &ie):
		WriteError(w, http.StatusBadRequest, "bad_request", ie.Msg)
	default:
		h.log.Error("api: vault request failed", "method", r.Method, "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
	}
}

// keyWrapsMissingResponse は OpenAPI の KeyWrapsMissingError(409)。key_generations は包みが足りない世代(昇順)。
type keyWrapsMissingResponse struct {
	Error          errorBody `json:"error"`
	KeyGenerations []int64   `json:"key_generations"`
}

// maxRotateMembers は 1 回の作り直しで扱うメンバーの数の上限(名簿の上限と同じ)。
const maxRotateMembers = service.MaxRosterMembers

func (h *vaultsHandler) rotate(w http.ResponseWriter, r *http.Request) {
	vaultID := r.PathValue("vault_id")
	if !auth.IsLowerUUID(vaultID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault id")
		return
	}
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		FromGeneration *int64   `json:"from_generation"`
		MetaBlob       string   `json:"meta_blob"`
		RemoveMembers  []string `json:"remove_members"`
		KeyWraps       []struct {
			MemberID  string `json:"member_id"`
			WrappedVK string `json:"wrapped_vk"`
		} `json:"key_wraps"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	// meta_blob は必須(保管庫名を新しい世代の鍵で封じ直したもの。古い鍵を持つ人に以後の保管庫名を読ませない)。
	meta, okMeta := vaultMetaBlob(req.MetaBlob)
	if !okMeta || req.FromGeneration == nil || *req.FromGeneration < 1 || len(req.RemoveMembers) > maxRotateMembers || len(req.KeyWraps) < 1 || len(req.KeyWraps) > maxRotateMembers {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid rotate request")
		return
	}
	for _, id := range req.RemoveMembers {
		if !auth.IsLowerUUID(id) {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid remove_members")
			return
		}
	}
	wraps := make([]service.MemberWrap, 0, len(req.KeyWraps))
	for _, kw := range req.KeyWraps {
		b, ok := b64Fixed(kw.WrappedVK, WrappedVKV2Len)
		if !ok || !auth.IsLowerUUID(kw.MemberID) {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid key_wraps")
			return
		}
		wraps = append(wraps, service.MemberWrap{MemberID: kw.MemberID, WrappedVK: b})
	}
	p, _ := auth.FromContext(r.Context())
	v, err := h.svc.Rotate(r.Context(), p.Member, vaultID, *req.FromGeneration, req.RemoveMembers, wraps, meta)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	WriteJSON(w, http.StatusOK, toVaultJSON(v))
}

type ownerlessVaultJSON struct {
	VaultID   string   `json:"vault_id"`
	MemberIDs []string `json:"member_ids"`
}

func (h *vaultsHandler) ownerless(w http.ResponseWriter, r *http.Request, admin store.Member) {
	vs, err := h.svc.Ownerless(r.Context(), admin)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	out := struct {
		Vaults []ownerlessVaultJSON `json:"vaults"`
	}{Vaults: make([]ownerlessVaultJSON, 0, len(vs))}
	for _, v := range vs {
		out.Vaults = append(out.Vaults, ownerlessVaultJSON{VaultID: v.VaultID, MemberIDs: v.MemberIDs})
	}
	WriteJSON(w, http.StatusOK, out)
}

func (h *vaultsHandler) appointOwner(w http.ResponseWriter, r *http.Request, admin store.Member) {
	vaultID := r.PathValue("vault_id")
	body, ok := ReadBody(w, r)
	if !ok {
		return
	}
	var req struct {
		MemberID string `json:"member_id"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		WriteError(w, http.StatusBadRequest, "bad_request", "malformed JSON body")
		return
	}
	if !auth.IsLowerUUID(vaultID) || !auth.IsLowerUUID(req.MemberID) {
		WriteError(w, http.StatusBadRequest, "bad_request", "invalid vault or member id")
		return
	}
	v, err := h.svc.AppointOwner(r.Context(), admin, vaultID, req.MemberID)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	WriteJSON(w, http.StatusOK, toVaultJSON(v))
}
