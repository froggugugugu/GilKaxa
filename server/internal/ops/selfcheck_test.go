package ops

import (
	"bytes"
	"context"
	"errors"
	"io/fs"
	"log/slog"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"

	"gilkaxa/server/internal/store"
)

const scNow = int64(1_800_000_000)

// fakeNotifier は通知の呼び出しを記録する。
type fakeNotifier struct {
	calls [][]SelfCheckItem
	err   error
}

func (f *fakeNotifier) NotifySelfCheck(_ context.Context, _ time.Time, items []SelfCheckItem) error {
	f.calls = append(f.calls, append([]SelfCheckItem(nil), items...))
	return f.err
}

func ipNets(cidrs ...string) func() ([]net.Addr, error) {
	return func() ([]net.Addr, error) {
		var out []net.Addr
		for _, c := range cidrs {
			ip, n, err := net.ParseCIDR(c)
			if err != nil {
				return nil, err
			}
			out = append(out, &net.IPNet{IP: ip, Mask: n.Mask})
		}
		return out, nil
	}
}

// scEnv はすべて正常になるセルフチェックの環境。各テストが 1 項目ずつ異常を注入する。
type scEnv struct {
	st  *store.Store
	clk *stepClock
	cfg SelfCheckConfig
	log *bytes.Buffer
}

func newSCEnv(t *testing.T) *scEnv {
	t.Helper()
	clk := &stepClock{}
	clk.now.Store(scNow)
	st := newBackupStore(t, clk)
	ctx := context.Background()
	rcpt := "age1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq5hx4zs" // 形だけ(セルフチェックは空かどうかしか見ない)
	if err := st.Update(ctx, func(q *store.Queries) error {
		if err := q.SetAgeRecipient(ctx, &rcpt); err != nil {
			return err
		}
		return q.InsertOpsEvent(ctx, store.OpsKindBackup, "ok")
	}); err != nil {
		t.Fatal(err)
	}
	return &scEnv{st: st, clk: clk, log: &bytes.Buffer{}, cfg: SelfCheckConfig{
		DataDir: "/data", BackupDir: "/data/backups",
		CertNotAfter:   time.Unix(scNow, 0).Add(365 * 24 * time.Hour),
		StartedAt:      time.Unix(scNow, 0),
		DiskFree:       func(string) (uint64, error) { return 10 << 30, nil },
		InterfaceAddrs: ipNets("127.0.0.1/8", "172.18.0.2/16", "100.101.102.103/32"),
	}}
}

func (e *scEnv) checker(n SelfCheckNotifier) *SelfChecker {
	return NewSelfChecker(e.st, e.clk, NewLogger(e.log, slog.LevelInfo), e.cfg, n)
}

func itemOf(t *testing.T, r SelfCheckReport, id string) SelfCheckItem {
	t.Helper()
	for _, it := range r.Items {
		if it.ID == id {
			return it
		}
	}
	t.Fatalf("項目 %s が無い: %+v", id, r.Items)
	return SelfCheckItem{}
}

// 4 項目がこの順で確認され、すべて正常なら直し方は付かない。結果は Latest で読める。
func TestSelfCheckAllOK(t *testing.T) {
	e := newSCEnv(t)
	c := e.checker(nil)
	if _, ok := c.Latest(); ok {
		t.Fatal("実行前は結果なし")
	}
	rep := c.Run(context.Background())
	if !rep.OK() || rep.CheckedAt != scNow || len(rep.Items) != 4 {
		t.Fatalf("結果 = %+v", rep)
	}
	for i, id := range []string{SelfCheckDisk, SelfCheckBackup, SelfCheckCert, SelfCheckTailscale} {
		it := rep.Items[i]
		if it.ID != id || !it.OK || it.Code != "ok" || it.Message == "" || it.Fix != "" || it.Title == "" {
			t.Errorf("#%d = %+v", i, it)
		}
	}
	got, ok := c.Latest()
	if !ok || got.CheckedAt != scNow || len(got.Items) != 4 {
		t.Fatalf("Latest = %+v, %v", got, ok)
	}
}

