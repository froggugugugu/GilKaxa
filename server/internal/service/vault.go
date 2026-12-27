package service

import (
	"context"
	"errors"
	"strconv"
	"strings"

	"gilkaxa/server/internal/store"
)

// 共有の保管庫(FR-020。ADR-020)。権限はサーバーが強制する(判断 7):
//   - メンバーの追加・除外・権限の変更・鍵の作り直しは保管庫の持ち主だけ(判断 2)。管理者の役割は保管庫の権限を何も持たない。
//   - 個人の保管庫にはメンバーを足せない。
//   - 鍵の包みと名簿の署名は検証しない(検証は端末)。サーバーは暗号文と包みをそのまま保存する。
//
// 判定順は 権限(403)→ 存在(404)→ 状態(409)。

// 共有の保管庫のサービスが返すエラー。
var (
	// ErrNotOwner は保管庫のメンバーだが持ち主ではない(403 not_owner)。
	ErrNotOwner = errors.New("service: vault owner required")
	// ErrPersonalVault は個人の保管庫ではできない操作(403 personal_vault)。
	ErrPersonalVault = errors.New("service: not allowed on a personal vault")
	// ErrVaultMemberNotFound は対象のメンバーが居ない、または保管庫のメンバーではない(404)。
	ErrVaultMemberNotFound = errors.New("service: vault member not found")
	// ErrMemberNotActive は対象のメンバーが active ではない(409 member_not_active)。
	ErrMemberNotActive = errors.New("service: member is not active")
	// ErrOwnerCannotLeave は持ち主が自分を外そうとした(409 owner_cannot_leave)。
	ErrOwnerCannotLeave = errors.New("service: owner cannot leave the vault")
	// ErrVaultLimit は保管庫の数の上限(持ち主ごと・メンバーごと)に達した(409 vault_limit_reached)。
	ErrVaultLimit = errors.New("service: vault limit reached")
)

// MaxSharedVaultsPerMember は、1 人が持ち主になれる共有の保管庫の数と、1 人が入れる共有の保管庫の数の上限(【仮定】50)。
// 保管庫への追加は相手の同意なしにできるので、上限が無いと他人の同期を重くできる(セキュリティ監査 MEDIUM-3)。
const MaxSharedVaultsPerMember = 50

// KeyWrapsMissingError は、メンバーの追加で、版が残っている世代の包みが足りない(409 key_wraps_missing)。
// Missing は足りない世代(昇順)。包みの無い世代の版は、入った人には開けない。
type KeyWrapsMissingError struct {
	Missing []int64
}

func (e *KeyWrapsMissingError) Error() string {
	return "service: key wraps missing for some generations"
}

// 共有の保管庫の操作の ops_event.kind(セキュリティ監査 LOW-14)。detail は ID と世代だけ(名前・内容・鍵を含めない)。
const (
	OpsVaultMemberAdded   = "vault_member_added"
	OpsVaultMemberRemoved = "vault_member_removed"
	OpsVaultRotated       = "vault_rotated"
	OpsVaultOwnerSet      = "vault_owner_appointed"
)

// VaultService は共有の保管庫の作成とメンバーの出し入れ。
type VaultService struct {
	st    *store.Store
	clock store.Clock
}

// NewVaultService は VaultService を作る。clock が nil なら実時計。
func NewVaultService(st *store.Store, clock store.Clock) *VaultService {
	if clock == nil {
		clock = store.SystemClock
	}
	return &VaultService{st: st, clock: clock}
}

// WrapInput は 1 世代ぶんの鍵の包み(送り主つき。長さは API 層が確かめる)。
type WrapInput struct {
	KeyGeneration int64
	WrappedVK     []byte
}

