package ops

import (
	"bufio"
	"fmt"
	"log/slog"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"mime"
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

// fakeSMTP は最小限の SMTP サーバー(テスト用)。受け取ったコマンドと本文を記録する。
type fakeSMTP struct {
	ln       net.Listener
	startTLS *tls.Config // nil なら STARTTLS を広告しない
	implicit *tls.Config // nil でなければ最初から TLS(465 番相当)
	dropQuit bool        // QUIT に応答せず接続を切る

	mu    sync.Mutex
	conns int
	lines []string // 受け取ったコマンド(TLS の前後を問わず)
	data  []string // DATA の本文(メールごと)
}

func newFakeSMTP(t *testing.T, startTLS, implicit *tls.Config) *fakeSMTP {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &fakeSMTP{ln: ln, startTLS: startTLS, implicit: implicit}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			s.mu.Lock()
			s.conns++
			s.mu.Unlock()
			go s.serve(c)
		}
	}()
	return s
}

func (s *fakeSMTP) snapshot() (conns int, lines, data []string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.conns, append([]string(nil), s.lines...), append([]string(nil), s.data...)
}

func (s *fakeSMTP) serve(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	encrypted := false
	if s.implicit != nil {
		tc := tls.Server(c, s.implicit)
		if tc.Handshake() != nil {
			return
		}
		c, encrypted = tc, true
	}
	r := bufio.NewReader(c)
	say := func(line string) { _, _ = c.Write([]byte(line + "\r\n")) }
	say("220 fake ESMTP")
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return
		}
		line = strings.TrimRight(line, "\r\n")
		s.mu.Lock()
		s.lines = append(s.lines, line)
		s.mu.Unlock()
		cmd := strings.ToUpper(line)
		switch {
		case strings.HasPrefix(cmd, "EHLO"):
			if s.startTLS != nil && !encrypted {
				say("250-fake")
				say("250 STARTTLS")
			} else {
				say("250-fake")
				say("250 AUTH PLAIN")
			}
		case cmd == "STARTTLS":
			say("220 go ahead")
			tc := tls.Server(c, s.startTLS)
			if tc.Handshake() != nil {
				return
			}
			c, encrypted = tc, true
			r = bufio.NewReader(c)
		case strings.HasPrefix(cmd, "AUTH"):
			say("235 ok")
		case strings.HasPrefix(cmd, "MAIL FROM"), strings.HasPrefix(cmd, "RCPT TO"):
			say("250 ok")
		case cmd == "DATA":
			say("354 send")
			var b strings.Builder
			for {
				l, err := r.ReadString('\n')
				if err != nil {
					return
				}
				if l == ".\r\n" {
					break
				}
				b.WriteString(l)
			}
			s.mu.Lock()
			s.data = append(s.data, b.String())
			s.mu.Unlock()
			say("250 queued")
		case cmd == "QUIT":
			if !s.dropQuit {
				say("221 bye")
			}
			return
		default:
			say("500 unknown")
		}
	}
}

// testTLS は 127.0.0.1 用の自己署名証明書のサーバー設定と、それを信頼するクライアント設定を返す。
func testTLS(t *testing.T) (server, client *tls.Config) {
	t.Helper()
	cert, _, err := LoadOrCreateCert(t.TempDir(), "127.0.0.1", time.Now())
	if err != nil {
		t.Fatal(err)
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	pool.AddCert(leaf)
	return &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12},
		&tls.Config{RootCAs: pool, ServerName: "127.0.0.1", MinVersion: tls.VersionTLS12}
}

var mailItems = []SelfCheckItem{
	{ID: SelfCheckDisk, Title: "ディスクの空き", Code: "disk_low", Message: "ディスクの空きが少なくなっています。", Fix: "空きを増やしてください。"},
	{ID: SelfCheckTailscale, Title: "Tailscale の接続", Code: "tailscale_no_address", Message: "つながっていません。", Fix: "docker compose ps を確かめてください。"},
}

