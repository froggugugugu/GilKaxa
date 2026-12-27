package main

import (
	"context"
	"log/slog"
	"time"

	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// backupInterval はバックアップの間隔(日次)。
const backupInterval = 24 * time.Hour

// backupRetryInterval はバックアップが失敗したあとの再試行までの待ち時間。日次のまま待つと 1 回の失敗で丸 1 日バックアップが無い。
const backupRetryInterval = time.Hour

// backupConfig は設定から ops.BackupConfig を作る。
func backupConfig(cfg config.Config) ops.BackupConfig {
	return ops.BackupConfig{
		DataDir: cfg.DataDir, Dir: cfg.BackupDir, CopyDir: cfg.BackupCopyDir, CopyCmd: cfg.BackupCopyCmd,
		Retention: ops.RetentionConfig{Daily: cfg.BackupDaily, Weekly: cfg.BackupWeekly},
	}
}

// syncAgeRecipient は GILKAXA_AGE_RECIPIENT があれば形式を確かめて meta.age_recipient に保存する。
// 無い場合は meta の値をそのまま使う。
func syncAgeRecipient(ctx context.Context, st *store.Store, cfg config.Config) error {
	if cfg.AgeRecipient == "" {
		return nil
	}
	if _, err := ops.ParseRecipient(cfg.AgeRecipient); err != nil {
		return err
	}
	r := cfg.AgeRecipient
	return st.Update(ctx, func(q *store.Queries) error { return q.SetAgeRecipient(ctx, &r) })
}

// backupDelay は次のバックアップまでの待ち時間。最新のバックアップから interval 経っていなければ残りを、
// 無い / 経っていれば 0(再起動のたびに増やさない)。
func backupDelay(dir string, now time.Time, interval time.Duration) time.Duration {
	last, ok := ops.LatestBackup(dir)
	if !ok {
		return 0
	}
	if d := last.Add(interval).Sub(now); d > 0 {
		return d
	}
	return 0
}

// backupLoop は age_recipient が設定されていれば日次でバックアップし、ctx の終了で戻る。
// 未設定ならその旨を 1 回だけログに出して戻る(再起動して設定した時に有効になる)。
// 起動時に公開鍵を確認するので、後から設定した場合は再起動が必要。実行のたびに meta を読み直す。
// 成功したら interval 後、失敗したら retry 後に再実行する。
func backupLoop(ctx context.Context, st *store.Store, clock store.Clock, log *slog.Logger, cfg ops.BackupConfig, interval, retry time.Duration) {
	m, err := st.R.GetMeta(ctx)
	if err != nil || m.AgeRecipient == nil || *m.AgeRecipient == "" {
		if ctx.Err() == nil {
			log.Warn("age_recipient が未設定のため、バックアップは行いません(GILKAXA_AGE_RECIPIENT を設定して再起動してください)")
		}
		return
	}
	log.Info("バックアップを有効にしました", "dir", cfg.Dir, "interval", interval.String())
	t := time.NewTimer(backupDelay(cfg.Dir, clock.Now(), interval))
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		ok := runBackupOnce(ctx, st, clock, log, cfg)
		if ctx.Err() != nil {
			return
		}
		if ok {
			t.Reset(interval)
		} else {
			t.Reset(retry)
		}
	}
}

// runBackupOnce は 1 回バックアップし、成功したかを返す(ctx の終了は成功扱い。呼び出し側が ctx を見て止まる)。
func runBackupOnce(ctx context.Context, st *store.Store, clock store.Clock, log *slog.Logger, cfg ops.BackupConfig) bool {
	m, err := st.R.GetMeta(ctx)
	if err != nil || m.AgeRecipient == nil || *m.AgeRecipient == "" {
		log.Error("age_recipient を読めないためバックアップを見送りました")
		return false
	}
	res, err := ops.RunBackup(ctx, st, clock, cfg, *m.AgeRecipient)
	switch {
	case ctx.Err() != nil:
		return true
	case err != nil:
		log.Error("バックアップに失敗", "err", err, "saved", res.Path != "")
		return false
	default:
		log.Info("バックアップを作成しました", "file", res.Path, "removed", len(res.Removed))
		return true
	}
}
