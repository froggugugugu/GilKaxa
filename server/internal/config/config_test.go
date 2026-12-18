package config

import (
	"bytes"
	"log/slog"
	"strings"
	"testing"
	"time"

	"filippo.io/age"
)

func TestLoadDefaults(t *testing.T) {
	c, err := Load([]string{"GILKAXA_PUBLIC_HOST=gilkaxa.example.ts.net"})
	if err != nil {
		t.Fatal(err)
	}
	if c.DataDir != "/data" || c.ListenAddr != ":443" || c.LogLevel != slog.LevelInfo || c.ShutdownTimeout != 10*time.Second {
		t.Fatalf("既定値が想定と違う: %+v", c)
	}
	if c.PublicHost != "gilkaxa.example.ts.net" {
		t.Fatalf("PublicHost = %q", c.PublicHost)
	}
}

func TestLoadOverrides(t *testing.T) {
	c, err := Load([]string{
		"GILKAXA_PUBLIC_HOST=h", "GILKAXA_DATA_DIR=/var/x", "GILKAXA_LISTEN_ADDR=127.0.0.1:8443",
		"GILKAXA_LOG_LEVEL=debug", "GILKAXA_SHUTDOWN_TIMEOUT=3s",
	})
	if err != nil {
		t.Fatal(err)
	}
	if c.DataDir != "/var/x" || c.ListenAddr != "127.0.0.1:8443" || c.LogLevel != slog.LevelDebug || c.ShutdownTimeout != 3*time.Second {
		t.Fatalf("上書きが反映されていない: %+v", c)
	}
}

