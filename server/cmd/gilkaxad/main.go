// gilkaxad は GilKaxa の同期サーバー。起動順序は設計書 §11.1。
package main

import (
	"context"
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
	"syscall"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// 規約バージョン(付録 B.2)。M1 の現行版は 1(一つ前が無いので min も 1)。
const (
	protoCurrent  = 1
	protoMin      = 1
	serverVersion = "0.1.0"
)

func main() {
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
	// 1. 設定の読み込み
	cfg, err := config.Load(environ)
	if err != nil {
		return fmt.Errorf("設定エラー:\n%w", err)
	}
	log := slog.New(slog.NewJSONHandler(logw, &slog.HandlerOptions{Level: cfg.LogLevel}))
	log.Info("設定を読み込みました", "config", cfg)

	// 2. SQLite を開きマイグレーション適用(T11)、meta(server_id)の用意
	st, err := store.Open(ctx, filepath.Join(cfg.DataDir, "gilkaxa.db"), store.Options{})
	if err != nil {
		return fmt.Errorf("DB を開けません: %w", err)
	}
	defer st.Close()
	serverID, err := ops.EnsureServerID(ctx, st, protoCurrent)
	if err != nil {
		return err
	}

	// 3. TLS 証明書の読み込み / 初回生成
	cert, created, err := ops.LoadOrCreateCert(cfg.DataDir, cfg.PublicHost, time.Now())
	if err != nil {
		return err
	}
	fp, err := ops.CertFingerprint(cert)
	if err != nil {
		return err
	}
	log.Info("TLS 証明書を用意しました", "created", created, "spki_sha256_base64", fp)

	// 4. 管理者が居なくて未使用の admin 招待も無い時だけ、初回の接続 QR を標準出力に表示
	token, issued, err := ops.IssueBootstrapInvite(ctx, st, time.Now(), ops.NewRand())
	if err != nil {
		return err
	}
	if issued {
		info := ops.ConnectInfo{
			URL: ops.ServerURL(cfg.PublicHost), Fingerprint: fp,
			ServerID: serverID, InviteToken: token, InviteRole: "admin",
		}
		if connectInfoHook != nil {
			connectInfoHook(info)
		}
		if err := printConnectQR(stdout, info); err != nil {
			return err
		}
		log.Info("初代管理者の招待を発行し、接続 QR を標準出力に表示しました(再表示はできません)", "server_id", serverID)
	}

	// 5. 署名認証 → バージョン交換 → ルーター(T12 / T13)
	handler := api.NewRouter(api.Deps{
		Proto: protoCurrent, MinProto: protoMin,
		ServerID: serverID, ServerVersion: serverVersion, Logger: log,
	})
	// 6. 定期ジョブ(後続タスク)

	rawLn, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("待受に失敗: %w", err)
	}
	ln := tls.NewListener(rawLn, ops.ServerTLSConfig(cert))
	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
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

// connectInfoHook はテスト専用の観測点(本番では nil)。QR 画像を復号せずに平文トークンを取り出すために使う。
var connectInfoHook func(ops.ConnectInfo)

// printConnectQR は接続情報(URL・指紋・サーバー ID)と QR を w に書く。
// QR は招待トークンを含むので、構造化ログには出さず標準出力にだけ書く。
func printConnectQR(w io.Writer, info ops.ConnectInfo) error {
	fmt.Fprintf(w, "\n=== GilKaxa 初回接続 QR(初代管理者の招待。再表示できません)===\n")
	fmt.Fprintf(w, "サーバー URL : %s\n", info.URL)
	fmt.Fprintf(w, "SPKI 指紋    : %s\n", info.Fingerprint)
	fmt.Fprintf(w, "サーバー ID  : %s\n\n", info.ServerID)
	if err := ops.RenderQR(w, info.Payload()); err != nil {
		return err
	}
	fmt.Fprintf(w, "\nアプリでこの QR を読み取ってください。\n=====================================================\n\n")
	return nil
}