// Create は共有の保管庫を作る。actor が持ち主・editor になり、世代は 1。wrappedVK は本人宛ての送り主つきの包み。
// 承認待ちのメンバーは ErrMemberNotApproved、ID の衝突は ErrIDConflict。
func (s *VaultService) Create(ctx context.Context, actor store.Member, vaultID string, metaBlob, wrappedVK []byte) (store.Vault, error) {
	var out store.Vault
	err := s.st.Update(ctx, func(q *store.Queries) error {
		// 状態は取引の中で読み直す(認証の後に家族から削除された人が作れないようにする。セキュリティ監査 LOW-9)。
		cur, err := q.GetMember(ctx, actor.ID)
		if err != nil {
			return err
		}
		if cur.Status != "active" {
			return ErrMemberNotApproved
		}
		if n, err := q.CountSharedVaultsOwnedBy(ctx, actor.ID); err != nil {
			return err
		} else if n >= MaxSharedVaultsPerMember {
			return ErrVaultLimit
		}
		if n, err := q.CountSharedMemberships(ctx, actor.ID); err != nil {
			return err
		} else if n >= MaxSharedVaultsPerMember {
			return ErrVaultLimit
		}
		v := store.Vault{ID: vaultID, Kind: "shared", MetaBlob: metaBlob, CreatedAt: s.clock.Now().Unix(),
			OwnerMember: &actor.ID, KeyGeneration: 1}
		if _, err := q.InsertVault(ctx, v); err != nil {
			return err
		}
		if _, err := q.UpsertMembership(ctx, store.Membership{VaultID: vaultID, MemberID: actor.ID, Role: "editor", KeyGeneration: 1}); err != nil {
			return err
		}
		if _, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: vaultID, MemberID: actor.ID, KeyGeneration: 1,
			WrappedVK: wrappedVK, WrappedBy: &actor.ID}); err != nil {
			return err
		}
		out = v
		return nil
	})
	if errors.Is(err, store.ErrAlreadyExists) {
		return store.Vault{}, ErrIDConflict
	}
	return out, err
}

// ownedSharedVault は actor が持ち主の共有の保管庫を返す。
// メンバーでなければ ErrVaultNotMember(存在を区別しない)、持ち主でなければ ErrNotOwner、個人の保管庫なら ErrPersonalVault。
func ownedSharedVault(ctx context.Context, q *store.Queries, vaultID string, actor store.Member) (store.Vault, error) {
	if _, err := memberRole(ctx, q, vaultID, actor.ID); err != nil {
		return store.Vault{}, err
	}
	v, err := q.GetVault(ctx, vaultID)
	if err != nil {
		return store.Vault{}, err
	}
	if v.OwnerMember == nil || *v.OwnerMember != actor.ID {
		return store.Vault{}, ErrNotOwner
	}
	if v.Kind != "shared" {
		return store.Vault{}, ErrPersonalVault
	}
	// 状態は取引の中で読み直す(認証の後に変わっていても、古い状態で通さない)。
	cur, err := q.GetMember(ctx, actor.ID)
	if err != nil {
		return store.Vault{}, err
	}
	if cur.Status != "active" {
		return store.Vault{}, ErrMemberNotApproved
	}
	return v, nil
}