// 各項目に異常を注入すると、その項目だけが異常になり、直し方の文言が付く。
func TestSelfCheckDetectsEachFailure(t *testing.T) {
	ctx := context.Background()
	insert := func(e *scEnv, kind string) {
		if err := e.st.Update(ctx, func(q *store.Queries) error { return q.InsertOpsEvent(ctx, kind, "x") }); err != nil {
			t.Fatal(err)
		}
	}
	cases := []struct {
		name   string
		id     string
		code   string
		inject func(e *scEnv)
		inMsg  string // 文言(状態 + 直し方)に含まれるはずの語
	}{
		{"ディスクの空きが下限未満", SelfCheckDisk, "disk_low", func(e *scEnv) {
			e.cfg.DiskFree = func(string) (uint64, error) { return 200 << 20, nil }
		}, "200 MB"},
		{"バックアップ先だけ空きが無い", SelfCheckDisk, "disk_low", func(e *scEnv) {
			e.cfg.DiskFree = func(p string) (uint64, error) {
				if p == "/data/backups" {
					return 0, nil
				}
				return 10 << 30, nil
			}
		}, "GILKAXA_BACKUP_DAILY"},
		{"下限の設定が効く", SelfCheckDisk, "disk_low", func(e *scEnv) { e.cfg.DiskMinFree = 20 << 30 }, "20480 MB"},
		{"空きを読めない", SelfCheckDisk, "disk_unknown", func(e *scEnv) {
			e.cfg.DiskFree = func(string) (uint64, error) { return 0, errors.New("statfs") }
		}, "docker compose"},
		{"データの場所だけ読めない(バックアップ先が読めても隠さない)", SelfCheckDisk, "disk_unknown", func(e *scEnv) {
			e.cfg.DiskFree = func(p string) (uint64, error) {
				if p == "/data" {
					return 0, errors.New("statfs")
				}
				return 10 << 30, nil
			}
		}, "確認できませんでした"},
		{"バックアップ先が読めない(無いだけではない失敗)", SelfCheckDisk, "disk_unknown", func(e *scEnv) {
			e.cfg.DiskFree = func(p string) (uint64, error) {
				if p == "/data/backups" {
					return 0, errors.New("permission denied")
				}
				return 10 << 30, nil
			}
		}, "GILKAXA_BACKUP_DIR"},
		{"片方が少なく、片方が読めない", SelfCheckDisk, "disk_low", func(e *scEnv) {
			e.cfg.DiskFree = func(p string) (uint64, error) {
				if p == "/data" {
					return 0, errors.New("statfs")
				}
				return 3 << 20, nil
			}
		}, "一部の場所の空きは確認できませんでした"},
		{"バックアップが未設定", SelfCheckBackup, "backup_not_configured", func(e *scEnv) {
			if err := e.st.Update(ctx, func(q *store.Queries) error { return q.SetAgeRecipient(ctx, nil) }); err != nil {
				t.Fatal(err)
			}
		}, "GILKAXA_AGE_RECIPIENT"},
		{"最後のバックアップが失敗", SelfCheckBackup, "backup_failed", func(e *scEnv) { insert(e, store.OpsKindBackupFailed) }, "docker compose logs gilkaxad"},
		{"最後の成功が古い", SelfCheckBackup, "backup_stale", func(e *scEnv) { e.clk.now.Store(scNow + 49*3600) }, "docker compose restart gilkaxad"},
		{"一度も成功していない(猶予の後)", SelfCheckBackup, "backup_never", func(e *scEnv) {
			if err := e.st.Update(ctx, func(q *store.Queries) error { _, err := q.PurgeOpsEvents(ctx, scNow+1); return err }); err != nil {
				t.Fatal(err)
			}
			e.clk.now.Store(scNow + 3601)
		}, "1 回も"},
		{"証明書の期限が近い", SelfCheckCert, "cert_expiring", func(e *scEnv) { e.cfg.CertNotAfter = time.Unix(scNow, 0).Add(29 * 24 * time.Hour) }, "残り 29 日"},
		{"証明書の期限切れ", SelfCheckCert, "cert_expired", func(e *scEnv) { e.cfg.CertNotAfter = time.Unix(scNow, 0) }, "指紋"},
		{"tailnet のアドレスが無い", SelfCheckTailscale, "tailscale_no_address", func(e *scEnv) {
			e.cfg.InterfaceAddrs = ipNets("127.0.0.1/8", "172.18.0.2/16", "100.128.0.1/32", "fd00::1/64")
		}, "ops/tailscale.md"},
		{"アドレスを読めない", SelfCheckTailscale, "tailscale_unknown", func(e *scEnv) {
			e.cfg.InterfaceAddrs = func() ([]net.Addr, error) { return nil, errors.New("netlink") }
		}, "docker compose ps"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			e := newSCEnv(t)
			tc.inject(e)
			rep := e.checker(nil).Run(ctx)
			if ids := rep.FailedIDs(); len(ids) != 1 || ids[0] != tc.id {
				t.Fatalf("異常の項目 = %v(%s だけのはず): %+v", ids, tc.id, rep.Items)
			}
			it := itemOf(t, rep, tc.id)
			if it.Code != tc.code || it.Message == "" || it.Fix == "" {
				t.Fatalf("項目 = %+v", it)
			}
			if !strings.Contains(it.Message+it.Fix, tc.inMsg) {
				t.Errorf("文言に %q が無い: %s / %s", tc.inMsg, it.Message, it.Fix)
			}
		})
	}
}

