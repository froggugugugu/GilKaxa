package ops

import (
	"context"
	"time"

	"gilkaxa/server/internal/store"
)

// 削除ジョブの既定値。
const (
	// DefaultHistoryRetention は履歴・古い世代の版・ゴミ箱(削除の前の暗号文)の保持期間(ARCH B.3、Q-03。2026-12-25 人間の決定)。
	DefaultHistoryRetention = 30 * 24 * time.Hour
	// DefaultNonceMaxAge はノンスの保持期間。時刻窓(±300 秒)の 2 倍で、窓を過ぎたノンスは再利用されても拒否される(ts 窓)。
	DefaultNonceMaxAge = 600 * time.Second
	// DefaultOpsEventRetention は ops_event の保持期間(FR-029)。【仮定】90 日(PRD に値の指定なし)。
	// GILKAXA_OPS_EVENT_RETENTION_DAYS で変えられる。
	DefaultOpsEventRetention = 90 * 24 * time.Hour
	// DefaultRecoveryRequestRetention は、終わった家族リカバリーの要求の行の保持期間。【仮定】90 日(ops_event と同じ)。
	// 行に残るのは、本人・承認者・端末の ID と時刻だけ(一時公開鍵と承認者の包みは、終わったときに消してある)。
	DefaultRecoveryRequestRetention = 90 * 24 * time.Hour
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
	// RecoveryRequestRetention は終わった家族リカバリーの要求の保持期間。
	RecoveryRequestRetention time.Duration
}

// PurgeResult は削除した件数。
type PurgeResult struct {
	ItemVersions int64
	Nonces       int64
	OpsEvents    int64
	// RecoveryExpired は時間で失効させた家族リカバリーの要求、RecoveryPurged は消した(終わって保持期間を過ぎた)要求の件数。
	RecoveryExpired int64
	RecoveryPurged  int64
	// RecoveryUndoPurged は、期限(30 日)を過ぎて消した、家族リカバリーの取り消しのための退避の件数。
	RecoveryUndoPurged int64
}

// RunPurge は期限切れのデータを 1 トランザクションで削除する。実行の間隔は呼び出し側(main の定期処理)が決める。
//   - 履歴: 上書きされた時刻(次の版の created_at)が now - HistoryRetention より古い版のうち、(1) 現行値(最大 version)でも
//     直前版でもない版、(2) 鍵の世代が保管庫の今の世代より小さい版(直前版でも消す。ADR-020 R-5)、(3) 現行値が tombstone の
//     アイテムの、tombstone より前の版(ゴミ箱。削除から HistoryRetention)。現行値は消さない(store.PurgeItemVersions)。
//   - ノンス: ts が now - NonceMaxAge より古い request_nonce。
//   - ops_event: ts が now - OpsEventRetention より古いもの。ただし opsEventKeepLatest の組ごとに最新の 1 件は残す。
//   - 家族リカバリーの要求: 時間で失効したもの(待機 48 時間 + 7 日)を失効にして材料を消し(断片が渡っていたら本人の設定も消す)、
//     終わってから RecoveryRequestRetention を過ぎた行を消す。取り消しのための退避(完了ごとに 1 行。その完了の前の資格情報)は、
//     それぞれの完了から 30 日で消す。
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
	if cfg.RecoveryRequestRetention <= 0 {
		cfg.RecoveryRequestRetention = DefaultRecoveryRequestRetention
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
		if res.RecoveryExpired, res.RecoveryPurged, err = q.SweepRecoveryRequests(ctx, now.Add(-cfg.RecoveryRequestRetention).Unix()); err != nil {
			return err
		}
		if res.RecoveryUndoPurged, err = q.PurgeRecoveryUndo(ctx); err != nil {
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