// PutMember は持ち主 actor が、保管庫にメンバー memberID を足す、または権限を変える。
//   - 追加(まだメンバーでない): wraps は対象宛ての包み。今の世代は必須(無ければ *StaleKeyGenerationError)、世代は 1〜今の世代で重複なし
//     (違反は *InputError)。版が残っている世代(tombstone を除く)の包みがすべて要る(足りなければ *KeyWrapsMissingError)。
//     対象は active のメンバーに限る(ErrMemberNotActive)。対象が入っている共有の保管庫が上限なら ErrVaultLimit。
//     途中から入った人に届くよう、vault と全員の membership の変更を新しい seq で積み直す。
//   - 権限の変更(すでにメンバー): wraps は空でなければならない。持ち主自身の権限は変えられない(*InputError)。
//
// 対象のメンバーが居なければ ErrVaultMemberNotFound。
func (s *VaultService) PutMember(ctx context.Context, actor store.Member, vaultID, memberID, role string, wraps []WrapInput) (store.Membership, error) {
	if role != "editor" && role != "viewer" {
		return store.Membership{}, badInput("invalid role")
	}
	var out store.Membership
	err := s.st.Update(ctx, func(q *store.Queries) error {
		v, err := ownedSharedVault(ctx, q, vaultID, actor)
		if err != nil {
			return err
		}
		target, err := q.GetMember(ctx, memberID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrVaultMemberNotFound
		} else if err != nil {
			return err
		}
		cur, err := q.GetMembership(ctx, vaultID, memberID)
		switch {
		case err == nil: // 権限の変更
			if len(wraps) != 0 {
				return badInput("key_wraps is not allowed when changing a role")
			}
			if memberID == actor.ID {
				return badInput("the owner is always an editor")
			}
			cur.Role = role
			if _, err := q.UpsertMembership(ctx, cur); err != nil {
				return err
			}
			out = cur
			return nil
		case !errors.Is(err, store.ErrNotFound):
			return err
		}
		// 追加
		if target.Status != "active" {
			return ErrMemberNotActive
		}
		seen := map[int64]bool{}
		for _, w := range wraps {
			if w.KeyGeneration < 1 || w.KeyGeneration > v.KeyGeneration || seen[w.KeyGeneration] {
				return badInput("invalid key_wraps generation")
			}
			seen[w.KeyGeneration] = true
		}
		if !seen[v.KeyGeneration] {
			return &StaleKeyGenerationError{Current: v.KeyGeneration}
		}
		gens, err := q.ListItemKeyGenerations(ctx, vaultID)
		if err != nil {
			return err
		}
		var missing []int64
		for _, g := range gens {
			if !seen[g] {
				missing = append(missing, g)
			}
		}
		if len(missing) > 0 {
			return &KeyWrapsMissingError{Missing: missing}
		}
		if n, err := q.CountSharedMemberships(ctx, memberID); err != nil {
			return err
		} else if n >= MaxSharedVaultsPerMember {
			return ErrVaultLimit
		}
		// 途中から入った人のカーソルは保管庫の過去の変更を通り過ぎている。保管庫の行 → 全員の membership → 本人宛ての包みの順に、新しい seq で届ける。
		if _, err := q.TouchVault(ctx, vaultID); err != nil {
			return err
		}
		others, err := q.ListMemberships(ctx, vaultID)
		if err != nil {
			return err
		}
		for _, o := range others {
			if _, err := q.TouchMembership(ctx, vaultID, o.MemberID); err != nil {
				return err
			}
		}
		out = store.Membership{VaultID: vaultID, MemberID: memberID, Role: role, KeyGeneration: v.KeyGeneration}
		if _, err := q.UpsertMembership(ctx, out); err != nil {
			return err
		}
		if err := q.DeleteMembershipRemoved(ctx, vaultID, memberID); err != nil {
			return err
		}
		for _, w := range wraps {
			if _, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: vaultID, MemberID: memberID, KeyGeneration: w.KeyGeneration,
				WrappedVK: w.WrappedVK, WrappedBy: &actor.ID}); err != nil {
				return err
			}
		}
		return q.InsertOpsEvent(ctx, OpsVaultMemberAdded, "vault_id="+vaultID+" member_id="+memberID+" by="+actor.ID)
	})
	return out, err
}