func TestLoadErrors(t *testing.T) {
	cases := map[string][]string{
		"必須欠落":     {},
		"空白だけ":     {"GILKAXA_PUBLIC_HOST=  "},
		"ホストにスキーム": {"GILKAXA_PUBLIC_HOST=https://h"},
		"ホストにポート":  {"GILKAXA_PUBLIC_HOST=h:443"},
		"相対パス":     {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_DATA_DIR=data"},
		"待受不正":     {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_LISTEN_ADDR=443"},
		"ログレベル不正":  {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_LOG_LEVEL=loud"},
		"期間不正":     {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_SHUTDOWN_TIMEOUT=abc"},
		"期間ゼロ":     {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_SHUTDOWN_TIMEOUT=0s"},
		"未知の変数":    {"GILKAXA_PUBLIC_HOST=h", "GILKAXA_PUBLIC_HOTS=x"},
	}
	for name, env := range cases {
		t.Run(name, func(t *testing.T) {
			if _, err := Load(env); err == nil {
				t.Fatal("エラーになるべき")
			}
		})
	}
}

func TestLoadReportsAllProblemsWithoutValues(t *testing.T) {
	_, err := Load([]string{"GILKAXA_DATA_DIR=rel-secret-value", "GILKAXA_LOG_LEVEL=zzz-secret-value"})
	if err == nil {
		t.Fatal("エラーになるべき")
	}
	msg := err.Error()
	for _, want := range []string{EnvPublicHost, EnvDataDir, EnvLogLevel} {
		if !strings.Contains(msg, want) {
			t.Errorf("%s の指摘が無い: %s", want, msg)
		}
	}
	if strings.Contains(msg, "secret-value") {
		t.Errorf("エラー文に値が出ている: %s", msg)
	}
}

func TestIgnoresForeignVariables(t *testing.T) {
	// GILKAXA_ 以外(TS_AUTHKEY 等)は読まないし、エラーにもしない
	c, err := Load([]string{"GILKAXA_PUBLIC_HOST=h", "TS_AUTHKEY=tskey-auth-SECRET", "PATH=/bin"})
	if err != nil {
		t.Fatal(err)
	}
	var buf bytes.Buffer
	slog.New(slog.NewTextHandler(&buf, nil)).Info("config", "config", c)
	if strings.Contains(buf.String(), "SECRET") {
		t.Fatalf("ログに秘密値が出ている: %s", buf.String())
	}
	if !strings.Contains(buf.String(), "public_host=h") {
		t.Fatalf("ログに設定が出ていない: %s", buf.String())
	}
}

func TestLoadBackupDefaultsAndOverrides(t *testing.T) {
	id, err := age.GenerateX25519Identity()
	if err != nil {
		t.Fatal(err)
	}
	rcpt := id.Recipient().String()
	c, err := Load([]string{"GILKAXA_PUBLIC_HOST=h"})
	if err != nil {
		t.Fatal(err)
	}
	if c.BackupDir != "/data/backups" || c.BackupDaily != 7 || c.BackupWeekly != 4 || c.AgeRecipient != "" || len(c.BackupCopyCmd) != 0 {
		t.Fatalf("バックアップ既定値が想定と違う: %+v", c)
	}
	c, err = Load([]string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_BACKUP_DIR=/b", "GILKAXA_BACKUP_COPY_DIR=/c",
		"GILKAXA_BACKUP_COPY_CMD=rclone copyto {file} r:{name}", "GILKAXA_BACKUP_DAILY=3", "GILKAXA_BACKUP_WEEKLY=0",
		"GILKAXA_AGE_RECIPIENT=" + rcpt})
	if err != nil {
		t.Fatal(err)
	}
	if c.BackupDir != "/b" || c.BackupCopyDir != "/c" || c.BackupDaily != 3 || c.BackupWeekly != 0 || c.AgeRecipient != rcpt ||
		len(c.BackupCopyCmd) != 4 || c.BackupCopyCmd[1] != "copyto" {
		t.Fatalf("上書きが反映されていない: %+v", c)
	}
	var buf bytes.Buffer
	slog.New(slog.NewTextHandler(&buf, nil)).Info("config", "config", c)
	if strings.Contains(buf.String(), "rclone") {
		t.Fatalf("ログにコピーコマンドが出ている: %s", buf.String())
	}
}

func TestLoadBackupErrors(t *testing.T) {
	for name, kv := range map[string]string{
		"保存先が相対": "GILKAXA_BACKUP_DIR=b", "コピー先が相対": "GILKAXA_BACKUP_COPY_DIR=c",
		"日次ゼロ": "GILKAXA_BACKUP_DAILY=0", "週次が負": "GILKAXA_BACKUP_WEEKLY=-1", "日次が数でない": "GILKAXA_BACKUP_DAILY=x",
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := Load([]string{"GILKAXA_PUBLIC_HOST=h", kv}); err == nil {
				t.Fatal("エラーになるべき")
			}
		})
	}
}

// age 公開鍵の形式は Load で検査する(秘密鍵・打ち間違いは起動時エラー。値はエラー文に含めない)。
func TestLoadRejectsBadAgeRecipient(t *testing.T) {
	id, _ := age.GenerateX25519Identity()
	for name, v := range map[string]string{"打ち間違い": "age1typo-SECRETVALUE", "秘密鍵": id.String(), "別形式": "ssh-ed25519 AAAA"} {
		_, err := Load([]string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_AGE_RECIPIENT=" + v})
		if err == nil || !strings.Contains(err.Error(), "GILKAXA_AGE_RECIPIENT") {
			t.Errorf("%s: エラーのはずが %v", name, err)
			continue
		}
		if strings.Contains(err.Error(), v) {
			t.Errorf("%s: エラー文に値が含まれる", name)
		}
	}
}

// T136(FR-029): ops_event の保持日数。既定 90 日、1〜3650 の整数だけ受ける。
func TestLoadOpsEventRetention(t *testing.T) {
	c, err := Load([]string{"GILKAXA_PUBLIC_HOST=h"})
	if err != nil || c.OpsEventRetention != 90*24*time.Hour {
		t.Fatalf("既定 = %v, %v", c.OpsEventRetention, err)
	}
	c, err = Load([]string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_OPS_EVENT_RETENTION_DAYS=30"})
	if err != nil || c.OpsEventRetention != 30*24*time.Hour {
		t.Fatalf("上書き = %v, %v", c.OpsEventRetention, err)
	}
	for _, v := range []string{"0", "-1", "3651", "x", "30d"} {
		if _, err := Load([]string{"GILKAXA_PUBLIC_HOST=h", "GILKAXA_OPS_EVENT_RETENTION_DAYS=" + v}); err == nil ||
			!strings.Contains(err.Error(), EnvOpsEventRetentionDays) {
			t.Errorf("%q: エラーのはずが %v", v, err)
		}
	}
}
