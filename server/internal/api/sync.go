package api

import (
	"encoding/base64"
	"log/slog"
	"net/http"

	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

type syncVaultJSON struct {
	ID        string `json:"id"`
	Kind      string `json:"kind"`
	MetaBlob  string `json:"meta_blob"`
	CreatedAt int64  `json:"created_at"`
	// 持ち主(居なければ null)・鍵の今の世代・作り直し待ち(ADR-020)。
	OwnerMember     *string `json:"owner_member"`
	KeyGeneration   int64   `json:"key_generation"`
	RotationPending bool    `json:"rotation_pending"`
}

func toVaultJSON(v store.Vault) syncVaultJSON {
	return syncVaultJSON{ID: v.ID, Kind: v.Kind, MetaBlob: base64.StdEncoding.EncodeToString(v.MetaBlob), CreatedAt: v.CreatedAt,
		OwnerMember: v.OwnerMember, KeyGeneration: v.KeyGeneration, RotationPending: v.RotationPending}
}

type syncMembershipJSON struct {
	VaultID       string `json:"vault_id"`
	MemberID      string `json:"member_id"`
	Role          string `json:"role"`
	KeyGeneration int64  `json:"key_generation"`
	// Removed は保管庫から外れた印(同期でだけ true になる。false は省く)。
	Removed bool `json:"removed,omitempty"`
}

type syncKeyWrapJSON struct {
	VaultID       string `json:"vault_id"`
	MemberID      string `json:"member_id"`
	KeyGeneration int64  `json:"key_generation"`
	WrappedVK     string `json:"wrapped_vk"`
	// WrappedBy は送り主(送り主つきの包み)。M1 の匿名の包みは null。
	WrappedBy *string `json:"wrapped_by"`
}

// syncChangeJSON は Change。kind に対応する 1 つのフィールドだけが入る。
type syncChangeJSON struct {
	Seq        int64               `json:"seq"`
	Kind       string              `json:"kind"`
	VaultID    string              `json:"vault_id"`
	Vault      *syncVaultJSON      `json:"vault,omitempty"`
	Membership *syncMembershipJSON `json:"membership,omitempty"`
	KeyWrap    *syncKeyWrapJSON    `json:"key_wrap,omitempty"`
	Item       *itemJSON           `json:"item,omitempty"`
}

type syncMemberJSON struct {
	ID            string  `json:"id"`
	DisplayName   string  `json:"display_name"`
	Role          string  `json:"role"`
	PersonalPK    string  `json:"personal_pk"`
	AccountAuthPK string  `json:"account_auth_pk"`
	ApprovalSig   *string `json:"approval_sig"`
	Status        string  `json:"status"`
	CreatedAt     int64   `json:"created_at"`
}

type syncPageResponse struct {
	Changes []syncChangeJSON `json:"changes"`
	Cursor  int64            `json:"cursor"`
	HasMore bool             `json:"has_more"`
	HeadSeq int64            `json:"head_seq"`
	Members []syncMemberJSON `json:"members"`
	// 系統の識別子(付録 B.3a)。端末は restore_id が保存値と違うとこの応答を適用しない。
	RestoreEpoch    int64  `json:"restore_epoch"`
	RestoreID       string `json:"restore_id"`
	RestoreDeclared bool   `json:"restore_declared"`
	// RosterVersion は名簿の今の版(無ければ 0)。
	RosterVersion int64 `json:"roster_version"`
	// 家族の進行中の家族リカバリーの要求と、自分のアカウントが最後に家族リカバリーで復旧された時刻(ADR-004 改訂)。
	RecoveryPending   []recoveryPendingJSON `json:"recovery_pending"`
	FamilyRecoveredAt *int64                `json:"family_recovered_at"`
	// FamilyRecoveryUndoneAt は、その復旧が取り消された時刻(取り消されていなければ null)。
	FamilyRecoveryUndoneAt *int64 `json:"family_recovery_undone_at"`
}

// SyncModule は GET /v1/sync を登録する Module。
// main から NewRouter(deps, api.SyncModule(svc, authenticator, logger)) で渡す(署名認証は Require で適用)。
func SyncModule(svc *service.SyncService, a *auth.Authenticator, logger *slog.Logger) Module {
	return func(mux *http.ServeMux, d Deps) {
		if logger == nil {
			logger = d.Logger
		}
		mux.Handle("GET /v1/sync", a.Require()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			syncHandler(w, r, svc, logger)
		})))
	}
}