// RemoveMember は保管庫からメンバー memberID を外し、外した後の保管庫を返す。行えるのは持ち主(他人を外す)と本人(自分から抜ける)。
// 対象の membership とその人宛ての包みを消し、保管庫に作り直し待ちの印を付ける。外れたことは同期で本人と残りのメンバーに届く。
// 持ち主が自分を外そうとすれば ErrOwnerCannotLeave、対象がメンバーでなければ ErrVaultMemberNotFound。
func (s *VaultService) RemoveMember(ctx context.Context, actor store.Member, vaultID, memberID string) (store.Vault, error) {
	var out store.Vault
	err := s.st.Update(ctx, func(q *store.Queries) error {
		if memberID == actor.ID { // 本人の退出
			if _, err := memberRole(ctx, q, vaultID, actor.ID); err != nil {
				return err
			}
			v, err := q.GetVault(ctx, vaultID)
			if err != nil {
				return err
			}
			if v.Kind != "shared" {
				return ErrPersonalVault
			}
			if v.OwnerMember != nil && *v.OwnerMember == actor.ID {
				return ErrOwnerCannotLeave
			}
		} else if _, err := ownedSharedVault(ctx, q, vaultID, actor); err != nil {
			return err
		}
		if err := removeFromVault(ctx, q, vaultID, memberID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsVaultMemberRemoved, "vault_id="+vaultID+" member_id="+memberID+" by="+actor.ID); err != nil {
			return err
		}
		var err error
		out, err = q.GetVault(ctx, vaultID)
		return err
	})
	return out, err
}

// removeFromVault は membership と包みを消し、外れた記録を残し、作り直し待ちの印を付ける(トランザクション内で呼ぶ)。
// 対象がメンバーでなければ ErrVaultMemberNotFound。
func removeFromVault(ctx context.Context, q *store.Queries, vaultID, memberID string) error {
	ms, err := q.GetMembership(ctx, vaultID, memberID)
	if errors.Is(err, store.ErrNotFound) {
		return ErrVaultMemberNotFound
	} else if err != nil {
		return err
	}
	seq, err := q.DeleteMembership(ctx, vaultID, memberID)
	if err != nil {
		return err
	}
	if _, err := q.DeleteKeyWraps(ctx, vaultID, memberID); err != nil {
		return err
	}
	if err := q.PutMembershipRemoved(ctx, store.MembershipRemoved{VaultID: vaultID, MemberID: memberID, Seq: seq,
		Role: ms.Role, KeyGeneration: ms.KeyGeneration}); err != nil {
		return err
	}
	if err := q.SetVaultRotationPending(ctx, vaultID, true); err != nil {
		return err
	}
	_, err = q.TouchVault(ctx, vaultID)
	return err
}

// 現行の版の取り直しの件数の既定と上限。
const (
	DefaultVaultItemsLimit = 200
	MaxVaultItemsLimit     = 1000
)

// CurrentItems は保管庫の各アイテムの最新版(tombstone を含む)を item_id の昇順で返す(途中から入ったメンバーの取り直し。判断 8)。
// 保管庫のメンバー(editor / viewer)だけが読める。after は直前のページの最後の item_id(初回は空)。
func (s *VaultService) CurrentItems(ctx context.Context, actor store.Member, vaultID, after string, limit int) (items []store.ItemVersion, hasMore bool, err error) {
	if limit < 1 {
		limit = DefaultVaultItemsLimit
	}
	if limit > MaxVaultItemsLimit {
		limit = MaxVaultItemsLimit
	}
	err = s.st.View(ctx, func(q *store.Queries) error {
		if _, err := memberRole(ctx, q, vaultID, actor.ID); err != nil {
			return err
		}
		var err error
		items, err = q.ListCurrentItems(ctx, vaultID, after, limit+1)
		return err
	})
	if err != nil {
		return nil, false, err
	}
	if len(items) > limit {
		return items[:limit], true, nil
	}
	return items, false, nil
}

// ---- 鍵の作り直しと持ち主の指名(T124。ADR-020 判断 5 / 6) ----

var (
	// ErrKeyWrapsMismatch は作り直しの包みの宛先が、残るメンバーと一致しない(409 key_wraps_mismatch)。
	ErrKeyWrapsMismatch = errors.New("service: key wraps do not match the remaining members")
	// ErrOwnerExists は持ち主が居る保管庫に持ち主を指名しようとした(409 owner_exists)。
	ErrOwnerExists = errors.New("service: vault already has an owner")
	// ErrVaultNotFound は保管庫が無い(管理者の操作だけが返す。404)。
	ErrVaultNotFound = errors.New("service: vault not found")
)

