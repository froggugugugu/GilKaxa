// gilkaxad は GilKaxa の同期サーバー。起動順序は設計書 §11.1。
package main

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"syscall"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/auth"
	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/service"
	"gilkaxa/server/internal/store"
)

// HTTP サーバーの時間の上限。本文の読み込み(遅い送信での接続占有)と応答の書き込みを打ち切る。
// 本文は最大でも数 MB なので、実利用の端末からは余裕のある値。
const (
	readHeaderTimeout = 10 * time.Second
	readTimeout       = 30 * time.Second
	writeTimeout      = 60 * time.Second
	idleTimeout       = 120 * time.Second
)

// purgeInterval は削除ジョブの実行間隔(起動直後にも 1 回実行する)。
const purgeInterval = time.Hour

// 規約バージョン(付録 B.2)。現行版は 2(M2。共有の保管庫と鍵の世代。ADR-020 D-8)。一つ前の 1(M1)も受理する。
// 版 1 の端末には共有の保管庫を見せない(service.ProtoSharing)。
const (
	protoCurrent  = 2
	protoMin      = 1
	serverVersion = "0.1.0"
)

func main() {
	if len(os.Args) > 1 && (os.Args[1] == "restore" || os.Args[1] == "mark-restored") {
		run := runRestore
		if os.Args[1] == "mark-restored" {
			run = runMarkRestored
		}
		if err := run(os.Args[2:], os.Stdout); err != nil {
			fmt.Fprintln(os.Stderr, "gilkaxad:", err)
			os.Exit(1)
		}
		return
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	if err := run(ctx, os.Environ(), os.Stderr, os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "gilkaxad:", err)
		os.Exit(1)
	}
}

// run は設定を読み、ctx が終わるまで待受し、正常に止まれば nil を返す。
// 構造化ログは logw、初回の接続 QR(招待トークンを含む)は stdout にだけ書く。
func run(ctx context.Context, environ []string, logw, stdout io.Writer) error {
	return runWithOptions(ctx, environ, logw, stdout, runOptions{})
}

// runOptions は run の注入点(テスト用)。ゼロ値が本番の挙動。
type runOptions struct {
	// Clock が nil なら実時計(NFR-010)。
	Clock store.Clock
	// OnConnectInfo は初回の接続情報を発行した直後に呼ばれる。QR 画像を復号せずに平文トークンを取り出すために使う。
	OnConnectInfo func(ops.ConnectInfo)
	// TuneSelfCheck はセルフチェックの設定を起動前に書き換える(ディスクの空き・アドレスの取得の差し替えなど)。
	TuneSelfCheck func(*ops.SelfCheckConfig)
	// SelfCheckConfirm は、初めての異常を確かめ直すまでの待ち時間(0 なら selfCheckConfirmInterval)。
	SelfCheckConfirm time.Duration
}

