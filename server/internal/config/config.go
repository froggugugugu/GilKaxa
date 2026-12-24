// Package config は環境変数からサーバー設定を読み込み、検証する。
//
// 方針:
//   - 設定は GILKAXA_ 接頭辞の環境変数だけから読む(ファイルや引数は使わない)。
//   - 必須値の欠落・不正値・未知の GILKAXA_ 変数(綴り間違い)は起動時エラーにする。
//   - ログには LogValue の許可リストだけを出す。秘密値は Config に持たない。例外は SMTP のパスワードだけで、
//     Secret 型(String / LogValue / JSON が値を伏せる)で持ち、送信のときにだけ Reveal で取り出す。
package config

import (
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/mail"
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

	// セルフチェックと異常通知(T134 / FR-028)。
	EnvSelfCheckInterval  = "GILKAXA_SELFCHECK_INTERVAL"    // セルフチェックの間隔(例 1h)
	EnvSelfCheckDiskMinMB = "GILKAXA_SELFCHECK_DISK_MIN_MB" // ディスクの空きの下限(MB)
	EnvSMTPAddr           = "GILKAXA_SMTP_ADDR"             // 通知メールの SMTP サーバー(host:port)。空ならメールを送らない
	EnvSMTPFrom           = "GILKAXA_SMTP_FROM"             // 差出人のアドレス
	EnvSMTPTo             = "GILKAXA_SMTP_TO"               // 宛先のアドレス(カンマ区切りで複数可)
	EnvSMTPUsername       = "GILKAXA_SMTP_USERNAME"         // SMTP の認証のユーザー名(任意)
	EnvSMTPPassword       = "GILKAXA_SMTP_PASSWORD"         // #nosec G101 -- 環境変数の名前であり資格情報の値ではない
	EnvSMTPAllowPlaintext = "GILKAXA_SMTP_ALLOW_PLAINTEXT"  // true のときだけ、TLS に対応しない中継へ平文で送る(既定は TLS 必須)
)

// 既定値。
const (
	DefaultDataDir         = "/data"
	DefaultListenAddr      = ":443"
	DefaultLogLevel        = "info"
	DefaultShutdownTimeout = 10 * time.Second
	DefaultBackupDaily     = 7
	DefaultBackupWeekly    = 4
	// DefaultOpsEventRetentionDays は ops_event の保持日数。90 日(2026-12-25 人間の決定。PRD の FR-029 に値の指定なし)。
	DefaultOpsEventRetentionDays = 90
	// DefaultSelfCheckInterval はセルフチェックの間隔。1 時間(2026-12-25 人間の決定。PRD は「定期的に」とだけ定める)。
	DefaultSelfCheckInterval = time.Hour
	// MinSelfCheckInterval は間隔の下限(短すぎる指定で ops_event とログを増やさない)。
	MinSelfCheckInterval = time.Minute
	// DefaultSelfCheckDiskMinMB はディスクの空きの下限(MB)。1024 MB(2026-12-25 人間の決定)。
	DefaultSelfCheckDiskMinMB = 1024
)

// Secret は秘密の文字列。ログ・エラー文・JSON に誤って出しても値が出ないように、文字列化はすべて伏せ字にする。
// 値を使うときだけ Reveal を呼ぶ。
type Secret string

const redacted = "[REDACTED]"

// Reveal は秘密の値そのものを返す。
func (s Secret) Reveal() string { return string(s) }

// String は fmt の %s / %v / %+v で値を出さない。
func (s Secret) String() string { return redacted }

// GoString は fmt の %#v で値を出さない。
func (s Secret) GoString() string { return redacted }

// LogValue は slog で値を出さない。
func (s Secret) LogValue() slog.Value { return slog.StringValue(redacted) }

// MarshalText は JSON などの符号化で値を出さない。
func (s Secret) MarshalText() ([]byte, error) { return []byte(redacted), nil }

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

	// SelfCheckInterval はセルフチェックの間隔(起動時にも 1 回行う)。
	SelfCheckInterval time.Duration
	// SelfCheckDiskMinMB はディスクの空きの下限(MB)。下回ると警告する。
	SelfCheckDiskMinMB int
	// SMTPAddr は異常の通知メールを送る SMTP サーバー(host:port)。空ならメールを送らない(以下の SMTP* も空)。
	SMTPAddr string
	// SMTPFrom は差出人、SMTPTo は宛先。どちらもアドレスだけ(表示名は取り除く)。
	SMTPFrom string
	SMTPTo   []string
	// SMTPUsername / SMTPPassword は SMTP の認証(両方空なら認証しない)。
	SMTPUsername string
	SMTPPassword Secret
	// SMTPAllowPlaintext は、TLS に対応しない SMTP サーバー(認証なしの家の中の中継)へ平文で送ることを許す。
	// 既定は false(TLS に上げられなければ送らない)。認証情報はこの設定に関わらず TLS の上でしか送らない。
	SMTPAllowPlaintext bool
}

var known = map[string]bool{
	EnvPublicHost: true, EnvDataDir: true, EnvListenAddr: true,
	EnvLogLevel: true, EnvShutdownTimeout: true,
	EnvAgeRecipient: true, EnvBackupDir: true, EnvBackupCopyDir: true, EnvBackupCopyCmd: true,
	EnvBackupDaily: true, EnvBackupWeekly: true,
	EnvOpsEventRetentionDays: true,
	EnvSelfCheckInterval:     true, EnvSelfCheckDiskMinMB: true,
	EnvSMTPAddr: true, EnvSMTPFrom: true, EnvSMTPTo: true, EnvSMTPUsername: true, EnvSMTPPassword: true,
	EnvSMTPAllowPlaintext: true,
}