// MemberWrap は 1 人宛ての新しい世代の包み。
type MemberWrap struct {
	MemberID  string
	WrappedVK []byte
}

// Rotate は持ち主 actor が保管庫の鍵を作り直す。1 つのトランザクションで、remove のメンバーの membership と包みを消し、
// 世代を fromGeneration + 1 に進め、残る全員へ新しい世代の包みを保存し、保管庫の meta_blob を metaBlob(新しい世代の鍵で
// 封じ直した保管庫名)に置き換え、作り直し待ちを消す。meta_blob を置き換えないと、外れた人が持っている古い鍵で
// 以後の保管庫名を読める(セキュリティ監査 LOW-12)。
//   - fromGeneration が今の世代と違えば *StaleKeyGenerationError(2 台が同時に作り直すのを止める)。
//   - remove のメンバーが保管庫に居なければ ErrVaultMemberNotFound、持ち主自身なら ErrOwnerCannotLeave。
//   - wraps の宛先が、残るメンバーの集合とちょうど一致しなければ ErrKeyWrapsMismatch(包み漏れを止める)。
//
// 古い世代の包みは残す(封じ直されていない版と履歴を、残るメンバーが開くため)。
func (s *VaultService) Rotate(ctx context.Context, actor store.Member, vaultID string, fromGeneration int64, remove []string, wraps []MemberWrap, metaBlob []byte) (store.Vault, error) {
	var out store.Vault
	err := s.st.Update(ctx, func(q *store.Queries) error {
		v, err := ownedSharedVault(ctx, q, vaultID, actor)
		if err != nil {
			return err
		}
		if fromGeneration != v.KeyGeneration {
			return &StaleKeyGenerationError{Current: v.KeyGeneration}
		}
		removed := map[string]bool{}
		for _, id := range remove {
			if id == actor.ID {
				return ErrOwnerCannotLeave
			}
			if removed[id] {
				return badInput("duplicate remove_members")
			}
			removed[id] = true
			if err := removeFromVault(ctx, q, vaultID, id); err != nil {
				return err
			}
		}
		rest, err := q.ListMemberships(ctx, vaultID)
		if err != nil {
			return err
		}
		want := map[string]bool{}
		for _, m := range rest {
			want[m.MemberID] = true
		}
		if len(wraps) != len(want) {
			return ErrKeyWrapsMismatch
		}
		seen := map[string]bool{}
		for _, w := range wraps {
			if !want[w.MemberID] || seen[w.MemberID] {
				return ErrKeyWrapsMismatch
			}
			seen[w.MemberID] = true
		}
		next := v.KeyGeneration + 1
		if err := q.AdvanceVaultGeneration(ctx, vaultID, v.KeyGeneration); err != nil {
			return err
		}
		if err := q.SetMembershipKeyGenerations(ctx, vaultID, next); err != nil {
			return err
		}
		// 保管庫(新しい世代・封じ直した meta_blob)→ membership → 包みの順に届ける。
		if _, err := q.UpdateVaultMeta(ctx, vaultID, metaBlob); err != nil {
			return err
		}
		for _, m := range rest {
			if _, err := q.TouchMembership(ctx, vaultID, m.MemberID); err != nil {
				return err
			}
		}
		for _, w := range wraps {
			if _, err := q.InsertKeyWrap(ctx, store.KeyWrap{VaultID: vaultID, MemberID: w.MemberID, KeyGeneration: next,
				WrappedVK: w.WrappedVK, WrappedBy: &actor.ID}); err != nil {
				return err
			}
		}
		if err := q.InsertVaultRotation(ctx, store.VaultRotation{VaultID: vaultID, KeyGeneration: next, RotatedBy: actor.ID,
			RemovedMembers: strings.Join(remove, ",")}); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsVaultRotated, "vault_id="+vaultID+" key_generation="+strconv.FormatInt(next, 10)+" by="+actor.ID); err != nil {
			return err
		}
		out, err = q.GetVault(ctx, vaultID)
		return err
	})
	return out, err
}

