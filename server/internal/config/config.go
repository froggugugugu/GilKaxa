// Package config は環境変数からサーバー設定を読み込み、検証する。
//
// 方針:
//   - 設定は GILKAXA_ 接頭辞の環境変数だけから読む(ファイルや引数は使わない)。
//   - 必須値の欠落・不正値・未知の GILKAXA_ 変数(綴り間違い)は起動時エラーにする。
//   - ログには LogValue の許可リストだけを出す。秘密値(認証キー等)は Config に持たない。
package config

import (
	"errors"
	"fmt"
	"log/slog"
	"net"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

const prefix = "GILKAXA_"

// 環境変数名。
const (
	EnvPublicHost      = "GILKAXA_PUBLIC_HOST"
	EnvDataDir         = "GILKAXA_DATA_DIR"
	EnvListenAddr      = "GILKAXA_LISTEN_ADDR"
	EnvLogLevel        = "GILKAXA_LOG_LEVEL"
	EnvShutdownTimeout = "GILKAXA_SHUTDOWN_TIMEOUT"
)

// 既定値。
const (
	DefaultDataDir         = "/data"
	DefaultListenAddr      = ":443"
	DefaultLogLevel        = "info"
	DefaultShutdownTimeout = 10 * time.Second
)

// Config はサーバーの設定。
type Config struct {
	// PublicHost は端末から見たサーバーのホスト名(tailnet 名)。証明書の SAN と接続 URL に使う。
	PublicHost string
	// DataDir は SQLite・バックアップ・証明書の置き場。
	DataDir string
	// ListenAddr は HTTP 待受アドレス。
	ListenAddr string
	// LogLevel は slog のレベル。
	LogLevel slog.Level
	// ShutdownTimeout は終了シグナル後に処理中リクエストを待つ上限。
	ShutdownTimeout time.Duration
}

var known = map[string]bool{
	EnvPublicHost: true, EnvDataDir: true, EnvListenAddr: true,
	EnvLogLevel: true, EnvShutdownTimeout: true,
}

// Load は environ("KEY=VALUE" の一覧。os.Environ() の形式)から設定を作る。
// 検出した問題はすべてまとめて返す。エラー文に値は含めない(秘密の混入を避ける)。
func Load(environ []string) (Config, error) {
	env := map[string]string{}
	for _, kv := range environ {
		k, v, ok := strings.Cut(kv, "=")
		if ok {
			env[k] = v
		}
	}

	var errs []error
	var unknown []string
	for k := range env {
		if strings.HasPrefix(k, prefix) && !known[k] {
			unknown = append(unknown, k)
		}
	}
	sort.Strings(unknown)
	for _, k := range unknown {
		errs = append(errs, fmt.Errorf("未知の環境変数 %s(綴りを確認してください)", k))
	}

	get := func(key, def string) string {
		if v := strings.TrimSpace(env[key]); v != "" {
			return v
		}
		return def
	}

	c := Config{
		PublicHost: strings.TrimSpace(env[EnvPublicHost]),
		DataDir:    get(EnvDataDir, DefaultDataDir),
		ListenAddr: get(EnvListenAddr, DefaultListenAddr),
	}

	if c.PublicHost == "" {
		errs = append(errs, fmt.Errorf("%s は必須です(tailnet 上のサーバー名)", EnvPublicHost))
	} else if !validHost(c.PublicHost) {
		errs = append(errs, fmt.Errorf("%s はホスト名のみ指定できます(スキーム・ポート・パスは不可)", EnvPublicHost))
	}

	if !filepath.IsAbs(c.DataDir) {
		errs = append(errs, fmt.Errorf("%s は絶対パスで指定してください", EnvDataDir))
	}

	if _, _, err := net.SplitHostPort(c.ListenAddr); err != nil {
		errs = append(errs, fmt.Errorf("%s は host:port 形式で指定してください(例 :443)", EnvListenAddr))
	}

	if err := c.LogLevel.UnmarshalText([]byte(get(EnvLogLevel, DefaultLogLevel))); err != nil {
		errs = append(errs, fmt.Errorf("%s は debug / info / warn / error のいずれかです", EnvLogLevel))
	}

	c.ShutdownTimeout = DefaultShutdownTimeout
	if s := strings.TrimSpace(env[EnvShutdownTimeout]); s != "" {
		d, err := time.ParseDuration(s)
		if err != nil || d <= 0 {
			errs = append(errs, fmt.Errorf("%s は正の期間で指定してください(例 10s)", EnvShutdownTimeout))
		} else {
			c.ShutdownTimeout = d
		}
	}

	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return c, nil
}

func validHost(h string) bool {
	if strings.ContainsAny(h, "/:@ \t?#") {
		return false
	}
	return true
}

// LogValue は slog 用の許可リスト表現。新しい項目を足すときは秘密でないことを確認してから足す。
func (c Config) LogValue() slog.Value {
	return slog.GroupValue(
		slog.String("public_host", c.PublicHost),
		slog.String("data_dir", c.DataDir),
		slog.String("listen_addr", c.ListenAddr),
		slog.String("log_level", c.LogLevel.String()),
		slog.String("shutdown_timeout", c.ShutdownTimeout.String()),
	)
}