// 起動直後で最初のバックアップがまだ無いあいだは、異常にしない。
func TestSelfCheckBackupGraceAfterStart(t *testing.T) {
	ctx := context.Background()
	e := newSCEnv(t)
	if err := e.st.Update(ctx, func(q *store.Queries) error { _, err := q.PurgeOpsEvents(ctx, scNow+1); return err }); err != nil {
		t.Fatal(err)
	}
	e.clk.now.Store(scNow + 3599)
	it := itemOf(t, e.checker(nil).Run(ctx), SelfCheckBackup)
	if !it.OK || it.Code != "backup_pending" {
		t.Fatalf("猶予のあいだ = %+v", it)
	}
}

// tailnet のアドレス: IPv4 は 100.64.0.0/10、IPv6 は fd7a:115c:a1e0::/48。IPv6 だけでも接続とみなす。
func TestIsTailnetAddr(t *testing.T) {
	for addr, want := range map[string]bool{
		"100.64.0.0": true, "100.127.255.255": true, "100.63.255.255": false, "100.128.0.0": false,
		"fd7a:115c:a1e0::1": true, "fd7a:115c:a1e1::1": false, "::ffff:100.100.1.1": true, "192.168.1.1": false, "127.0.0.1": false,
	} {
		if got := IsTailnetAddr(netip.MustParseAddr(addr)); got != want {
			t.Errorf("%s = %v", addr, got)
		}
	}
	e := newSCEnv(t)
	e.cfg.InterfaceAddrs = ipNets("127.0.0.1/8", "fd7a:115c:a1e0::abcd/128")
	if it := itemOf(t, e.checker(nil).Run(context.Background()), SelfCheckTailscale); !it.OK {
		t.Fatalf("IPv6 だけ = %+v", it)
	}
}

// 実物のディスクの空きの取得が動く(テストの一時ディレクトリ)。無いパスはエラー。
func TestDiskFreeReal(t *testing.T) {
	if n, err := diskFree(t.TempDir()); err != nil || n == 0 {
		t.Fatalf("diskFree = %d, %v", n, err)
	}
	if _, err := diskFree("/nonexistent-gilkaxa-selfcheck"); err == nil {
		t.Fatal("無いパスはエラーのはず")
	}
}

// ops_event には、起動時の 1 回と、異常の組が変わったときだけ記録する(定期実行のたびには増やさない)。
func TestSelfCheckRecordsOnlyOnChange(t *testing.T) {
	ctx := context.Background()
	e := newSCEnv(t)
	free := uint64(10 << 30)
	e.cfg.DiskFree = func(string) (uint64, error) { return free, nil }
	c := e.checker(nil)
	events := func() []string {
		evs, err := e.st.R.ListOpsEvents(ctx, 0, 100)
		if err != nil {
			t.Fatal(err)
		}
		var out []string
		for i := len(evs) - 1; i >= 0; i-- { // 古い順
			if strings.HasPrefix(evs[i].Kind, "self_check") {
				out = append(out, evs[i].Kind+":"+evs[i].Detail)
			}
		}
		return out
	}
	c.Run(ctx)
	c.Run(ctx)
	free = 1 << 20
	c.Run(ctx)
	c.Run(ctx)
	free = 10 << 30
	c.Run(ctx)
	got := strings.Join(events(), " ")
	if got != "self_check: self_check_failed:disk self_check:" {
		t.Fatalf("ops_event = %q", got)
	}
}

