package ops

import (
	"context"
	"time"

	"gilkaxa/server/internal/store"
)

// 削除ジョブの既定値。
const (
	// DefaultHistoryRetention は tombstone と履歴の保持期間(ARCH B.3、Q-03)。
	DefaultHistoryRetention = 30 * 24 * time.Hour
	// DefaultNonceMaxAge はノンスの保持期間。時刻窓(±300 秒)の 2 倍で、窓を過ぎたノンスは再利用されても拒否される(ts 窓)。
	DefaultNonceMaxAge = 600 * time.Second
	// DefaultOpsEventRetention は ops_event の保持期間(FR-029)。【仮定】90 日(PRD に値の指定なし)。
	// GILKAXA_OPS_EVENT_RETENTION_DAYS で変えられる。
	DefaultOpsEventRetention = 90 * 24 * time.Hour
)

// opsEventKeepLatest は、保持期間を過ぎても最新の 1 件だけは残す ops_event の組。
// 管理者への表示(GET /v1/admin/status の last_backup / last_recovery)とセルフチェック(最後のバックアップの成否)が読むため。
// 残すのは運用の記録 1 件ずつ(時刻・成否・メンバーと端末の ID)で、アイテムの内容は含まない。
var opsEventKeepLatest = [][]string{
	{store.OpsKindBackup, store.OpsKindBackupFailed},
	{store.OpsKindMemberRecovered},
	{store.OpsKindMemberFamilyRecovered},
}

// PurgeConfig は削除ジョブの設定。0 以下の項目は既定値になる。
type PurgeConfig struct {
	HistoryRetention  time.Duration
	NonceMaxAge       time.Duration
	OpsEventRetention time.Duration
}

// PurgeResult は削除した件数。
type PurgeResult struct {
	ItemVersions int64
	Nonces       int64
	OpsEvents    int64
}

// RunPurge は期限切れのデータを 1 トランザクションで削除する。実行の間隔は呼び出し側(main の定期処理)が決める。
//   - 履歴: 上書きされた時刻(次の版の created_at)が now - HistoryRetention より古い版のうち、現行値(最大 version)と直前版を除いたもの。
//     tombstone も履歴として同じ条件で消える(現行値が tombstone の場合は、その tombstone と直前版が残る)。
//   - ノンス: ts が now - NonceMaxAge より古い request_nonce。
//   - ops_event: ts が now - OpsEventRetention より古いもの。ただし opsEventKeepLatest の組ごとに最新の 1 件は残す。
//
// 時刻は clock(nil なら実時計)から読む(NFR-010)。
func RunPurge(ctx context.Context, st *store.Store, clock store.Clock, cfg PurgeConfig) (PurgeResult, error) {
	if clock == nil {
		clock = store.SystemClock
	}
	if cfg.HistoryRetention <= 0 {
		cfg.HistoryRetention = DefaultHistoryRetention
	}
	if cfg.NonceMaxAge <= 0 {
		cfg.NonceMaxAge = DefaultNonceMaxAge
	}
	if cfg.OpsEventRetention <= 0 {
		cfg.OpsEventRetention = DefaultOpsEventRetention
	}
	now := clock.Now()
	var res PurgeResult
	err := st.Update(ctx, func(q *store.Queries) error {
		var err error
		if res.ItemVersions, err = q.PurgeItemVersions(ctx, now.Add(-cfg.HistoryRetention).Unix()); err != nil {
			return err
		}
		if res.Nonces, err = q.PurgeNonces(ctx, now.Add(-cfg.NonceMaxAge).Unix()); err != nil {
			return err
		}
		if res.OpsEvents, err = q.PurgeOpsEvents(ctx, now.Add(-cfg.OpsEventRetention).Unix(), opsEventKeepLatest...); err != nil {
			return err
		}
		_, err = q.PurgeAuthChallenges(ctx) // 期限切れの認証チャレンジ(件数は報告しない)
		return err
	})
	if err != nil {
		return PurgeResult{}, err
	}
	return res, nil
}