func decodeBody(t *testing.T, msg string) (headers, body string) {
	t.Helper()
	h, b, ok := strings.Cut(msg, "\r\n\r\n")
	if !ok {
		t.Fatalf("ヘッダと本文の区切りが無い: %q", msg)
	}
	raw, err := base64.StdEncoding.DecodeString(strings.ReplaceAll(b, "\r\n", ""))
	if err != nil {
		t.Fatalf("本文が Base64 でない: %v", err)
	}
	return h, string(raw)
}

// 未設定(Addr が空)なら通知先は作られない。
func TestNewMailNotifierNilWhenUnconfigured(t *testing.T) {
	if NewMailNotifier(MailConfig{}) != nil || NewMailNotifier(MailConfig{From: "a@example.com", To: []string{"b@example.com"}}) != nil {
		t.Fatal("Addr が空なら nil のはず")
	}
}

// 平文を明示的に許したときだけ、認証なし・TLS なしの中継(家の中の SMTP)へ送れる。本文は項目の名前・状態・直し方とサーバー名だけ。
func TestMailNotifierSendsPlain(t *testing.T) {
	s := newFakeSMTP(t, nil, nil)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "gilkaxa@example.com",
		To: []string{"admin@example.com", "second@example.com"}, ServerName: "gilkaxa.example.ts.net", AllowPlaintext: true})
	at := time.Date(2026, 12, 19, 1, 2, 0, 0, time.UTC)
	if err := m.NotifySelfCheck(context.Background(), at, mailItems); err != nil {
		t.Fatal(err)
	}
	_, lines, data := s.snapshot()
	joined := strings.Join(lines, "\n")
	for _, want := range []string{"MAIL FROM:<gilkaxa@example.com>", "RCPT TO:<admin@example.com>", "RCPT TO:<second@example.com>"} {
		if !strings.Contains(joined, want) {
			t.Errorf("%q が無い: %s", want, joined)
		}
	}
	if strings.Contains(joined, "AUTH") {
		t.Errorf("認証なしの設定で AUTH を送った: %s", joined)
	}
	if len(data) != 1 {
		t.Fatalf("メール = %d 通", len(data))
	}
	h, body := decodeBody(t, data[0])
	for _, want := range []string{"From: <gilkaxa@example.com>", "To: <admin@example.com>, <second@example.com>",
		"Content-Type: text/plain; charset=UTF-8", "Date: Sat, 19 Dec 2026 01:02:00 +0000"} {
		if !strings.Contains(h, want) {
			t.Errorf("ヘッダに %q が無い: %s", want, h)
		}
	}
	var subject string
	for _, l := range strings.Split(strings.ReplaceAll(h, "\r\n ", " "), "\r\n") { // 折り返しを戻してから読む
		if v, ok := strings.CutPrefix(l, "Subject: "); ok {
			subject, _ = new(mime.WordDecoder).DecodeHeader(v)
		}
	}
	if subject != "[GilKaxa] サーバーの異常: ディスクの空き、Tailscale の接続" {
		t.Errorf("件名 = %q", subject)
	}
	for _, want := range []string{"gilkaxa.example.ts.net", "2026-12-19 01:02 UTC", "■ ディスクの空き", "状態: ディスクの空きが少なくなっています。",
		"直し方: 空きを増やしてください。", "■ Tailscale の接続", "直し方: docker compose ps を確かめてください。"} {
		if !strings.Contains(body, want) {
			t.Errorf("本文に %q が無い: %s", want, body)
		}
	}
	for _, l := range strings.Split(data[0], "\r\n") {
		if len(l) > 78 {
			t.Errorf("78 文字を超える行: %q", l)
		}
	}
}

// 異常の項目が無ければ接続もしない。
func TestMailNotifierNoItemsNoConnection(t *testing.T) {
	s := newFakeSMTP(t, nil, nil)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"}})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), nil); err != nil {
		t.Fatal(err)
	}
	if conns, _, _ := s.snapshot(); conns != 0 {
		t.Fatalf("接続 = %d", conns)
	}
}

