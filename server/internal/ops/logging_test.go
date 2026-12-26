package ops

import (
	"bytes"
	"encoding/json"
	"errors"
	"log/slog"
	"slices"
	"strings"
	"testing"
)

func logLine(t *testing.T, buf *bytes.Buffer) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(bytes.TrimSpace(buf.Bytes()), &m); err != nil {
		t.Fatalf("JSON でない: %q", buf.String())
	}
	buf.Reset()
	return m
}

func TestLoggerRedactsKeysOutsideAllowList(t *testing.T) {
	var buf bytes.Buffer
	log := NewLogger(&buf, slog.LevelDebug)
	log.Info("ok", "item_name", "NOLEAK銀行", "url", "https://nolealk.example.invalid", "username", "taro",
		"invite_token", "TOKEN123", "blob", "QUJD", "e_wrap", "SEALED", "display_name", "太郎",
		"err", errors.New("db closed"), "server_id", "srv-1", "count", 3)
	out := buf.String()
	for _, s := range []string{"NOLEAK銀行", "nolealk.example", "taro", "TOKEN123", "QUJD", "SEALED", "太郎"} {
		if strings.Contains(out, s) {
			t.Errorf("%q がログに出た: %s", s, out)
		}
	}
	m := logLine(t, &buf)
	for _, k := range []string{"item_name", "url", "username", "invite_token", "blob", "e_wrap", "display_name"} {
		if m[k] != RedactedValue {
			t.Errorf("%s = %v, want %s", k, m[k], RedactedValue)
		}
	}
	if m["err"] != "db closed" || m["server_id"] != "srv-1" || m["count"] != float64(3) {
		t.Errorf("許可した属性が変わった: %v", m)
	}
	if m["msg"] != "ok" || m["level"] != "INFO" || m["time"] == nil {
		t.Errorf("標準属性: %v", m)
	}
}

type cfgLike struct{}

func (cfgLike) LogValue() slog.Value {
	return slog.GroupValue(slog.String("public_host", "gk.example.invalid"), slog.String("secret_cmd", "curl --token=ABC"))
}

func TestLoggerChecksGroupsAndLogValuers(t *testing.T) {
	var buf bytes.Buffer
	log := NewLogger(&buf, slog.LevelInfo)
	log.Info("cfg", "config", cfgLike{}, slog.Group("misc", slog.String("err", "x")))
	m := logLine(t, &buf)
	cfg := m["config"].(map[string]any)
	if cfg["public_host"] != "gk.example.invalid" || cfg["secret_cmd"] != RedactedValue {
		t.Errorf("config: %v", cfg)
	}
	if m["misc"].(map[string]any)["err"] != RedactedValue {
		t.Errorf("許可リストは完全パス(misc.err は不許可): %v", m["misc"])
	}
}

func TestLoggerWithAttrsAndWithGroup(t *testing.T) {
	var buf bytes.Buffer
	log := NewLogger(&buf, slog.LevelInfo).With("server_id", "s", "password", "PW-NOLEAK")
	log.Info("m")
	m := logLine(t, &buf)
	if m["server_id"] != "s" || m["password"] != RedactedValue {
		t.Errorf("With: %v", m)
	}
	NewLogger(&buf, slog.LevelInfo).WithGroup("g").Info("m", "err", "e", "x", "SECRET-NOLEAK")
	if out := buf.String(); strings.Contains(out, "SECRET-NOLEAK") || !strings.Contains(out, `"g":{`) {
		t.Errorf("WithGroup: %s", out)
	}
}

func TestLoggerRespectsLevel(t *testing.T) {
	var buf bytes.Buffer
	NewLogger(&buf, slog.LevelWarn).Info("hidden")
	if buf.Len() != 0 {
		t.Errorf("Info が出た: %s", buf.String())
	}
}

func TestAllowListHasNoSensitiveKeys(t *testing.T) {
	banned := []string{"name", "url", "user", "token", "blob", "wrap", "key", "secret", "password", "sk", "rc", "note", "sig"}
	for _, k := range LogAllowedKeys() {
		leaf := k[strings.LastIndex(k, ".")+1:]
		if leaf == "server_id" || leaf == "spki_sha256_base64" || leaf == "public_host" || leaf == "data_dir" || leaf == "backup_dir" {
			continue
		}
		for _, b := range banned {
			if slices.Contains(strings.Split(leaf, "_"), b) {
				t.Errorf("許可リストに秘密を連想させるキー %q(語 %q)がある。値が秘密を含まないことを確認して例外にする", k, b)
			}
		}
	}
}
