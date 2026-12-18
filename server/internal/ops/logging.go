package ops

import (
	"context"
	"io"
	"log/slog"
	"strings"
)

// ログの規約(ARCH §12.2 / NFR-002 / NFR-012)。
//
// サーバーのログには「許可リストにある属性」だけを出す。アイテム名・URL・ユーザー名・招待トークン・blob・鍵の包み(E_wrap など)・
// 表示名のような、ユーザーのデータや秘密に当たり得る値は、呼び出し側が誤って渡しても値を伏せる(キーは残し、値を RedactedValue にする)。
// 新しいログ属性を足すときは、ここの logAllowedKeys に足す(レビューで「その値は秘密を含まないか」を確認する)。

// RedactedValue は許可リストに無い属性の値の代わりに出す文字列。
const RedactedValue = "[REDACTED]"

// logAllowedKeys はログに値を出してよい属性の完全パス。グループ内の属性は "グループ名.キー" と書く。
// 値は識別子・件数・設定値・公開してよい指紋のみ(秘密・平文・暗号文・blob は入れない)。
var logAllowedKeys = map[string]struct{}{
	// slog 標準
	slog.TimeKey: {}, slog.LevelKey: {}, slog.MessageKey: {}, slog.SourceKey: {},
	// 共通
	"err": {}, "method": {}, "endpoint": {}, "server_id": {}, "addr": {}, "tls": {}, "count": {}, "created": {},
	// 初代管理者の招待の期限(時刻のみ。招待トークンは含まない)
	"expires_at": {},
	// TLS(公開鍵の指紋は公開してよい)
	"spki_sha256_base64": {},
	// バックアップ(パスはサーバーの設定値。内容は含まない)
	"dir": {}, "interval": {}, "file": {}, "removed": {}, "saved": {},
	// 削除ジョブ(件数のみ)
	"item_versions": {}, "nonces": {}, "ops_events": {},
	// 設定(config.Config.LogValue。コピー用コマンド本体や age 公開鍵は含まれない)
	"config.public_host": {}, "config.data_dir": {}, "config.listen_addr": {}, "config.log_level": {},
	"config.shutdown_timeout": {}, "config.backup_dir": {}, "config.backup_daily": {}, "config.backup_weekly": {},
	"config.backup_copy_dir": {}, "config.backup_copy_cmd": {},
	"config.ops_event_retention_days": {},
	"config.selfcheck_interval": {}, "config.selfcheck_disk_min_mb": {}, "config.smtp": {},
	// セルフチェック(成否と、異常の項目の ID だけ。disk / backup / cert / tailscale)
	"self_check_ok": {}, "self_check_failed": {},
}

// LogAllowedKeys は許可リスト(完全パス)のコピーを返す。テストや規約の確認に使う。
func LogAllowedKeys() []string {
	out := make([]string, 0, len(logAllowedKeys))
	for k := range logAllowedKeys {
		out = append(out, k)
	}
	return out
}

// IsLogKeyAllowed は完全パス(グループは "." でつなぐ)が許可リストにあるかを返す。
func IsLogKeyAllowed(path string) bool {
	_, ok := logAllowedKeys[path]
	return ok
}

// NewLogger は JSON 形式で w に書き、許可リスト外の属性の値を伏せる slog.Logger を返す。
func NewLogger(w io.Writer, level slog.Leveler) *slog.Logger {
	return slog.New(NewRedactingHandler(slog.NewJSONHandler(w, &slog.HandlerOptions{Level: level})))
}

// NewRedactingHandler は inner を包み、許可リストにない属性の値を RedactedValue に置き換えるハンドラを返す。
func NewRedactingHandler(inner slog.Handler) slog.Handler {
	return &redactingHandler{inner: inner}
}

type redactingHandler struct {
	inner  slog.Handler
	groups []string // 現在のグループ(WithGroup の積み重ね)
}

func (h *redactingHandler) Enabled(ctx context.Context, l slog.Level) bool {
	return h.inner.Enabled(ctx, l)
}

func (h *redactingHandler) Handle(ctx context.Context, r slog.Record) error {
	out := slog.NewRecord(r.Time, r.Level, r.Message, r.PC)
	r.Attrs(func(a slog.Attr) bool {
		out.AddAttrs(redactAttr(h.groups, a))
		return true
	})
	return h.inner.Handle(ctx, out)
}

func (h *redactingHandler) WithAttrs(attrs []slog.Attr) slog.Handler {
	red := make([]slog.Attr, len(attrs))
	for i, a := range attrs {
		red[i] = redactAttr(h.groups, a)
	}
	return &redactingHandler{inner: h.inner.WithAttrs(red), groups: h.groups}
}

func (h *redactingHandler) WithGroup(name string) slog.Handler {
	if name == "" {
		return h
	}
	g := append(append([]string(nil), h.groups...), name)
	return &redactingHandler{inner: h.inner.WithGroup(name), groups: g}
}

// redactAttr は属性を許可リストで検査する。LogValuer は先に解決し、グループは子まで再帰して検査する。
func redactAttr(groups []string, a slog.Attr) slog.Attr {
	v := a.Value.Resolve()
	if v.Kind() == slog.KindGroup {
		children := v.Group()
		next := groups
		if a.Key != "" {
			next = append(append([]string(nil), groups...), a.Key)
		}
		out := make([]any, len(children))
		for i, c := range children {
			out[i] = redactAttr(next, c)
		}
		if a.Key == "" { // キーなしグループは親にインラインされる(キーは保持される)
			return slog.Group("", out...)
		}
		return slog.Group(a.Key, out...)
	}
	if a.Equal(slog.Attr{}) {
		return a
	}
	path := strings.Join(append(append([]string(nil), groups...), a.Key), ".")
	if !IsLogKeyAllowed(path) {
		return slog.String(a.Key, RedactedValue)
	}
	return slog.Attr{Key: a.Key, Value: v}
}