// Load は environ("KEY=VALUE" の一覧。os.Environ() の形式)から設定を作る。
// 検出した問題はすべてまとめて返す。エラー文に値は含めない(秘密の混入を避ける)。
func Load(environ []string) (Config, error) { return LoadAllowing(environ) }

// LoadAllowing は Load と同じだが、extra に挙げた名前の変数を「未知の環境変数」として扱わない(値は読まない)。
// テスト用ビルド(ビルドタグ gkxtest)が、自分の口を有効にする変数を通すためだけに使う。配布するビルドは extra を渡さない。
func LoadAllowing(environ []string, extra ...string) (Config, error) {
	allowed := map[string]bool{}
	for _, k := range extra {
		allowed[k] = true
	}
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
		if strings.HasPrefix(k, prefix) && !known[k] && !allowed[k] {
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
	c.SelfCheckDiskMinMB = DefaultSelfCheckDiskMinMB
	for _, p := range []struct {
		key string
		dst *int
		min int
		max int
	}{{EnvBackupDaily, &c.BackupDaily, 1, 3650}, {EnvBackupWeekly, &c.BackupWeekly, 0, 3650}, {EnvOpsEventRetentionDays, &retentionDays, 1, 3650},
		{EnvSelfCheckDiskMinMB, &c.SelfCheckDiskMinMB, 1, 1 << 20}} {
		if s := strings.TrimSpace(env[p.key]); s != "" {
			n, err := strconv.Atoi(s)
			if err != nil || n < p.min || n > p.max {
				errs = append(errs, fmt.Errorf("%s は %d 以上 %d 以下の整数で指定してください", p.key, p.min, p.max))
			} else {
				*p.dst = n
			}
		}
	}

	c.OpsEventRetention = time.Duration(retentionDays) * 24 * time.Hour

	c.SelfCheckInterval = DefaultSelfCheckInterval
	if s := strings.TrimSpace(env[EnvSelfCheckInterval]); s != "" {
		d, err := time.ParseDuration(s)
		if err != nil || d < MinSelfCheckInterval {
			errs = append(errs, fmt.Errorf("%s は %s 以上の期間で指定してください(例 1h)", EnvSelfCheckInterval, MinSelfCheckInterval))
		} else {
			c.SelfCheckInterval = d
		}
	}
	errs = append(errs, c.loadSMTP(env)...)

	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return c, nil
}

// loadSMTP は通知メールの設定を読む。GILKAXA_SMTP_ADDR が空ならメールは送らない(他の SMTP の変数があれば綴り・設定漏れとして
// エラーにする)。エラー文に値は含めない。
func (c *Config) loadSMTP(env map[string]string) []error {
	var errs []error
	val := func(k string) string { return strings.TrimSpace(env[k]) }
	addr := val(EnvSMTPAddr)
	if addr == "" {
		for _, k := range []string{EnvSMTPFrom, EnvSMTPTo, EnvSMTPUsername, EnvSMTPPassword, EnvSMTPAllowPlaintext} {
			if val(k) != "" {
				errs = append(errs, fmt.Errorf("%s を使うには %s(SMTP サーバーの host:port)も設定してください", k, EnvSMTPAddr))
			}
		}
		return errs
	}
	if host, port, err := net.SplitHostPort(addr); err != nil || host == "" || port == "" {
		errs = append(errs, fmt.Errorf("%s は host:port 形式で指定してください(例 smtp.example.com:587)", EnvSMTPAddr))
	}
	var from string
	if a, err := mail.ParseAddress(val(EnvSMTPFrom)); err != nil {
		errs = append(errs, fmt.Errorf("%s はメールアドレスで指定してください(%s を設定したときは必須)", EnvSMTPFrom, EnvSMTPAddr))
	} else {
		from = a.Address
	}
	var to []string
	if list, err := mail.ParseAddressList(val(EnvSMTPTo)); err != nil || len(list) == 0 {
		errs = append(errs, fmt.Errorf("%s はメールアドレス(複数ならカンマ区切り)で指定してください(%s を設定したときは必須)", EnvSMTPTo, EnvSMTPAddr))
	} else {
		for _, a := range list {
			to = append(to, a.Address)
		}
	}
	user, pass := val(EnvSMTPUsername), env[EnvSMTPPassword] // パスワードは前後の空白も値として扱う
	if (user == "") != (pass == "") {
		errs = append(errs, fmt.Errorf("%s と %s は両方設定するか、両方空にしてください", EnvSMTPUsername, EnvSMTPPassword))
	}
	plain := false
	if s := val(EnvSMTPAllowPlaintext); s != "" {
		b, err := strconv.ParseBool(s)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s は true か false で指定してください", EnvSMTPAllowPlaintext))
		} else if b && user != "" {
			errs = append(errs, fmt.Errorf("%s は認証なしの中継でだけ使えます(%s を設定したときは TLS が必須)", EnvSMTPAllowPlaintext, EnvSMTPUsername))
		}
		plain = b
	}
	if len(errs) > 0 {
		return errs
	}
	c.SMTPAddr, c.SMTPFrom, c.SMTPTo, c.SMTPUsername, c.SMTPPassword, c.SMTPAllowPlaintext = addr, from, to, user, Secret(pass), plain
	return nil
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
		slog.String("selfcheck_interval", c.SelfCheckInterval.String()),
		slog.Int("selfcheck_disk_min_mb", c.SelfCheckDiskMinMB),
		slog.Bool("smtp", c.SMTPAddr != ""), // サーバー・アドレス・認証情報は出さない(メールを送る設定かどうかだけ)
	)
}
