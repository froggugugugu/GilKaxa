package service

import (
	"context"
	"errors"

	"gilkaxa/server/internal/store"
)

// ItemService はアイテム版の書き込みと履歴の読み取り(付録 B.3)。
// 判定順は VersionLedger(shared/domain)と同じ: 権限(403)→ 存在(404)→ base_version(409)。
// 鍵の世代(409 stale_key_generation。ADR-020 判断 4)は最後に見る(どちらの 409 でも端末は最新を受けて封じ直すので、
// 先に版の食い違いを返す方が往復が少ない)。
type ItemService struct {
	st    *store.Store
	proto int
}

// NewItemService は ItemService を作る。
func NewItemService(st *store.Store) *ItemService { return &ItemService{st: st, proto: ProtoSharing} }

// ForProto は、要求の規約バージョン proto で動く ItemService を返す。ProtoSharing より小さい版の端末には
// 共有の保管庫を「メンバーでない」として扱う(同期で見せないのと同じ。一覧・履歴・書き込みも拒む。ADR-020 D-8)。
func (s *ItemService) ForProto(proto int) *ItemService { return &ItemService{st: s.st, proto: proto} }

// sharedHidden は、この要求の版には保管庫 v を見せないかを返す。
func (s *ItemService) sharedHidden(v store.Vault) bool {
	return s.proto < ProtoSharing && v.Kind != "personal"
}

// Put は新しい版を追加する。baseVersion が最新版と一致すれば version = head + 1(新規は 0)。
// 不一致は *ItemConflictError。アイテムが無いのに baseVersion != 0 は ErrItemNotFound。
// 最新版が tombstone でも、一致する baseVersion なら復元の版として追加できる。
func (s *ItemService) Put(ctx context.Context, m store.Member, vaultID, itemID string, baseVersion int64, blob []byte) (store.ItemVersion, error) {
	return s.write(ctx, m, vaultID, itemID, baseVersion, blob, false, 1, false)
}

// PutSealed は Put に、blob を封じた鍵の世代 keyGeneration と、封じ直しだけの版の印 resealed を付ける。
// keyGeneration が保管庫の今の世代と違えば *StaleKeyGenerationError(版の判定の後)。
func (s *ItemService) PutSealed(ctx context.Context, m store.Member, vaultID, itemID string, baseVersion int64, blob []byte, keyGeneration int64, resealed bool) (store.ItemVersion, error) {
	return s.write(ctx, m, vaultID, itemID, baseVersion, blob, false, keyGeneration, resealed)
}

// Delete は tombstone 版(deleted = true、空の blob)を追加する。
// アイテムが無い、または最新版が既に tombstone なら ErrItemNotFound(判定は権限 → base_version の後)。
// tombstone は暗号文を持たないので世代を確かめない(版には保管庫の今の世代を入れる)。
func (s *ItemService) Delete(ctx context.Context, m store.Member, vaultID, itemID string, baseVersion int64) (store.ItemVersion, error) {
	return s.write(ctx, m, vaultID, itemID, baseVersion, nil, true, 0, false)
}

