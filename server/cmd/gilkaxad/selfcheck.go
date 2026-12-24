package main

import (
	"context"
	"crypto/tls"
	"errors"
	"log/slog"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// selfCheckConfirmInterval は、初めて異常になった項目を確かめ直すまでの待ち時間。
// 起動直後の一時的な異常(Tailscale のサイドカーがまだ上がっていない等)を、次の定期実行まで待たずに見分ける。
const selfCheckConfirmInterval = time.Minute

// newSelfChecker は設定と証明書からセルフチェックを組み立てる。メールの通知先は GILKAXA_SMTP_ADDR があるときだけ付ける。
func newSelfChecker(st *store.Store, clock store.Clock, log *slog.Logger, cfg config.Config, cert tls.Certificate,
	tune func(*ops.SelfCheckConfig)) (*ops.SelfChecker, error) {
	if len(cert.Certificate) == 0 {
		return nil, errors.New("証明書が空です")
	}
	notAfter, err := ops.CertNotAfter(cert.Certificate[0])
	if err != nil {
		return nil, err
	}
	sc := ops.SelfCheckConfig{
		DataDir: cfg.DataDir, BackupDir: cfg.BackupDir,
		DiskMinFree:  uint64(cfg.SelfCheckDiskMinMB) << 20, // #nosec G115 -- config.Load が 1 以上 2^20 以下と確かめている
		CertNotAfter: notAfter, StartedAt: clock.Now(),
	}
	if tune != nil {
		tune(&sc)
	}
	// nil の *MailNotifier をインターフェースに入れると「通知先あり」に見えるので、設定があるときだけ代入する。
	var notifier ops.SelfCheckNotifier
	if m := mailNotifier(cfg); m != nil {
		notifier = m
	}
	return ops.NewSelfChecker(st, clock, log, sc, notifier), nil
}

// mailNotifier は設定からメールの通知先を作る(GILKAXA_SMTP_ADDR が無ければ nil)。
func mailNotifier(cfg config.Config) *ops.MailNotifier {
	return ops.NewMailNotifier(ops.MailConfig{
		Addr: cfg.SMTPAddr, From: cfg.SMTPFrom, To: cfg.SMTPTo,
		Username: cfg.SMTPUsername, Password: cfg.SMTPPassword, AllowPlaintext: cfg.SMTPAllowPlaintext, ServerName: cfg.PublicHost,
	})
}

// familyRecoveryNotifier は、家族リカバリーの要求が始まったときに呼ぶ関数を返す(メールの設定が無ければ nil)。
// 送信は要求の応答を待たせない(別のゴルーチン。失敗はログだけ)。メールには誰の要求かを書かない。
func familyRecoveryNotifier(ctx context.Context, cfg config.Config, clock store.Clock, log *slog.Logger) func() {
	m := mailNotifier(cfg)
	if m == nil {
		return nil
	}
	return func() {
		at := clock.Now()
		go func() {
			sendCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Minute)
			defer cancel()
			if err := m.NotifyFamilyRecovery(sendCtx, at); err != nil {
				log.Error("家族リカバリーの通知メールを送れません", "err", err)
			}
		}()
	}
}

// selfCheckLoop は interval ごとにセルフチェックを行い、ctx の終了で戻る(起動時の 1 回は呼び出し側が済ませている)。
// 初めての異常が出たあとは confirm 後に確かめ直す(2 回続いたら通知する。ops.SelfChecker.Run)。
func selfCheckLoop(ctx context.Context, sc *ops.SelfChecker, interval, confirm time.Duration) {
	for {
		wait := interval
		if sc.Unconfirmed() && confirm < interval {
			wait = confirm
		}
		t := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			t.Stop()
			return
		case <-t.C:
		}
		sc.Run(ctx)
	}
}

// selfCheckStatus は ops の結果を api の型に写す(api は ops を import しない)。まだ結果が無ければ nil。
func selfCheckStatus(sc *ops.SelfChecker) *api.SelfCheckStatus {
	rep, ok := sc.Latest()
	if !ok {
		return nil
	}
	out := &api.SelfCheckStatus{CheckedAt: rep.CheckedAt, Items: make([]api.SelfCheckItem, 0, len(rep.Items))}
	for _, it := range rep.Items {
		out.Items = append(out.Items, api.SelfCheckItem{ID: it.ID, OK: it.OK, Code: it.Code, Message: it.Message, Fix: it.Fix})
	}
	return out
}
