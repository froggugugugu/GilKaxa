// gilkaxad は GilKaxa の同期サーバー。起動順序は設計書 §11.1。
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"gilkaxa/server/internal/api"
	"gilkaxa/server/internal/config"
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
	if err := run(ctx, os.Environ(), os.Stderr); err != nil {
		fmt.Fprintln(os.Stderr, "gilkaxad:", err)
		os.Exit(1)
	}
}

// run は設定を読み、ctx が終わるまで待受し、正常に止まれば nil を返す。
func run(ctx context.Context, environ []string, logw io.Writer) error {
	// 1. 設定の読み込み
	cfg, err := config.Load(environ)
	if err != nil {
		return fmt.Errorf("設定エラー:\n%w", err)
	}
	log := slog.New(slog.NewJSONHandler(logw, &slog.HandlerOptions{Level: cfg.LogLevel}))
	log.Info("設定を読み込みました", "config", cfg)

	// 2. SQLite を開きマイグレーション適用(T11)
	// 3. TLS 証明書の読み込み / 初回生成(後続タスク)
	// 4. 初回のみ接続情報 QR を表示(後続タスク)
	// 5. 署名認証 → バージョン交換 → ルーター(T12 / T13)
	// server_id は meta.server_id(T11 のストア接続後に差し替える)。
	handler := api.NewRouter(api.Deps{
		Proto: protoCurrent, MinProto: protoMin,
		ServerID: "unset", ServerVersion: serverVersion, Logger: log,
	})
	// 6. 定期ジョブ(後続タスク)

	ln, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("待受に失敗: %w", err)
	}
	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	serveErr := make(chan error, 1)
	go func() { serveErr <- srv.Serve(ln) }()
	log.Info("待受を開始しました", "addr", ln.Addr().String())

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
