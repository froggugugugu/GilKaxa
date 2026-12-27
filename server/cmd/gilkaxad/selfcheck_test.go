package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// mailSink は接続を数え、受け取ったメールの本文(DATA)を記録する最小限の SMTP サーバー(TLS・認証なし)。
type mailSink struct {
	ln net.Listener

	mu    sync.Mutex
	conns int
	data  []string
}

func newMailSink(t *testing.T) *mailSink {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &mailSink{ln: ln}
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

func (s *mailSink) serve(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	r := bufio.NewReader(c)
	say := func(l string) { _, _ = c.Write([]byte(l + "\r\n")) }
	say("220 sink")
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return
		}
		switch cmd := strings.ToUpper(strings.TrimSpace(line)); {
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
			say("221 bye")
			return
		default:
			say("250 ok")
		}
	}
}

func (s *mailSink) counts() (conns int, mails []string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.conns, append([]string(nil), s.data...)
}

// startWithSelfCheck は、セルフチェックに異常(ディスクの空きなし・tailnet のアドレスなし)を注入して起動する。
// 確かめ直しは 20 ms にする(本番は 1 分)。
func startWithSelfCheck(t *testing.T, dataDir string, clock store.Clock, extra ...string) *instance {
	t.Helper()
	orig := runFn
	runFn = func(ctx context.Context, env []string, logw, stdout io.Writer) error {
		o := testRunOptions(clock)
		o.SelfCheckConfirm = 20 * time.Millisecond
		o.TuneSelfCheck = func(c *ops.SelfCheckConfig) {
			c.DiskFree = func(string) (uint64, error) { return 5 << 20, nil }
			c.InterfaceAddrs = func() ([]net.Addr, error) { return nil, nil }
		}
		return runWithOptions(ctx, env, logw, stdout, o)
	}
	defer func() { runFn = orig }()
	return start(t, dataDir, extra...)
}

// waitLog は msg を含むログの行が n 回以上出るまで待つ。
func waitLog(t *testing.T, in *instance, msg string, n int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for strings.Count(in.log.String(), msg) < n {
		if time.Now().After(deadline) {
			t.Fatalf("ログに %q が %d 回出ない: %s", msg, n, in.log.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// T134(FR-028): 起動時にセルフチェックが走り、管理者の /v1/admin/status に項目ごとの状態と直し方が出る。
// メールが未設定なら、異常が続いても送信は起きない(SMTP サーバーへの接続が 0 回)。
func TestSelfCheckOnStartAndNoMailWhenUnconfigured(t *testing.T) {
	var info ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { info = i }
	defer func() { testConnectInfo = nil }()
	sink := newMailSink(t) // 設定には入れない(どこからも接続されないことを確かめる)
	clock := store.ClockFunc(time.Now)
	in := startWithSelfCheck(t, t.TempDir(), clock)
	defer in.stop()

	admin := newActor(t, in.addr, clock)
	code, body := admin.redeem(info.InviteToken, true)
	wantStatus(t, "admin redeem", code, 201, body)
	code, body = admin.do("GET", "/v1/admin/status", nil)
	wantStatus(t, "admin status", code, 200, body)
	var got struct {
		SelfCheck *struct {
			CheckedAt int64 `json:"checked_at"`
			OK        bool  `json:"ok"`
			Items     []struct {
				ID      string `json:"id"`
				OK      bool   `json:"ok"`
				Code    string `json:"code"`
				Message string `json:"message"`
				Fix     string `json:"fix"`
			} `json:"items"`
		} `json:"self_check"`
		Checks []struct {
			Kind   string `json:"kind"`
			OK     bool   `json:"ok"`
			Detail string `json:"detail"`
		} `json:"checks"`
	}
	if err := json.Unmarshal(body, &got); err != nil {
		t.Fatal(err)
	}
	if got.SelfCheck == nil || got.SelfCheck.OK || got.SelfCheck.CheckedAt == 0 || len(got.SelfCheck.Items) != 5 {
		t.Fatalf("self_check = %s", body)
	}
	want := map[string]string{"disk": "disk_low", "backup": "backup_not_configured", "cert": "ok", "tailscale": "tailscale_no_address",
		"family_recovery": "ok"}
	for _, it := range got.SelfCheck.Items {
		if it.Code != want[it.ID] || it.OK != (it.Code == "ok") || it.Message == "" || (it.Fix == "") != it.OK {
			t.Errorf("項目 = %+v(code は %s のはず)", it, want[it.ID])
		}
	}
	// 起動時の結果が checks(ops_event の履歴)にも 1 件ある
	found := false
	for _, c := range got.Checks {
		if c.Kind == "self_check" && !c.OK && c.Detail == "disk,backup,tailscale" {
			found = true
		}
	}
	if !found {
		t.Fatalf("checks に起動時のセルフチェックが無い: %s", body)
	}
	// 確かめ直し(2 回目)まで進んでも、メールは送らない
	waitLog(t, in, "セルフチェックで異常が見つかりました", 2)
	time.Sleep(100 * time.Millisecond)
	if conns, mails := sink.counts(); conns != 0 || len(mails) != 0 {
		t.Fatalf("メール未設定なのに SMTP へ接続した: conns=%d mails=%d", conns, len(mails))
	}
	if strings.Contains(in.log.String(), "通知メール") {
		t.Fatalf("通知のログが出ている: %s", in.log.String())
	}
	if strings.Contains(in.log.String(), ops.RedactedValue) {
		t.Fatalf("許可リストに無いログの属性がある: %s", in.log.String())
	}
}

// T134: メールを設定すると、異常が 2 回続いた時点で 1 通だけ届く。本文は項目と直し方だけ。
func TestSelfCheckSendsMailWhenConfigured(t *testing.T) {
	sink := newMailSink(t)
	in := startWithSelfCheck(t, t.TempDir(), store.ClockFunc(time.Now),
		"GILKAXA_SMTP_ADDR="+sink.ln.Addr().String(), "GILKAXA_SMTP_FROM=gilkaxa@example.com", "GILKAXA_SMTP_TO=admin@example.com",
		"GILKAXA_SMTP_ALLOW_PLAINTEXT=true") // テストの受け口は TLS なし
	defer in.stop()
	waitLog(t, in, "異常の通知メールを送りました", 1)
	time.Sleep(100 * time.Millisecond) // 続いているあいだは送り直さない
	conns, mails := sink.counts()
	if conns != 1 || len(mails) != 1 {
		t.Fatalf("conns=%d mails=%d", conns, len(mails))
	}
	_, b64body, _ := strings.Cut(mails[0], "\r\n\r\n")
	raw, err := base64.StdEncoding.DecodeString(strings.ReplaceAll(b64body, "\r\n", ""))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{"h.example", "■ ディスクの空き", "■ バックアップ", "■ Tailscale の接続", "直し方: "} {
		if !strings.Contains(text, want) {
			t.Errorf("本文に %q が無い: %s", want, text)
		}
	}
	if strings.Contains(text, "■ 証明書の期限") {
		t.Errorf("正常な項目が本文にある: %s", text)
	}
}
