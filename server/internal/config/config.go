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
	"strconv"
	"strings"
	"time"

	"filippo.io/age"
)

const prefix = "GILKAXA_"

// 環境変数名。
const (
	EnvPublicHost      = "GILKAXA_PUBLIC_HOST"
	EnvDataDir         = "GILKAXA_DATA_DIR"
	EnvListenAddr      = "GILKAXA_LISTEN_ADDR"
	EnvLogLevel        = "GILKAXA_LOG_LEVEL"
	EnvShutdownTimeout = "GILKAXA_SHUTDOWN_TIMEOUT"

	// バックアップ(T19)。
	EnvAgeRecipient  = "GILKAXA_AGE_RECIPIENT"   // age 公開鍵(age1...)。設定すると meta.age_recipient に保存する
	EnvBackupDir     = "GILKAXA_BACKUP_DIR"      // 暗号化バックアップの保存先
	EnvBackupCopyDir = "GILKAXA_BACKUP_COPY_DIR" // コピー先のローカルパス(任意)
	EnvBackupCopyCmd = "GILKAXA_BACKUP_COPY_CMD" // コピー用の外部コマンド(任意。空白区切り・シェル非経由)
	EnvBackupDaily   = "GILKAXA_BACKUP_DAILY"    // 日次の保持世代数
	EnvBackupWeekly  = "GILKAXA_BACKUP_WEEKLY"   // #nosec G101 -- 環境変数の名前であり資格情報の値ではない(週次の保持世代数)

	// ログ保持(T136 / FR-029)。
	EnvOpsEventRetentionDays = "GILKAXA_OPS_EVENT_RETENTION_DAYS" // ops_event(運用の記録)を残す日数
)

// 既定値。
const (
	DefaultDataDir         = "/data"
	DefaultListenAddr      = ":443"
	DefaultLogLevel        = "info"
	DefaultShutdownTimeout = 10 * time.Second
	DefaultBackupDaily     = 7
	DefaultBackupWeekly    = 4
	// DefaultOpsEventRetentionDays は ops_event の保持日数。【仮定】90 日(PRD の FR-029 に値の指定なし)。
	DefaultOpsEventRetentionDays = 90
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

	// AgeRecipient は環境変数で渡されたバックアップ暗号化の公開鍵(空なら未指定。meta 側の値を使う)。
	AgeRecipient string
	// BackupDir は暗号化バックアップの保存先(既定 <DataDir>/backups)。
	BackupDir string
	// BackupCopyDir は保存後に複製するローカルパス(空なら複製しない)。
	BackupCopyDir string
	// BackupCopyCmd は保存後に実行する外部コマンドの引数配列(空なら実行しない)。{file} {name} を置換する。
	BackupCopyCmd []string
	// BackupDaily / BackupWeekly は日次・週次の保持世代数。
	BackupDaily, BackupWeekly int

	// OpsEventRetention は ops_event(運用の記録)の保持期間。過ぎたものは削除ジョブが消す(FR-029)。
	OpsEventRetention time.Duration
}

var known = map[string]bool{
	EnvPublicHost: true, EnvDataDir: true, EnvListenAddr: true,
	EnvLogLevel: true, EnvShutdownTimeout: true,
	EnvAgeRecipient: true, EnvBackupDir: true, EnvBackupCopyDir: true, EnvBackupCopyCmd: true,
	EnvBackupDaily: true, EnvBackupWeekly: true,
	EnvOpsEventRetentionDays: true,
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

	c.AgeRecipient = strings.TrimSpace(env[EnvAgeRecipient])
	if c.AgeRecipient != "" {
		// 打ち間違いを起動時に止める(値はエラー文に含めない)。config は ops に依存しないので age を直接使う。
		if _, err := age.ParseX25519Recipient(c.AgeRecipient); err != nil {
			errs = append(errs, fmt.Errorf("%s は age の公開鍵(age1...)で指定してください", EnvAgeRecipient))
		}
	}
	c.BackupDir = get(EnvBackupDir, filepath.Join(c.DataDir, "backups"))
	c.BackupCopyDir = strings.TrimSpace(env[EnvBackupCopyDir])
	c.BackupCopyCmd = strings.Fields(env[EnvBackupCopyCmd])
	for _, p := range []struct{ key, val string }{{EnvBackupDir, c.BackupDir}, {EnvBackupCopyDir, c.BackupCopyDir}} {
		if p.val != "" && !filepath.IsAbs(p.val) {
			errs = append(errs, fmt.Errorf("%s は絶対パスで指定してください", p.key))
		}
	}
	c.BackupDaily = DefaultBackupDaily
	c.BackupWeekly = DefaultBackupWeekly
	retentionDays := DefaultOpsEventRetentionDays
	for _, p := range []struct {
		key string
		dst *int
		min int
	}{{EnvBackupDaily, &c.BackupDaily, 1}, {EnvBackupWeekly, &c.BackupWeekly, 0}, {EnvOpsEventRetentionDays, &retentionDays, 1}} {
		if s := strings.TrimSpace(env[p.key]); s != "" {
			n, err := strconv.Atoi(s)
			if err != nil || n < p.min || n > 3650 {
				errs = append(errs, fmt.Errorf("%s は %d 以上 3650 以下の整数で指定してください", p.key, p.min))
			} else {
				*p.dst = n
			}
		}
	}

	c.OpsEventRetention = time.Duration(retentionDays) * 24 * time.Hour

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
		slog.String("backup_dir", c.BackupDir),
		slog.Int("backup_daily", c.BackupDaily),
		slog.Int("backup_weekly", c.BackupWeekly),
		slog.Bool("backup_copy_dir", c.BackupCopyDir != ""),
		slog.Bool("backup_copy_cmd", len(c.BackupCopyCmd) > 0), // コマンド本体は認証情報を含み得るので出さない
		slog.Int("ops_event_retention_days", int(c.OpsEventRetention/(24*time.Hour))),
	)
}