// 通知: 同じ項目の異常が 2 回続いたら 1 回だけ通知し、直って再び異常になればまた通知する。失敗したら次でやり直す。
func TestSelfCheckNotifiesAfterTwoConsecutiveFailures(t *testing.T) {
	ctx := context.Background()
	e := newSCEnv(t)
	free := uint64(1 << 20)
	e.cfg.DiskFree = func(string) (uint64, error) { return free, nil }
	n := &fakeNotifier{}
	c := e.checker(n)

	c.Run(ctx) // 1 回目: まだ通知しない(確かめ直しを求める)
	if len(n.calls) != 0 || !c.Unconfirmed() {
		t.Fatalf("1 回目: calls=%d unconfirmed=%v", len(n.calls), c.Unconfirmed())
	}
	c.Run(ctx) // 2 回目: 通知
	if len(n.calls) != 1 || len(n.calls[0]) != 1 || n.calls[0][0].ID != SelfCheckDisk || c.Unconfirmed() {
		t.Fatalf("2 回目: %+v", n.calls)
	}
	c.Run(ctx) // 続いているあいだは送り直さない
	c.Run(ctx)
	if len(n.calls) != 1 {
		t.Fatalf("送り直した: %d", len(n.calls))
	}
	free = 10 << 30
	c.Run(ctx) // 直った(通知なし)
	free = 1 << 20
	c.Run(ctx)
	c.Run(ctx) // 再び 2 回続いた
	if len(n.calls) != 2 {
		t.Fatalf("再発の通知: %d", len(n.calls))
	}
	// 1 回だけの異常(次に直る)は通知しない
	e2 := newSCEnv(t)
	flaky := true
	e2.cfg.InterfaceAddrs = func() ([]net.Addr, error) {
		if flaky {
			return nil, nil
		}
		return ipNets("100.100.0.1/32")()
	}
	n2 := &fakeNotifier{}
	c2 := e2.checker(n2)
	c2.Run(ctx)
	flaky = false
	c2.Run(ctx)
	c2.Run(ctx)
	if len(n2.calls) != 0 || c2.Unconfirmed() {
		t.Fatalf("一時的な異常で通知した: %+v", n2.calls)
	}
	// 送信に失敗したら、次の実行でもう一度試す
	e3 := newSCEnv(t)
	e3.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	n3 := &fakeNotifier{err: errors.New("smtp down")}
	c3 := e3.checker(n3)
	c3.Run(ctx)
	c3.Run(ctx)
	c3.Run(ctx)
	if len(n3.calls) != 2 {
		t.Fatalf("失敗後のやり直し: %d", len(n3.calls))
	}
	n3.err = nil
	c3.Run(ctx)
	c3.Run(ctx)
	if len(n3.calls) != 3 {
		t.Fatalf("成功後は送り直さない: %d", len(n3.calls))
	}
}

// 通知先が無い(メール未設定)ときは、異常が続いても何も送らず、動作も変わらない。
func TestSelfCheckWithoutNotifier(t *testing.T) {
	e := newSCEnv(t)
	e.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	c := e.checker(nil)
	for i := 0; i < 3; i++ {
		if rep := c.Run(context.Background()); rep.OK() {
			t.Fatal("異常のはず")
		}
	}
	if strings.Contains(e.log.String(), "通知メール") {
		t.Fatalf("通知のログが出ている: %s", e.log.String())
	}
}

// ログには成否と項目の ID だけが出る(伏せ字にならない = 許可リストにある。文言やパスは出さない)。
func TestSelfCheckLogHasOnlyIDs(t *testing.T) {
	e := newSCEnv(t)
	e.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	e.cfg.InterfaceAddrs = ipNets("127.0.0.1/8")
	e.checker(nil).Run(context.Background())
	out := e.log.String()
	if !strings.Contains(out, `"self_check_failed":"disk,tailscale"`) || !strings.Contains(out, `"self_check_ok":false`) {
		t.Fatalf("ログ = %s", out)
	}
	if strings.Contains(out, RedactedValue) {
		t.Fatalf("許可リストに無い属性がある: %s", out)
	}
}

func TestCertNotAfter(t *testing.T) {
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	c, _, err := LoadOrCreateCert(t.TempDir(), "h.example", now)
	if err != nil {
		t.Fatal(err)
	}
	got, err := CertNotAfter(c.Certificate[0])
	if err != nil || !got.Equal(now.Add(certValidity)) {
		t.Fatalf("NotAfter = %v, %v", got, err)
	}
	if _, err := CertNotAfter([]byte("x")); err == nil {
		t.Fatal("壊れた DER はエラーのはず")
	}
}

// バックアップ先がまだ無い(最初のバックアップの前)だけなら、データの場所の空きで判定して正常にする。
func TestSelfCheckDiskIgnoresMissingBackupDir(t *testing.T) {
	e := newSCEnv(t)
	e.cfg.DiskFree = func(p string) (uint64, error) {
		if p == "/data/backups" {
			return 0, &fs.PathError{Op: "statfs", Path: p, Err: fs.ErrNotExist}
		}
		return 10 << 30, nil
	}
	if it := itemOf(t, e.checker(nil).Run(context.Background()), SelfCheckDisk); !it.OK {
		t.Fatalf("バックアップ先が無いだけ = %+v", it)
	}
}

