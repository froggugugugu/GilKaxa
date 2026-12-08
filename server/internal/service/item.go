package service

import (
	"context"
	"errors"

	"gilkaxa/server/internal/store"
)

// ItemService はアイテム版の書き込みと履歴の読み取り(付録 B.3)。
// 判定順は VersionLedger(shared/domain)と同じ: 権限(403)→ 存在(404)→ base_version(409)。
type ItemService struct {
	st *store.Store
}

// NewItemService は ItemService を作る。
func NewItemService(st *store.Store) *ItemService { return &ItemService{st: st} }

// Put は新しい版を追加する。baseVersion が最新版と一致すれば version = head + 1(新規は 0)。
// 不一致は *ItemConflictError。アイテムが無いのに baseVersion != 0 は ErrItemNotFound。
// 最新版が tombstone でも、一致する baseVersion なら復元の版として追加できる。
func (s *ItemService) Put(ctx context.Context, m store.Member, vaultID, itemID string, baseVersion int64, blob []byte) (store.ItemVersion, error) {
	return s.write(ctx, m, vaultID, itemID, baseVersion, blob, false)
}

// Delete は tombstone 版(deleted = true、空の blob)を追加する。
// アイテムが無い、または最新版が既に tombstone なら ErrItemNotFound(判定は権限 → base_version の後)。
func (s *ItemService) Delete(ctx context.Context, m store.Member, vaultID, itemID string, baseVersion int64) (store.ItemVersion, error) {
	return s.write(ctx, m, vaultID, itemID, baseVersion, nil, true)
}

func (s *ItemService) write(ctx context.Context, m store.Member, vaultID, itemID string, base int64, blob []byte, del bool) (store.ItemVersion, error) {
	var out store.ItemVersion
	err := s.st.Update(ctx, func(q *store.Queries) error {
		role, err := memberRole(ctx, q, vaultID, m.ID)
		if err != nil {
			return err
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
		v, err := q.AppendItemVersion(ctx, store.ItemVersion{
			VaultID: vaultID, ItemID: itemID, Version: head.Version + 1,
			Blob: blob, Deleted: del, AuthorMember: m.ID,
		})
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
	if _, err := memberRole(ctx, s.st.R, vaultID, m.ID); err != nil {
		return nil, err
	}
	vs, err := s.st.R.ListItemVersions(ctx, vaultID, itemID)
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
