package main

import (
	"context"
	"crypto/tls"
	"errors"
	"log/slog"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// selfCheckConfirmInterval は、初めて異常になった項目を確かめ直すまでの待ち時間。
// 起動直後の一時的な異常(Tailscale のサイドカーがまだ上がっていない等)を、次の定期実行まで待たずに見分ける。
const selfCheckConfirmInterval = time.Minute

// newSelfChecker は設定と証明書からセルフチェックを組み立てる。メールの通知先は GILKAXA_SMTP_ADDR があるときだけ付ける。
func newSelfChecker(st *store.Store, clock store.Clock, log *slog.Logger, cfg config.Config, cert tls.Certificate, secret []byte,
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
		FamilyShares: familySharesProbe(st, secret),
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

// familySharesProbe は、保存してある家族リカバリーのサーバーの断片を今の server_secret で開いてみる関数を返す
// (セルフチェックの 5 つ目の項目)。開いた断片は捨てる(返すのは件数だけ)。
func familySharesProbe(st *store.Store, secret []byte) func(context.Context) (int, int, error) {
	return func(ctx context.Context) (total, unreadable int, err error) {
		shares, err := st.R.ListAllRecoveryShares(ctx)
		if err != nil {
			return 0, 0, err
		}
		for _, sh := range shares {
			if _, err := auth.OpenFamilyShareAtRest(secret, sh.MemberID, sh.Version, sh.ShareSrvEnc); err != nil {
				unreadable++
			}
		}
		return len(shares), unreadable, nil
	}
}

// mailNotifier は設定からメールの通知先を作る(GILKAXA_SMTP_ADDR が無ければ nil)。
func mailNotifier(cfg config.Config) *ops.MailNotifier {
	return ops.NewMailNotifier(ops.MailConfig{
		Addr: cfg.SMTPAddr, From: cfg.SMTPFrom, To: cfg.SMTPTo,
		Username: cfg.SMTPUsername, Password: cfg.SMTPPassword, AllowPlaintext: cfg.SMTPAllowPlaintext, ServerName: cfg.PublicHost,
	})
}

// familyRecoveryMailRetries は、家族リカバリーの通知メールの送信をやり直す間隔(最初の失敗の後。全部で 4 回まで試す)。
var familyRecoveryMailRetries = []time.Duration{10 * time.Second, time.Minute, 5 * time.Minute}

// familyRecoveryNotifier は、家族リカバリーの要求の開始・完了・取り消しのときに呼ぶ関数を返す(メールの設定が無ければ nil)。
// 送信は要求の応答を待たせない(別のゴルーチン)。失敗したら familyRecoveryMailRetries の間隔でやり直し、
// それでも送れなければログに残す。メールには誰の要求かを書かない。
func familyRecoveryNotifier(ctx context.Context, cfg config.Config, clock store.Clock, log *slog.Logger) func(string) {
	m := mailNotifier(cfg)
	if m == nil {
		return nil
	}
	return func(event string) {
		at := clock.Now()
		send := m.NotifyFamilyRecovery
		switch event {
		case api.FamilyRecoveryCompleted:
			send = m.NotifyFamilyRecoveryCompleted
		case api.FamilyRecoveryUndone:
			send = m.NotifyFamilyRecoveryUndone
		}
		go notifyWithRetry(ctx, familyRecoveryMailRetries, log, func(c context.Context) error { return send(c, at) })
	}
}

// notifyWithRetry は send を試し、失敗したら waits の間隔でやり直す。ctx が終われば(サーバーの停止)やめる。
func notifyWithRetry(ctx context.Context, waits []time.Duration, log *slog.Logger, send func(context.Context) error) {
	for i := 0; ; i++ {
		sendCtx, cancel := context.WithTimeout(ctx, time.Minute)
		err := send(sendCtx)
		cancel()
		if err == nil {
			return
		}
		if i >= len(waits) {
			log.Error("家族リカバリーの通知メールを送れません", "err", err)
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(waits[i]):
		}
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
