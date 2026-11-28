package service

import (
	"context"
	"encoding/json"
	"errors"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// MemberService は redeem(メンバー登録)と承認を担う。
type MemberService struct {
	st    *store.Store
	clock store.Clock
}

// NewMemberService は MemberService を作る。clock が nil なら実時計。
func NewMemberService(st *store.Store, clock store.Clock) *MemberService {
	if clock == nil {
		clock = store.SystemClock
	}
	return &MemberService{st: st, clock: clock}
}

// KDFParams は member.kdf_params(JSON)の中身。
type KDFParams struct {
	Alg      string `json:"alg"`
	OpsLimit int64  `json:"opslimit"`
	MemLimit int64  `json:"memlimit"`
}

// RedeemInput は検証済みの redeem 入力(バイナリは Base64 復号後)。
type RedeemInput struct {
	Token           string // パスの値そのまま
	MemberID        string
	DisplayName     string
	PersonalPK      []byte
	AccountAuthPK   []byte
	KDFSalt         []byte
	KDFParams       KDFParams
	EWrapPersonalSK []byte
	AdminSignWrap   []byte // 招待が admin のとき必須、member のとき禁止
	RecoveryWrap    []byte // 復旧コード由来の鍵で包んだ個人秘密鍵(member 72B / admin 104B)
	RecoveryAuthPK  []byte // 復旧用 Ed25519 公開鍵 32B
	DeviceID        string
	DeviceSignPK    []byte
	DeviceName      string
	VaultID         string
	VaultMetaBlob   []byte
	WrappedVK       []byte // crypto_box_seal(VK, personal_pk)。サーバーは中身を見ない
	// 署名ノンス(リプレイ防止の記録用)と時刻。
	Nonce string
	Ts    int64
}

// RedeemResult は登録結果。
type RedeemResult struct {
	MemberID        string
	DeviceID        string
	PersonalVaultID string
	Role            string
	Status          string
}

const (
	recoveryWrapMemberLen = 24 + 32 + 16      // 72
	recoveryWrapAdminLen  = 24 + 32 + 32 + 16 // 104
)

// Redeem は招待を使い切りにして、メンバー・端末・個人保管庫・保管庫鍵の包みを 1 トランザクションで登録する。
// どこかで失敗すれば全体を巻き戻し、招待は未使用のまま残る。
// 招待が無い・使用済み・期限切れは ErrInviteInvalid(区別しない)。管理者が既に居れば ErrAdminExists。
// ID の衝突は ErrIDConflict、入力の組み合わせ違反(admin_sign_wrap の要否)は *InputError。
func (s *MemberService) Redeem(ctx context.Context, in RedeemInput) (RedeemResult, error) {
	params, err := json.Marshal(in.KDFParams)
	if err != nil {
		return RedeemResult{}, err
	}
	var res RedeemResult
	err = s.st.Update(ctx, func(q *store.Queries) error {
		inv, err := q.RedeemInvite(ctx, ops.HashInviteToken(in.Token))
		if err != nil {
			return err
		}
		now := s.clock.Now().Unix()
		m := store.Member{
			ID: in.MemberID, DisplayName: in.DisplayName, Role: inv.Role,
			PersonalPK: in.PersonalPK, AccountAuthPK: in.AccountAuthPK,
			KDFSalt: in.KDFSalt, KDFParams: string(params), EWrapPersonalSK: in.EWrapPersonalSK,
			RecoveryWrap: in.RecoveryWrap, RecoveryAuthPK: in.RecoveryAuthPK,
			CreatedAt: now, Status: "pending",
		}
		// recovery_wrap は nonce(24) ‖ AEAD(個人秘密鍵 32B [‖ 管理者署名鍵の種 32B]) ‖ tag(16)。長さだけを見る(中身はサーバーに読めない)。
		wantRecoveryLen := recoveryWrapMemberLen
		if inv.Role == "admin" {
			wantRecoveryLen = recoveryWrapAdminLen
		}
		if len(in.RecoveryWrap) != wantRecoveryLen {
			return badInput("invalid recovery_wrap length")
		}
		switch inv.Role {
		case "admin":
			if len(in.AdminSignWrap) == 0 {
				return badInput("admin_sign_wrap is required for an admin invite")
			}
			if _, err := q.GetAdmin(ctx); err == nil {
				return store.ErrAdminExists
			} else if !errors.Is(err, store.ErrNotFound) {
				return err
			}
			m.AdminSignWrap = in.AdminSignWrap
			m.Status = "active" // 信頼の起点は招待 QR の署名公開鍵。自己承認は要らない
		default:
			if len(in.AdminSignWrap) != 0 {
				return badInput("admin_sign_wrap is not allowed for a member invite")
			}
		}
		if err := q.InsertMember(ctx, m); err != nil {
			return err
		}
		if err := q.InsertDevice(ctx, store.Device{
			ID: in.DeviceID, MemberID: in.MemberID, SignPK: in.DeviceSignPK, Name: in.DeviceName, Status: "active",
		}); err != nil {
			return err
		}
		if _, err := q.InsertVault(ctx, store.Vault{ID: in.VaultID, Kind: "personal", MetaBlob: in.VaultMetaBlob, CreatedAt: now}); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: in.VaultID, MemberID: in.MemberID, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		if _, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: in.VaultID, MemberID: in.MemberID, KeyGeneration: 1, WrappedVK: in.WrappedVK}); err != nil {
			return err
		}
		if err := q.ConsumeNonce(ctx, in.DeviceID, in.Nonce, in.Ts); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, "member_redeemed", "role="+inv.Role); err != nil {
			return err
		}
		res = RedeemResult{MemberID: in.MemberID, DeviceID: in.DeviceID, PersonalVaultID: in.VaultID, Role: inv.Role, Status: m.Status}
		return nil
	})
	return res, mapStoreErr(err)
}

// Approve は管理者 actor がメンバーの承認署名を保存する(署名の検証は端末側。A.5)。
// 対象が居なければ ErrMemberNotFound、管理者自身・無効化済みなら *InputError。
// 既に承認済みなら何も変えずに現在の行を返す(冪等)。
func (s *MemberService) Approve(ctx context.Context, actor store.Member, memberID string, approvalSig []byte) (store.Member, error) {
	if actor.Role != "admin" {
		return store.Member{}, ErrNotAdmin
	}
	var out store.Member
	err := s.st.Update(ctx, func(q *store.Queries) error {
		m, err := q.GetMember(ctx, memberID)
		if err != nil {
			return err
		}
		switch {
		case m.Role == "admin":
			return badInput("admin does not need approval")
		case m.Status == "disabled":
			return badInput("member is disabled")
		case m.Status == "active" && m.ApprovalSig != nil:
			out = m
			return nil
		}
		if err := q.ApproveMember(ctx, memberID, approvalSig); err != nil {
			return err
		}
		out, err = q.GetMember(ctx, memberID)
		return err
	})
	return out, mapStoreErr(err)
}

// mapStoreErr は store のエラーをサービスのエラーへ変換する。
func mapStoreErr(err error) error {
	switch {
	case err == nil:
		return nil
	case errors.Is(err, store.ErrInviteUnusable):
		return ErrInviteInvalid
	case errors.Is(err, store.ErrAdminExists):
		return ErrAdminExists
	case errors.Is(err, store.ErrAlreadyExists):
		return ErrIDConflict
	case errors.Is(err, store.ErrNonceReused):
		return ErrNonceReused
	case errors.Is(err, store.ErrNotFound):
		return ErrMemberNotFound
	}
	return err
}