// OwnerlessVault は持ち主が居ない共有の保管庫(管理者が持ち主を指名するための情報。内容も鍵も含まない)。
type OwnerlessVault struct {
	VaultID   string
	MemberIDs []string
}

// Ownerless は持ち主が居ない共有の保管庫と、そのメンバーの ID を返す。管理者以外は ErrNotAdmin。
// メンバーが 1 人も残っていない保管庫は出さない(指名できる人が居ない。データは消さずに残す)。
func (s *VaultService) Ownerless(ctx context.Context, actor store.Member) ([]OwnerlessVault, error) {
	if actor.Role != "admin" {
		return nil, ErrNotAdmin
	}
	out := []OwnerlessVault{}
	err := s.st.View(ctx, func(q *store.Queries) error {
		ids, err := q.ListOwnerlessSharedVaults(ctx)
		if err != nil {
			return err
		}
		for _, id := range ids {
			ms, err := q.ListMemberships(ctx, id)
			if err != nil {
				return err
			}
			ov := OwnerlessVault{VaultID: id, MemberIDs: make([]string, 0, len(ms))}
			for _, m := range ms {
				ov.MemberIDs = append(ov.MemberIDs, m.MemberID)
			}
			out = append(out, ov)
		}
		return nil
	})
	return out, err
}

// AppointOwner は管理者 actor が、持ち主の居ない共有の保管庫の持ち主に memberID を指名する(ADR-020 判断 2)。
// 指名に鍵は要らない(管理者は保管庫の中身も鍵も得ない)。指名された人は editor になり、その端末が鍵を作り直す。
// 管理者以外は ErrNotAdmin、保管庫が無い・共有でないなら ErrVaultNotFound、持ち主が居れば ErrOwnerExists、
// 対象が保管庫のメンバーでなければ ErrVaultMemberNotFound、active でなければ ErrMemberNotActive。
func (s *VaultService) AppointOwner(ctx context.Context, actor store.Member, vaultID, memberID string) (store.Vault, error) {
	if actor.Role != "admin" {
		return store.Vault{}, ErrNotAdmin
	}
	var out store.Vault
	err := s.st.Update(ctx, func(q *store.Queries) error {
		v, err := q.GetVault(ctx, vaultID)
		if errors.Is(err, store.ErrNotFound) || (err == nil && v.Kind != "shared") {
			return ErrVaultNotFound
		} else if err != nil {
			return err
		}
		if v.OwnerMember != nil {
			return ErrOwnerExists
		}
		ms, err := q.GetMembership(ctx, vaultID, memberID)
		if errors.Is(err, store.ErrNotFound) {
			return ErrVaultMemberNotFound
		} else if err != nil {
			return err
		}
		m, err := q.GetMember(ctx, memberID)
		if err != nil {
			return err
		}
		if m.Status != "active" {
			return ErrMemberNotActive
		}
		if err := q.SetVaultOwner(ctx, vaultID, &memberID); err != nil {
			return err
		}
		if ms.Role != "editor" {
			ms.Role = "editor"
			if _, err := q.UpsertMembership(ctx, ms); err != nil {
				return err
			}
		}
		if _, err := q.TouchVault(ctx, vaultID); err != nil {
			return err
		}
		if err := q.InsertOpsEvent(ctx, OpsVaultOwnerSet, "vault_id="+vaultID+" member_id="+memberID+" by="+actor.ID); err != nil {
			return err
		}
		out, err = q.GetVault(ctx, vaultID)
		return err
	})
	return out, err
}