// runWithOptions は run の本体。
func runWithOptions(ctx context.Context, environ []string, logw, stdout io.Writer, opts runOptions) error {
	clock := opts.Clock
	if clock == nil {
		clock = store.SystemClock
	}
	// 1. 設定の読み込み
	// testHookEnvKeys は通常のビルドでは空(テスト用の変数は「未知の環境変数」として起動を拒む)
	cfg, err := config.LoadAllowing(environ, testHookEnvKeys...)
	if err != nil {
		return fmt.Errorf("設定エラー:\n%w", err)
	}
	log := ops.NewLogger(logw, cfg.LogLevel)
	// テスト用ビルド(ビルドタグ gkxtest)だけ、時計を進める口が付く。通常のビルドでは何も変えない(testhooks.go)。
	clock, testModules := testHooks(clock, log, environ)
	log.Info("設定を読み込みました", "config", cfg)

	// 2. SQLite を開きマイグレーション適用(T11)、meta(server_id)の用意
	st, err := store.Open(ctx, filepath.Join(cfg.DataDir, "gilkaxa.db"), store.Options{Clock: clock})
	if err != nil {
		return fmt.Errorf("DB を開けません: %w", err)
	}
	defer st.Close()
	serverID, err := ops.EnsureServerID(ctx, st, protoCurrent)
	if err != nil {
		return err
	}

	// 3. TLS 証明書の読み込み / 初回生成
	cert, created, err := ops.LoadOrCreateCert(cfg.DataDir, cfg.PublicHost, clock.Now())
	if err != nil {
		return err
	}
	fp, err := ops.CertFingerprint(cert)
	if err != nil {
		return err
	}
	log.Info("TLS 証明書を用意しました", "created", created, "spki_sha256_base64", fp)

	// 4. 管理者が居なくて未使用の admin 招待も無い時だけ、初回の接続 QR を標準出力に表示
	token, issued, err := ops.IssueBootstrapInvite(ctx, st, clock.Now(), rand.Reader)
	if err != nil {
		return err
	}
	if issued {
		info := ops.ConnectInfo{
			URL: ops.ServerURL(cfg.PublicHost), Fingerprint: fp,
			ServerID: serverID, InviteToken: token, InviteRole: "admin",
		}
		if opts.OnConnectInfo != nil {
			opts.OnConnectInfo(info)
		}
		expiresAt := clock.Now().Add(ops.BootstrapInviteTTL).UTC()
		if err := printConnectQR(stdout, info, expiresAt); err != nil {
			return err
		}
		log.Info("初代管理者の招待を発行し、接続 QR を標準出力に表示しました(再表示はできません。期限を過ぎたら gilkaxad を再起動すると発行し直します)",
			"server_id", serverID, "expires_at", expiresAt.Format(time.RFC3339))
	}

	// 5. 署名認証(全モジュールで 1 つを共用)→ バージョン交換 → ルーター(T12〜T18)
	a := auth.New(auth.Config{Store: st, Clock: clock, Logger: log})
	od := api.OnboardingDeps{
		Members: service.NewMemberService(st, clock),
		Invites: service.NewInviteService(st, clock, rand.Reader),
		Auth:    a, Clock: clock,
	}
	// 偽ソルト・偽 recovery_wrap の鍵(初回起動で作り DATA_DIR/server_secret に 0600 で置く)
	secret, err := ops.LoadOrCreateServerSecret(cfg.DataDir)
	if err != nil {
		return err
	}
	ed := api.EnrollDeps{Enroll: service.NewEnrollService(st, clock), Auth: a, Secret: secret, Clock: clock}
	ds := service.NewDeviceService(st)
	// セルフチェック(T134)。バックアップの公開鍵を meta に入れてから組み立てる(最初の 1 回は、下で待受のソケットを開いた直後に行う)。
	if err := syncAgeRecipient(ctx, st, cfg); err != nil {
		return fmt.Errorf("バックアップ設定エラー(%s): %w", config.EnvAgeRecipient, err)
	}
	sc, err := newSelfChecker(st, clock, log, cfg, cert, secret, opts.TuneSelfCheck)
	if err != nil {
		return err
	}
	handler := api.NewRouter(api.Deps{
		Proto: protoCurrent, MinProto: protoMin,
		ServerID: serverID, ServerVersion: serverVersion, Logger: log,
		Restore:   service.NewRestoreService(st),
		SelfCheck: func() *api.SelfCheckStatus { return selfCheckStatus(sc) },
	}, append(testModules,
		api.InvitesModule(od),
		api.AdminMembersModule(od),
		api.SyncModule(service.NewSyncService(st), a, log),
		api.ItemsModule(service.NewItemService(st), a, log),
		api.AuthEnrollModule(ed),
		api.MeModule(ed),
		api.AdminDevicesModule(ds, a),
		api.AdminStatusModule(ds, a),
		api.RestoreDeclarationModule(service.NewRestoreDeclarationService(st), a),
		api.VaultsModule(service.NewVaultService(st, clock), a, log),
		api.RosterModule(service.NewRosterService(st), a),
		api.FamilyRecoveryModule(api.FamilyRecoveryDeps{Svc: service.NewFamilyRecoveryService(st, clock), Auth: a, Secret: secret,
			Clock: clock, Notify: familyRecoveryNotifier(ctx, cfg, clock, log)}),
	)...)

	// 6. 定期ジョブ: 削除ジョブ(起動直後に 1 回、以後 1 時間ごと)・日次バックアップ・セルフチェック。
	// st.Close より先に止めるため、return するときは必ず「bgCtx を終わらせてから待つ」(ctx が生きたままエラーで
	// return しても、ジョブが止まらずに待ち合わせで固まらないようにする)。
	bgCtx, cancelBG := context.WithCancel(ctx)
	var bg sync.WaitGroup
	defer func() { cancelBG(); bg.Wait() }()

	bg.Add(1)
	go func() {
		defer bg.Done()
		purgeLoop(bgCtx, st, clock, log, purgeInterval, ops.PurgeConfig{OpsEventRetention: cfg.OpsEventRetention})
	}()

	// 前回の異常終了で残った平文の一時スナップショットを消す。
	if n := ops.CleanupStaleTemp(cfg.BackupDir); n > 0 {
		log.Warn("前回の異常終了で残ったバックアップの一時ディレクトリを削除しました", "count", n)
	}
	// 日次バックアップ(age_recipient が未設定ならログを 1 回出して何もしない。公開鍵は上で meta に入れてある)
	bg.Add(1)
	go func() {
		defer bg.Done()
		backupLoop(bgCtx, st, clock, log, backupConfig(cfg), backupInterval, backupRetryInterval)
	}()

	rawLn, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("待受に失敗: %w", err)
	}
	// 起動時のセルフチェック。ソケットを開いた後・要求を受け始める前に済ませる(起動中の接続は拒否されずに待たされ、
	// status の self_check が null のまま返ることも無い)。以後は定期に行う。
	sc.Run(ctx)
	confirm := opts.SelfCheckConfirm
	if confirm <= 0 {
		confirm = selfCheckConfirmInterval
	}
	bg.Add(1)
	go func() {
		defer bg.Done()
		selfCheckLoop(bgCtx, sc, cfg.SelfCheckInterval, confirm)
	}()
	ln := tls.NewListener(rawLn, ops.ServerTLSConfig(cert))
	srv := newHTTPServer(handler)
	serveErr := make(chan error, 1)
	go func() { serveErr <- srv.Serve(ln) }()
	log.Info("待受を開始しました", "addr", ln.Addr().String(), "tls", "1.3+")

	select {
	case err := <-serveErr:
		return fmt.Errorf("サーバーが停止: %w", err)
	case <-ctx.Done():
	}

	log.Info("終了シグナルを受けました。停止します")
	shutCtx, cancel := context.WithTimeout(context.Background(), cfg.ShutdownTimeout)
	defer cancel()
	if err := srv.Shutdown(shutCtx); err != nil {
		return fmt.Errorf("停止に失敗: %w", err)
	}
	if err := <-serveErr; !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	log.Info("停止しました")
	return nil
}

