package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"gilkaxa/server/internal/config"
	"gilkaxa/server/internal/ops"
	"gilkaxa/server/internal/store"
)

// testConnectInfo はテストが初回の接続情報(平文トークン)を取り出すための受け口(本番コードには持たない)。
var testConnectInfo func(ops.ConnectInfo)

// testRunOptions は clock(nil なら実時計)と testConnectInfo の転送を注入した runOptions。
func testRunOptions(clock store.Clock) runOptions {
	return runOptions{Clock: clock, OnConnectInfo: func(i ops.ConnectInfo) {
		if testConnectInfo != nil {
			testConnectInfo(i)
		}
	}}
}

// runFn は start が使う run(時計注入のテストで差し替える)。
var runFn = func(ctx context.Context, env []string, logw, stdout io.Writer) error {
	return runWithOptions(ctx, env, logw, stdout, testRunOptions(nil))
}

type syncBuf struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuf) Write(p []byte) (int, error) { s.mu.Lock(); defer s.mu.Unlock(); return s.b.Write(p) }
func (s *syncBuf) String() string              { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

// instance は起動中の gilkaxad。
type instance struct {
	addr   string
	log    *syncBuf
	stdout *syncBuf
	stop   func()
}

func start(t *testing.T, dataDir string, extra ...string) *instance {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	in := &instance{log: &syncBuf{}, stdout: &syncBuf{}}
	done := make(chan error, 1)
	env := append([]string{"GILKAXA_PUBLIC_HOST=h.example", "GILKAXA_DATA_DIR=" + dataDir, "GILKAXA_LISTEN_ADDR=127.0.0.1:0"}, extra...)
	go func() { done <- runFn(ctx, env, in.log, in.stdout) }()
	in.stop = func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("正常終了のはずが %v", err)
			}
		case <-time.After(5 * time.Second):
			t.Error("停止しない")
		}
	}
	for i := 0; i < 100 && in.addr == ""; i++ {
		time.Sleep(50 * time.Millisecond)
		for _, line := range strings.Split(in.log.String(), "\n") {
			var m struct {
				Msg  string `json:"msg"`
				Addr string `json:"addr"`
			}
			if json.Unmarshal([]byte(line), &m) == nil && m.Msg == "待受を開始しました" {
				in.addr = m.Addr
			}
		}
	}
	if in.addr == "" {
		in.stop()
		t.Fatalf("待受アドレスがログに出ない: %s", in.log.String())
	}
	return in
}

// get は指紋固定せず(自己署名)TLS で GET する。クライアントは TLS 1.3 のみ。
func get(t *testing.T, addr, path string, minV, maxV uint16) (*http.Response, error) {
	t.Helper()
	c := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true, MinVersion: minV, MaxVersion: maxV}}}
	return c.Get("https://" + addr + path)
}

func fingerprintOf(t *testing.T, addr string) string {
	t.Helper()
	conn, err := tls.Dial("tcp", addr, &tls.Config{InsecureSkipVerify: true})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	fp, err := ops.SPKIFingerprint(conn.ConnectionState().PeerCertificates[0].Raw)
	if err != nil {
		t.Fatal(err)
	}
	return fp
}

func TestRunFailsOnBadConfig(t *testing.T) {
	err := run(context.Background(), []string{}, &bytes.Buffer{}, &bytes.Buffer{})
	if err == nil || !strings.Contains(err.Error(), "GILKAXA_PUBLIC_HOST") {
		t.Fatalf("設定エラーになるべき: %v", err)
	}
}

func TestRunStopsAndNoSecretInLog(t *testing.T) {
	in := start(t, t.TempDir(), "TS_AUTHKEY=tskey-SECRET")
	in.stop()
	if strings.Contains(in.log.String(), "SECRET") {
		t.Fatal("ログに秘密値")
	}
}

func TestRunServesHelloOverTLS(t *testing.T) {
	in := start(t, t.TempDir())
	defer in.stop()
	resp, err := get(t, in.addr, "/v1/hello", tls.VersionTLS13, tls.VersionTLS13)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var h map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&h); err != nil || resp.StatusCode != 200 || h["proto"] != 2.0 || h["min_proto"] != 1.0 {
		t.Fatalf("hello: %d %v %v", resp.StatusCode, h, err)
	}
	if id, _ := h["server_id"].(string); id == "" || id == "unset" {
		t.Fatalf("server_id が実値でない: %v", h["server_id"])
	}
	resp2, err := get(t, in.addr, "/", tls.VersionTLS13, tls.VersionTLS13)
	if err != nil {
		t.Fatal(err)
	}
	resp2.Body.Close()
	if resp2.StatusCode != 404 || resp2.Header.Get("Content-Type") != "application/json" {
		t.Fatalf("未知パス: %d %s", resp2.StatusCode, resp2.Header.Get("Content-Type"))
	}
}