func (s *ItemService) write(ctx context.Context, m store.Member, vaultID, itemID string, base int64, blob []byte, del bool, keyGen int64, resealed bool) (store.ItemVersion, error) {
	var out store.ItemVersion
	err := s.st.Update(ctx, func(q *store.Queries) error {
		role, err := memberRole(ctx, q, vaultID, m.ID)
		if err != nil {
			return err
		}
		vault, err := q.GetVault(ctx, vaultID)
		if err != nil {
			return err
		}
		// 規約バージョン 1 の端末には共有の保管庫を見せない(役割より先に判定する。見るだけの人にも not_member)
		if s.sharedHidden(vault) {
			return ErrVaultNotMember
		}
		if role == "viewer" {
			return ErrViewerCannotWrite
		}
		if m.Status != "active" {
			return ErrMemberNotApproved
		}
		head, err := q.GetLatestItemVersion(ctx, vaultID, itemID)
		switch {
		case errors.Is(err, store.ErrNotFound):
			if del || base != 0 {
				return ErrItemNotFound
			}
			head = store.ItemVersion{}
		case err != nil:
			return err
		}
		if base != head.Version {
			return &ItemConflictError{Latest: head}
		}
		if del && head.Deleted {
			return ErrItemNotFound
		}
		if del {
			keyGen, resealed = vault.KeyGeneration, false
		} else if keyGen != vault.KeyGeneration {
			return &StaleKeyGenerationError{Current: vault.KeyGeneration}
		}
		// 封じ直しの印は「古い世代で封じられた、削除されていない最新版を、今の世代で封じ直す」ときだけ認める。
		// それ以外(新規・削除済みからの復元・すでに今の世代の版)に付けると、内容の改変を封じ直しに見せられる(セキュリティ監査 MEDIUM-2)。
		if resealed && (head.Version == 0 || head.Deleted || head.KeyGeneration >= vault.KeyGeneration) {
			return badInput("resealed is only allowed when re-sealing a live version from an older key generation")
		}
		nv := store.ItemVersion{
			VaultID: vaultID, ItemID: itemID, Version: head.Version + 1,
			Blob: blob, Deleted: del, AuthorMember: m.ID, KeyGeneration: keyGen, Resealed: resealed,
		}
		// 封じ直しの版には、元の更新者・更新日時を前の版から写す(前の版も封じ直しなら、その版の値を引き継ぐ)。
		// 古い世代の版は 30 日で消えるので、消えた後も「最後に編集した人と時刻」を返せるようにする(端末の申告は使わない)。
		if resealed {
			nv.OrigAuthorMember, nv.OrigCreatedAt = resealOrigin(head)
		}
		v, err := q.AppendItemVersion(ctx, nv)
		if err != nil {
			var ce *store.VersionConflictError
			if errors.As(err, &ce) { // 同一トランザクション内なので通常は起きない(防御)
				cur, gerr := q.GetLatestItemVersion(ctx, vaultID, itemID)
				if gerr != nil {
					return gerr
				}
				return &ItemConflictError{Latest: cur}
			}
			return err
		}
		out = v
		return nil
	})
	return out, err
}

// Versions はアイテムの全版を version 降順で返す。保管庫のメンバー(editor / viewer)なら読める。
func (s *ItemService) Versions(ctx context.Context, m store.Member, vaultID, itemID string) ([]store.ItemVersion, error) {
	var vs []store.ItemVersion
	// 権限と版を、1 つの読み取り取引で同じ時点から読む
	err := s.st.View(ctx, func(q *store.Queries) error {
		if _, err := memberRole(ctx, q, vaultID, m.ID); err != nil {
			return err
		}
		if s.proto < ProtoSharing {
			v, err := q.GetVault(ctx, vaultID)
			if err != nil {
				return err
			}
			if s.sharedHidden(v) {
				return ErrVaultNotMember
			}
		}
		var err error
		vs, err = q.ListItemVersions(ctx, vaultID, itemID)
		return err
	})
	if err != nil {
		return nil, err
	}
	if len(vs) == 0 {
		return nil, ErrItemNotFound
	}
	for i, j := 0, len(vs)-1; i < j; i, j = i+1, j-1 {
		vs[i], vs[j] = vs[j], vs[i]
	}
	return vs, nil
}

// memberRole は保管庫での役割を返す。メンバーでなければ ErrVaultNotMember。
func memberRole(ctx context.Context, q *store.Queries, vaultID, memberID string) (string, error) {
	ms, err := q.GetMembership(ctx, vaultID, memberID)
	if errors.Is(err, store.ErrNotFound) {
		return "", ErrVaultNotMember
	}
	return ms.Role, err
}

// resealOrigin は、head を封じ直した版に持たせる元の更新者・更新日時を返す。
// head が封じ直しで元の値を持っていれば引き継ぎ、そうでなければ head の更新者・更新日時
// (head が 0005 より前の封じ直しで元の値を持たないときも、分かるいちばん近い値として head の値)。
func resealOrigin(head store.ItemVersion) (*string, *int64) {
	if head.Resealed && head.OrigAuthorMember != nil && head.OrigCreatedAt != nil {
		return head.OrigAuthorMember, head.OrigCreatedAt
	}
	author, at := head.AuthorMember, head.CreatedAt
	return &author, &at
}