// printConnectQR は接続情報(URL・指紋・サーバー ID)と QR を w に書く。
// QR は招待トークンを含むので、構造化ログには出さず標準出力にだけ書く。
func printConnectQR(w io.Writer, info ops.ConnectInfo, expiresAt time.Time) error {
	fmt.Fprintf(w, "\n=== GilKaxa 初回接続 QR(初代管理者の招待。再表示できません)===\n")
	fmt.Fprintf(w, "サーバー URL : %s\n", info.URL)
	fmt.Fprintf(w, "SPKI 指紋    : %s\n", info.Fingerprint)
	fmt.Fprintf(w, "サーバー ID  : %s\n", info.ServerID)
	fmt.Fprintf(w, "有効期限     : %s(UTC。過ぎたら gilkaxad を再起動すると発行し直す)\n\n", expiresAt.Format(time.RFC3339))
	if err := ops.RenderQR(w, info.Payload()); err != nil {
		return err
	}
	fmt.Fprintf(w, "\nアプリでこの QR を読み取ってください。\n=====================================================\n\n")
	return nil
}

// purgeLoop は削除ジョブを起動直後に 1 回、その後 interval ごとに実行し、ctx の終了で戻る。
func purgeLoop(ctx context.Context, st *store.Store, clock store.Clock, log *slog.Logger, interval time.Duration, pc ops.PurgeConfig) {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		res, err := ops.RunPurge(ctx, st, clock, pc)
		switch {
		case ctx.Err() != nil:
			return
		case err != nil:
			log.Error("削除ジョブに失敗", "err", err)
		default:
			log.Info("削除ジョブを実行しました", "item_versions", res.ItemVersions, "nonces", res.Nonces, "ops_events", res.OpsEvents)
		}
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// newHTTPServer は時間の上限を付けた http.Server を作る。
func newHTTPServer(h http.Handler) *http.Server {
	return &http.Server{
		Handler:           h,
		ReadHeaderTimeout: readHeaderTimeout,
		ReadTimeout:       readTimeout,
		WriteTimeout:      writeTimeout,
		IdleTimeout:       idleTimeout,
	}
}