// 停止中(ctx が取り消し済み)の Run は何もしない: 前回の結果のまま、記録も通知も増やさない。
func TestSelfCheckRunDoesNothingAfterCancel(t *testing.T) {
	e := newSCEnv(t)
	n := &fakeNotifier{}
	c := e.checker(n)
	first := c.Run(context.Background())
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	e.clk.now.Store(scNow + 100)
	for i := 0; i < 3; i++ {
		if rep := c.Run(ctx); rep.CheckedAt != first.CheckedAt || !rep.OK() {
			t.Fatalf("取り消し後の結果 = %+v", rep)
		}
	}
	if got, _ := c.Latest(); got.CheckedAt != first.CheckedAt || !got.OK() {
		t.Fatalf("Latest = %+v", got)
	}
	evs, err := e.st.R.ListOpsEvents(context.Background(), 0, 100)
	if err != nil {
		t.Fatal(err)
	}
	cnt := 0
	for _, ev := range evs {
		if strings.HasPrefix(ev.Kind, "self_check") {
			cnt++
		}
	}
	if cnt != 1 || len(n.calls) != 0 || c.Unconfirmed() {
		t.Fatalf("記録 = %d 件, 通知 = %d 回", cnt, len(n.calls))
	}
}

// 再起動(新しい SelfChecker)では連続の回数と通知済みの印を数え直す。異常が続いていれば、確かめ直しの後にもう一度通知する
// (再起動後の知らせ直し。設計として許容: ops/setup.md §7.1)。
func TestSelfCheckRenotifiesAfterRestart(t *testing.T) {
	ctx := context.Background()
	e := newSCEnv(t)
	e.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	n := &fakeNotifier{}
	c1 := e.checker(n)
	c1.Run(ctx)
	c1.Run(ctx)
	c1.Run(ctx)
	if len(n.calls) != 1 {
		t.Fatalf("再起動の前 = %d 回", len(n.calls))
	}
	c2 := e.checker(n) // 再起動
	c2.Run(ctx)
	if len(n.calls) != 1 {
		t.Fatalf("再起動の直後(1 回目)で通知した: %d 回", len(n.calls))
	}
	c2.Run(ctx)
	c2.Run(ctx)
	if len(n.calls) != 2 {
		t.Fatalf("再起動の後 = %d 回(2 のはず)", len(n.calls))
	}
}

// Latest / Unconfirmed は Run と並行に呼んでよい(-race で確かめる対象)。
func TestSelfCheckConcurrentReaders(t *testing.T) {
	e := newSCEnv(t)
	e.cfg.DiskFree = func(string) (uint64, error) { return 0, nil }
	c := e.checker(nil)
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < 200; i++ {
			c.Latest()
			c.Unconfirmed()
		}
	}()
	for i := 0; i < 5; i++ {
		c.Run(context.Background())
	}
	<-done
}

// 家族リカバリーの断片(5 つ目の項目): 口が渡されたときだけ出る。開けない断片があれば異常にし、直し方を付ける。
func TestSelfCheckFamilyShares(t *testing.T) {
	ctx := context.Background()
	e := newSCEnv(t)
	total, bad, failure := 3, 0, error(nil)
	e.cfg.FamilyShares = func(context.Context) (int, int, error) { return total, bad, failure }
	c := e.checker(nil)
	rep := c.Run(ctx)
	if len(rep.Items) != 5 || rep.Items[4].ID != SelfCheckFamilyRecovery || !rep.OK() {
		t.Fatalf("結果 = %+v", rep)
	}
	if it := rep.Items[4]; it.Code != "ok" || it.Fix != "" || !strings.Contains(it.Message, "3 件") {
		t.Fatalf("正常 = %+v", it)
	}
	bad = 2
	rep = c.Run(ctx)
	it := itemOf(t, rep, SelfCheckFamilyRecovery)
	if it.OK || it.Code != "family_recovery_unreadable" || !strings.Contains(it.Message, "3 件のうち 2 件") || !strings.Contains(it.Fix, "server_secret") {
		t.Fatalf("開けない断片 = %+v", it)
	}
	if ids := rep.FailedIDs(); len(ids) != 1 || ids[0] != SelfCheckFamilyRecovery {
		t.Fatalf("異常の項目 = %v", ids)
	}
	bad, failure = 0, errors.New("db")
	if it := itemOf(t, c.Run(ctx), SelfCheckFamilyRecovery); it.OK || it.Code != "family_recovery_unknown" || it.Fix == "" {
		t.Fatalf("読めない = %+v", it)
	}
	total, failure = 0, nil
	if it := itemOf(t, c.Run(ctx), SelfCheckFamilyRecovery); !it.OK {
		t.Fatalf("設定が 1 件も無い = %+v", it)
	}
}