func syncHandler(w http.ResponseWriter, r *http.Request, svc *service.SyncService, log *slog.Logger) {
	since, limit, ok := parseSyncQuery(w, r)
	if !ok {
		return
	}
	p, _ := auth.FromContext(r.Context())
	// X-GK-Proto は NewRouter が受理範囲を確かめ済み。版 1 の端末には個人の保管庫だけを返す(ADR-020 D-8)。
	page, err := svc.PullFor(r.Context(), p.Member.ID, requestProto(r), since, limit)
	if err != nil {
		log.Error("api: sync failed", "err", err)
		WriteError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	WriteJSON(w, http.StatusOK, toSyncResponse(page))
}

// parseSyncQuery は since(0 以上、既定 0)と limit(1〜1000、既定 200)を厳密に解析する。不正は 400。
func parseSyncQuery(w http.ResponseWriter, r *http.Request) (since int64, limit int, ok bool) {
	q := r.URL.Query()
	limit = service.DefaultSyncLimit
	if vs, present := q["since"]; present {
		n, good := int64(0), len(vs) == 1
		if good {
			n, good = parseNonNegInt(vs[0])
		}
		if !good {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid since")
			return 0, 0, false
		}
		since = n
	}
	if vs, present := q["limit"]; present {
		n, good := int64(0), len(vs) == 1
		if good {
			n, good = parseNonNegInt(vs[0])
		}
		if !good || n < 1 || n > service.MaxSyncLimit {
			WriteError(w, http.StatusBadRequest, "bad_request", "invalid limit")
			return 0, 0, false
		}
		limit = int(n)
	}
	return since, limit, true
}

func toSyncResponse(p service.SyncPage) syncPageResponse {
	b64 := base64.StdEncoding.EncodeToString
	out := syncPageResponse{Changes: make([]syncChangeJSON, 0, len(p.Changes)), Cursor: p.Cursor, HasMore: p.HasMore, HeadSeq: p.HeadSeq,
		Members:      make([]syncMemberJSON, 0, len(p.Members)),
		RestoreEpoch: p.Restore.Epoch, RestoreID: p.Restore.ID, RestoreDeclared: p.Restore.Declared, RosterVersion: p.RosterVersion}
	for _, c := range p.Changes {
		cj := syncChangeJSON{Seq: c.Seq, Kind: c.Kind, VaultID: c.VaultID}
		switch {
		case c.Vault != nil:
			vj := toVaultJSON(*c.Vault)
			cj.Vault = &vj
		case c.Membership != nil:
			cj.Membership = &syncMembershipJSON{c.Membership.VaultID, c.Membership.MemberID, c.Membership.Role, c.Membership.KeyGeneration,
				c.MembershipRemoved}
		case c.KeyWrap != nil:
			cj.KeyWrap = &syncKeyWrapJSON{c.KeyWrap.VaultID, c.KeyWrap.MemberID, c.KeyWrap.KeyGeneration, b64(c.KeyWrap.WrappedVK),
				c.KeyWrap.WrappedBy}
		case c.Item != nil:
			ij := toItemJSON(*c.Item)
			cj.Item = &ij
		}
		out.Changes = append(out.Changes, cj)
	}
	for _, m := range p.Members {
		out.Members = append(out.Members, toSyncMember(m))
	}
	out.RecoveryPending, out.FamilyRecoveredAt = toRecoveryPendingJSON(p.RecoveryPending), p.FamilyRecoveredAt
	out.FamilyRecoveryUndoneAt = p.FamilyRecoveryUndoneAt
	return out
}

func toSyncMember(m store.Member) syncMemberJSON {
	b64 := base64.StdEncoding.EncodeToString
	mj := syncMemberJSON{ID: m.ID, DisplayName: m.DisplayName, Role: m.Role, PersonalPK: b64(m.PersonalPK),
		AccountAuthPK: b64(m.AccountAuthPK), Status: m.Status, CreatedAt: m.CreatedAt}
	if m.ApprovalSig != nil {
		s := b64(m.ApprovalSig)
		mj.ApprovalSig = &s
	}
	return mj
}
