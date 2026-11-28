package config

import (
	"bytes"
	"log/slog"
	"strings"
	"testing"
	"time"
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