// STARTTLS のあるサーバーでは TLS に上げてから認証する(認証情報は TLS の前に流れない)。
func TestMailNotifierStartTLSAndAuth(t *testing.T) {
	srvTLS, cliTLS := testTLS(t)
	s := newFakeSMTP(t, srvTLS, nil)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"},
		Username: "user", Password: "PW-SECRET-1", tlsConfig: cliTLS})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems); err != nil {
		t.Fatal(err)
	}
	_, lines, data := s.snapshot()
	iTLS, iAuth := -1, -1
	for i, l := range lines {
		if l == "STARTTLS" {
			iTLS = i
		}
		if strings.HasPrefix(l, "AUTH PLAIN ") {
			iAuth = i
		}
	}
	if iTLS < 0 || iAuth < iTLS {
		t.Fatalf("STARTTLS の後に AUTH のはず: %v", lines)
	}
	if len(data) != 1 {
		t.Fatalf("メール = %d 通", len(data))
	}
	if _, body := decodeBody(t, data[0]); strings.Contains(body, "PW-SECRET-1") || strings.Contains(body, "user") {
		t.Fatalf("本文に認証情報がある: %s", body)
	}
}

// 最初から TLS のサーバー(465 番の方式)でも認証して送れる。
func TestMailNotifierImplicitTLS(t *testing.T) {
	srvTLS, cliTLS := testTLS(t)
	s := newFakeSMTP(t, nil, srvTLS)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"},
		Username: "user", Password: "PW-SECRET-3", tlsConfig: cliTLS, implicitTLS: true})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems); err != nil {
		t.Fatal(err)
	}
	_, lines, data := s.snapshot()
	if len(data) != 1 || !strings.Contains(strings.Join(lines, "\n"), "AUTH PLAIN ") {
		t.Fatalf("メール = %d 通, %v", len(data), lines)
	}
}

// TLS に対応しないサーバーへは、認証情報を送らずにエラーにする。
func TestMailNotifierRefusesAuthWithoutTLS(t *testing.T) {
	s := newFakeSMTP(t, nil, nil)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"},
		Username: "user", Password: "PW-SECRET-2"})
	err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems)
	if err == nil || !strings.Contains(err.Error(), "TLS") {
		t.Fatalf("エラーのはずが %v", err)
	}
	if strings.Contains(err.Error(), "PW-SECRET-2") {
		t.Fatalf("エラー文にパスワードがある: %v", err)
	}
	_, lines, data := s.snapshot()
	if len(data) != 0 {
		t.Fatal("メールを送った")
	}
	for _, l := range lines {
		if strings.HasPrefix(strings.ToUpper(l), "AUTH") {
			t.Fatalf("TLS なしで AUTH を送った: %v", lines)
		}
	}
}

// 証明書を検証できないサーバー(自己署名)には送らない(既定の TLS 設定はホスト名を検証する)。
func TestMailNotifierVerifiesServerCertificate(t *testing.T) {
	srvTLS, _ := testTLS(t)
	s := newFakeSMTP(t, srvTLS, nil)
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"}})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems); err == nil {
		t.Fatal("証明書を検証できないのに送れた")
	}
	if _, _, data := s.snapshot(); len(data) != 0 {
		t.Fatal("メールを送った")
	}
}

// つながらないサーバーは時間内にエラーで戻る(定期処理を止めない)。
func TestMailNotifierConnectError(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	ln.Close()
	m := NewMailNotifier(MailConfig{Addr: addr, From: "a@example.com", To: []string{"b@example.com"}})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems); err == nil {
		t.Fatal("エラーのはず")
	}
}