func TestRunRejectsTLS12(t *testing.T) {
	in := start(t, t.TempDir())
	defer in.stop()
	if resp, err := get(t, in.addr, "/v1/hello", tls.VersionTLS12, tls.VersionTLS12); err == nil {
		resp.Body.Close()
		t.Fatal("TLS 1.2 は拒否されるべき")
	}
}

func TestRunPlainHTTPNotServed(t *testing.T) {
	in := start(t, t.TempDir())
	defer in.stop()
	if resp, err := http.Get("http://" + in.addr + "/v1/hello"); err == nil {
		defer resp.Body.Close()
		if resp.StatusCode == 200 {
			t.Fatal("平文 HTTP で応答してはならない")
		}
	}
}

func TestFirstRunQRThenReuse(t *testing.T) {
	dir := t.TempDir()
	var captured ops.ConnectInfo
	testConnectInfo = func(i ops.ConnectInfo) { captured = i }
	defer func() { testConnectInfo = nil }()

	// 初回: QR・指紋が標準出力に出る。構造化ログには招待トークンも秘密鍵も出ない。
	in1 := start(t, dir)
	fp1 := fingerprintOf(t, in1.addr)
	out1 := in1.stdout.String()
	in1.stop()
	if captured.InviteToken == "" || captured.InviteRole != "admin" || captured.Fingerprint != fp1 || captured.URL != "https://h.example/" {
		t.Fatalf("QR の内容: %+v(指紋 %s)", captured, fp1)
	}
	if !strings.Contains(out1, fp1) || !strings.Contains(out1, "█") {
		t.Fatalf("初回の標準出力に指紋と QR が無い:\n%s", out1)
	}
	if !strings.Contains(in1.log.String(), fp1) {
		t.Fatal("初回のログに指紋が無い")
	}
	keyPEM, err := os.ReadFile(filepath.Join(dir, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	keyBody := strings.Split(strings.TrimSpace(string(keyPEM)), "\n")[1]
	for name, text := range map[string]string{"log": in1.log.String(), "stdout": out1} {
		if strings.Contains(text, "PRIVATE KEY") || strings.Contains(text, keyBody) {
			t.Fatalf("%s に秘密鍵が出ている", name)
		}
	}
	// 招待トークンは構造化ログに出ない(QR は標準出力だけ)。標準出力にも平文テキストでは出さない。
	for name, text := range map[string]string{"log": in1.log.String(), "stdout": out1} {
		if strings.Contains(text, captured.InviteToken) || strings.Contains(text, "gkx://") {
			t.Fatalf("%s に招待トークン / ペイロードの平文が出ている", name)
		}
	}

	// 2 回目: 同じ証明書を再利用し、QR は再表示しない。
	captured = ops.ConnectInfo{}
	in2 := start(t, dir)
	fp2 := fingerprintOf(t, in2.addr)
	in2.stop()
	if fp1 != fp2 {
		t.Fatalf("再起動で指紋が変わった: %s -> %s", fp1, fp2)
	}
	if in2.stdout.String() != "" || captured.InviteToken != "" {
		t.Fatalf("2 回目は QR を再表示しない: %q", in2.stdout.String())
	}
}

// listen に失敗(使用中のポート)したら、ctx が生きたままでも run は一定時間内にエラーで戻る(ジョブの待ち合わせで固まらない)。
func TestRunReturnsErrorWhenListenFails(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	runMustFail(t, "待受に失敗", "GILKAXA_LISTEN_ADDR="+ln.Addr().String())
}

// age 公開鍵の打ち間違いは起動時の設定エラーとして、一定時間内にエラーで戻る。値はエラーに含めない。
func TestRunReturnsErrorOnBadAgeRecipient(t *testing.T) {
	err := runMustFail(t, config.EnvAgeRecipient, "GILKAXA_LISTEN_ADDR=127.0.0.1:0", config.EnvAgeRecipient+"=age1typo-SECRETVALUE")
	if strings.Contains(err.Error(), "SECRETVALUE") {
		t.Fatalf("エラーに値が含まれる: %v", err)
	}
}

// runMustFail は ctx を終わらせずに run を呼び、5 秒以内に want を含むエラーで戻ることを確かめる。
func runMustFail(t *testing.T, want string, extra ...string) error {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	env := append([]string{"GILKAXA_PUBLIC_HOST=h.example", "GILKAXA_DATA_DIR=" + t.TempDir()}, extra...)
	done := make(chan error, 1)
	go func() { done <- run(ctx, env, &syncBuf{}, &syncBuf{}) }()
	select {
	case err := <-done:
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Fatalf("%q を含むエラーのはずが %v", want, err)
		}
		return err
	case <-time.After(5 * time.Second):
		t.Fatal("run がエラーで戻らない(固まっている)")
		return nil
	}
}
