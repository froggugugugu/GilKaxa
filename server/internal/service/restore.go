package service

import (
	"context"
	"errors"

	"gilkaxa/server/internal/store"
)

// RestoreState は系統の識別子と直近の復元(付録 B.3a)。hello / sync / admin status の `restore_*` の元。
type RestoreState struct {
	Epoch      int64
	ID         string
	BaseID     *string // 復元していなければ nil
	HeadSeq    *int64  // 同上
	RestoredAt *int64  // 同上
	// Declared は現在の ID に対する管理者の宣言が登録済みか(restore_declaration の検索)。
	Declared bool
}

// NoRestoreID は meta が無い(DB を直接組み立てたテスト)とき、または Deps.Restore が未設定のときの restore_id。
const NoRestoreID = "00000000000000000000000000000000"

func restoreStateFromMeta(m store.Meta) RestoreState {
	return RestoreState{Epoch: m.RestoreEpoch, ID: m.RestoreID, BaseID: m.RestoreBaseID, HeadSeq: m.RestoreHeadSeq,
		RestoredAt: m.RestoredAt}
}

// readRestore は meta から RestoreState を読む。
func readRestore(ctx context.Context, q *store.Queries) (RestoreState, error) {
	m, err := q.GetMeta(ctx)
	if errors.Is(err, store.ErrNotFound) {
		// meta 行は起動時の EnsureServerID が必ず作る。無いのは DB を直接組み立てるテストだけなので、
		// 同期・状態の応答を 500 にせず「未復元・全 0 の ID」として返す。
		return RestoreState{ID: NoRestoreID}, nil
	}
	if err != nil {
		return RestoreState{}, err
	}
	rs := restoreStateFromMeta(m)
	if rs.Declared, err = q.HasRestoreDeclaration(ctx, m.RestoreID); err != nil {
		return RestoreState{}, err
	}
	return rs, nil
}

// RestoreService は復元の状態を読む。毎回 DB から読むので、サーバーの稼働中に mark-restored が実行されても反映される。
type RestoreService struct{ st *store.Store }

// NewRestoreService は RestoreService を作る。
func NewRestoreService(st *store.Store) *RestoreService { return &RestoreService{st: st} }

// State は現在の復元の状態を返す。
func (s *RestoreService) State(ctx context.Context) (RestoreState, error) {
	return readRestore(ctx, s.st.R)
}