// 既定(平文を許さない)では、TLS に対応しないサーバーへは認証なしでも送らない。平文を許しても、認証情報があれば送らない。
func TestMailNotifierRequiresTLSByDefault(t *testing.T) {
	for name, cfg := range map[string]MailConfig{
		"既定":        {},
		"平文を許可 + 認証": {AllowPlaintext: true, Username: "user", Password: "PW-SECRET-4"},
	} {
		t.Run(name, func(t *testing.T) {
			s := newFakeSMTP(t, nil, nil)
			cfg.Addr, cfg.From, cfg.To = s.ln.Addr().String(), "a@example.com", []string{"b@example.com"}
			err := NewMailNotifier(cfg).NotifySelfCheck(context.Background(), time.Now(), mailItems)
			if err == nil || !strings.Contains(err.Error(), "TLS") || strings.Contains(err.Error(), "PW-SECRET-4") {
				t.Fatalf("エラーのはずが %v", err)
			}
			_, lines, data := s.snapshot()
			if len(data) != 0 {
				t.Fatal("メールを送った")
			}
			for _, l := range lines {
				if u := strings.ToUpper(l); strings.HasPrefix(u, "AUTH") || strings.HasPrefix(u, "MAIL FROM") {
					t.Fatalf("TLS なしで %q を送った", l)
				}
			}
		})
	}
}

// 本文の終端が受理された後の QUIT の失敗は、送信の失敗にしない(受理済みのメールを次の周期で送り直さない)。
func TestMailNotifierQuitFailureIsNotAnError(t *testing.T) {
	s := newFakeSMTP(t, nil, nil)
	s.dropQuit = true
	m := NewMailNotifier(MailConfig{Addr: s.ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"}, AllowPlaintext: true})
	if err := m.NotifySelfCheck(context.Background(), time.Now(), mailItems); err != nil {
		t.Fatalf("QUIT の失敗がエラーになった: %v", err)
	}
	// セルフチェックを通しても、送るのは 1 回だけ(通知済みになる)
	e := newSCEnv(t)
	e.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	c := NewSelfChecker(e.st, e.clk, NewLogger(e.log, slog.LevelInfo), e.cfg, m)
	for i := 0; i < 4; i++ {
		c.Run(context.Background())
	}
	if _, _, data := s.snapshot(); len(data) != 2 { // 上の直接の 1 通 + セルフチェックの 1 通
		t.Fatalf("メール = %d 通(2 のはず)", len(data))
	}
	if strings.Contains(e.log.String(), "送れませんでした") {
		t.Fatalf("送信の失敗として扱われた: %s", e.log.String())
	}
}

// 応答しないサーバーとの通信の途中でも、親の ctx の取り消し(サーバーの停止)ですぐ戻る。
func TestMailNotifierStopsOnContextCancel(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	held := make(chan net.Conn, 1)
	go func() {
		if c, err := ln.Accept(); err == nil {
			held <- c // 挨拶(220)を返さずに持ち続ける
		}
	}()
	defer func() {
		select {
		case c := <-held:
			c.Close()
		default:
		}
	}()
	m := NewMailNotifier(MailConfig{Addr: ln.Addr().String(), From: "a@example.com", To: []string{"b@example.com"}, AllowPlaintext: true})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- m.NotifySelfCheck(ctx, time.Now(), mailItems) }()
	time.Sleep(100 * time.Millisecond)
	cancel()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("エラーのはず")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("ctx を取り消しても戻らない")
	}
}

// パスワードは、設定や通知先を fmt / slog で丸ごと出しても値が出ない。
func TestMailPasswordNeverPrinted(t *testing.T) {
	cfg := MailConfig{Addr: "smtp.example.com:587", From: "a@example.com", To: []string{"b@example.com"}, Username: "user", Password: "PW-SECRET-5"}
	m := NewMailNotifier(cfg)
	var buf strings.Builder
	slog.New(slog.NewJSONHandler(&buf, nil)).Info("x", "cfg", cfg, "notifier", m)
	out := fmt.Sprintf("%v %+v %#v %v %+v %#v", cfg, cfg, cfg, m, m, m) + buf.String()
	if strings.Contains(out, "PW-SECRET-5") {
		t.Fatalf("パスワードが出ている: %s", out)
	}
	if m.password() != "PW-SECRET-5" {
		t.Fatal("送信に使う値が保たれていない")
	}
}
