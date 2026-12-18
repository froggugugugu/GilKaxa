package config

import (
	"os"
	"regexp"
	"sort"
	"strings"
	"testing"
	"time"
)

var envKeyRe = regexp.MustCompile(`^\s+(GILKAXA_[A-Z0-9_]+):`)

// composeGilkaxadEnv は compose.yaml の gilkaxad サービスの environment: に書かれた GILKAXA_ 変数名を返す。
// YAML ライブラリを足さずに、インデントで services.gilkaxad.environment の範囲だけを読む。
func composeGilkaxadEnv(t *testing.T) map[string]string {
	t.Helper()
	b, err := os.ReadFile("../../compose.yaml")
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]string{}
	inSvc, inEnv := false, false
	for _, line := range strings.Split(string(b), "\n") {
		trim := strings.TrimSpace(line)
		if trim == "" || strings.HasPrefix(trim, "#") {
			continue
		}
		indent := len(line) - len(strings.TrimLeft(line, " "))
		switch {
		case indent == 2 && strings.HasSuffix(trim, ":"):
			inSvc, inEnv = trim == "gilkaxad:", false
		case inSvc && indent == 4:
			inEnv = trim == "environment:"
		case inSvc && inEnv && indent == 6:
			if m := envKeyRe.FindStringSubmatch(line); m != nil {
				out[m[1]] = strings.TrimSpace(strings.TrimPrefix(trim, m[1]+":"))
			}
		}
	}
	return out
}

// config が読む GILKAXA_ 変数と compose が gilkaxad に渡す変数は一致する(渡し忘れ・綴り違いを防ぐ)。
func TestComposePassesExactlyTheKnownEnv(t *testing.T) {
	got := composeGilkaxadEnv(t)
	if len(got) == 0 {
		t.Fatal("compose.yaml から gilkaxad の environment を読めなかった")
	}
	var missing, extra []string
	for k := range known {
		if _, ok := got[k]; !ok {
			missing = append(missing, k)
		}
	}
	for k := range got {
		if !known[k] {
			extra = append(extra, k) // config は未知の GILKAXA_ 変数で起動に失敗する
		}
	}
	sort.Strings(missing)
	sort.Strings(extra)
	if len(missing) > 0 {
		t.Errorf("config が読むのに compose が gilkaxad に渡していない変数: %v", missing)
	}
	if len(extra) > 0 {
		t.Errorf("compose が渡すが config が知らない変数(起動時エラーになる): %v", extra)
	}
}

// 任意の変数は ${VAR:-...} の形で、同名の変数を参照する(ホストの .env から渡る)。
func TestComposeEnvReferencesSameName(t *testing.T) {
	for k, v := range composeGilkaxadEnv(t) {
		if strings.HasPrefix(v, "$") && !strings.HasPrefix(v, "${"+k+":") {
			t.Errorf("%s の値 %q は同名の変数を参照していない", k, v)
		}
	}
}

// .env.example はすべての変数(compose 側で固定値のものを除く)を説明付きで載せる。
func TestEnvExampleMentionsKnownEnv(t *testing.T) {
	b, err := os.ReadFile("../../.env.example")
	if err != nil {
		t.Fatal(err)
	}
	fixed := map[string]bool{EnvDataDir: true, EnvListenAddr: true} // compose が固定値を渡す(利用者は触らない)
	for k := range known {
		if fixed[k] {
			continue
		}
		if !regexp.MustCompile(`(?m)^` + k + `=`).Match(b) {
			t.Errorf(".env.example に %s= が無い", k)
		}
	}
}

// 空文字は「未指定」と同じ(compose の ${VAR:-} が空を渡しても既定値になる)。
func TestEmptyOptionalEnvUsesDefaults(t *testing.T) {
	env := []string{"GILKAXA_PUBLIC_HOST=h.example"}
	for _, k := range []string{EnvLogLevel, EnvShutdownTimeout, EnvAgeRecipient, EnvBackupDir, EnvBackupCopyDir,
		EnvBackupCopyCmd, EnvBackupDaily, EnvBackupWeekly, EnvOpsEventRetentionDays,
		EnvSelfCheckInterval, EnvSelfCheckDiskMinMB, EnvSMTPAddr, EnvSMTPFrom, EnvSMTPTo, EnvSMTPUsername, EnvSMTPPassword, EnvSMTPAllowPlaintext} {
		env = append(env, k+"=")
	}
	c, err := Load(env)
	if err != nil {
		t.Fatal(err)
	}
	if c.ShutdownTimeout != DefaultShutdownTimeout || c.BackupDaily != DefaultBackupDaily || c.BackupWeekly != DefaultBackupWeekly ||
		c.BackupDir != "/data/backups" || c.BackupCopyDir != "" || len(c.BackupCopyCmd) != 0 || c.AgeRecipient != "" || c.LogLevel.String() != "INFO" ||
		c.OpsEventRetention != DefaultOpsEventRetentionDays*24*time.Hour ||
		c.SelfCheckInterval != DefaultSelfCheckInterval || c.SelfCheckDiskMinMB != DefaultSelfCheckDiskMinMB || c.SMTPAddr != "" {
		t.Errorf("空文字が既定値扱いになっていない: %+v", c)
	}
}

// 外部イメージは digest 固定、gilkaxad は read_only なので SQLite の一時ファイル用に /tmp を tmpfs にしている。
func TestComposeImageDigestAndTmpfs(t *testing.T) {
	b, err := os.ReadFile("../../compose.yaml")
	if err != nil {
		t.Fatal(err)
	}
	text := string(b)
	if !regexp.MustCompile(`(?m)^\s+image: tailscale/tailscale:v[0-9.]+@sha256:[0-9a-f]{64}\s*$`).MatchString(text) {
		t.Error("tailscale のイメージが 版タグ@sha256:<64 桁> になっていない")
	}
	if !regexp.MustCompile(`(?m)^\s+tmpfs:\s*\n\s+- /tmp[:\s]`).MatchString(text) {
		t.Error("gilkaxad に tmpfs: /tmp が無い")
	}
}

// T136(FR-029): 標準出力のログは大きさで上限を付ける(json-file は期間では回らない)。両方のコンテナが同じ設定を使う。
func TestComposeLimitsContainerLogs(t *testing.T) {
	b, err := os.ReadFile("../../compose.yaml")
	if err != nil {
		t.Fatal(err)
	}
	text := string(b)
	if !regexp.MustCompile(`(?m)^x-logging: &default-logging\n  driver: json-file\n  options:\n    max-size: "[0-9]+[km]"\n    max-file: "[0-9]+"$`).MatchString(text) {
		t.Error("x-logging(json-file の max-size / max-file)が無い")
	}
	if n := len(regexp.MustCompile(`(?m)^    logging: \*default-logging$`).FindAllString(text, -1)); n != 2 {
		t.Errorf("logging: *default-logging を持つサービスが %d 個(tailscale と gilkaxad の 2 個のはず)", n)
	}
}
