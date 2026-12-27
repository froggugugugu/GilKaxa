package ops

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net"
	"net/netip"
	"strings"
	"sync"
	"syscall"
	"time"

	"gilkaxa/server/internal/store"
)

// セルフチェック(T134 / FR-028)。
//
// 起動時と定期に 4 項目(ディスクの空き・最後のバックアップの成否・証明書の期限・Tailscale の接続)と、
// 口が渡されていれば 5 つ目(家族リカバリーのサーバーの断片を開けるか)を確かめ、
// 異常には直し方の文言を付ける。結果は GET /v1/admin/status の self_check に出る(管理者のアプリが警告を出す)。
// メールは通知先が設定されているときだけ送る。文言・ログ・メールに内容(アイテム・メンバーの情報・鍵)は入れない。

// セルフチェックの項目の ID(GET /v1/admin/status の self_check.items[].id)。
const (
	SelfCheckDisk      = "disk"
	SelfCheckBackup    = "backup"
	SelfCheckCert      = "cert"
	SelfCheckTailscale = "tailscale"
	// SelfCheckFamilyRecovery は、家族リカバリーのサーバーの断片を開けるか(SelfCheckConfig.FamilyShares があるときだけ出る 5 つ目の項目)。
	SelfCheckFamilyRecovery = "family_recovery"
)

// セルフチェックの結果を残す ops_event.kind。結果(異常の項目の組)が変わったときと起動時にだけ記録する。
// detail は異常の項目の ID をカンマでつないだもの(正常なら空)。
const (
	OpsKindSelfCheck       = "self_check"
	OpsKindSelfCheckFailed = "self_check_failed"
)

// セルフチェックの既定値。
const (
	// DefaultSelfCheckDiskMinFree はディスクの空きの下限。1 GiB(2026-12-25 人間の決定。PRD に値の指定なし)。
	DefaultSelfCheckDiskMinFree = 1 << 30
	// DefaultSelfCheckBackupMaxAge は「最後のバックアップが古い」とみなすまでの時間。日次(24 時間)の 2 回分(2026-12-25 人間の決定)。
	DefaultSelfCheckBackupMaxAge = 48 * time.Hour
	// DefaultSelfCheckBackupGrace は、起動してから最初のバックアップの結果を待つ時間(この間は記録が無くても正常とする)。
	DefaultSelfCheckBackupGrace = time.Hour
	// DefaultSelfCheckCertWarnBefore は証明書の期限の何日前から警告するか。30 日(2026-12-25 人間の決定)。
	DefaultSelfCheckCertWarnBefore = 30 * 24 * time.Hour
	// selfCheckNotifyStreak は、同じ項目の異常が何回続いたら通知するか。起動直後の一時的な異常
	// (Tailscale のサイドカーがまだ上がっていない等)でメールを出さないため、2 回目で通知する(2026-12-25 人間の決定)。
	selfCheckNotifyStreak = 2
)

// SelfCheckItem はセルフチェックの 1 項目の結果。
type SelfCheckItem struct {
	ID      string // SelfCheckDisk など
	Title   string // 項目の名前(メールの見出し用)
	OK      bool
	Code    string // 状態の種類(機械向け)。正常は "ok"
	Message string // 状態の説明
	Fix     string // 直し方(OK のときは空)
}

// SelfCheckReport は 1 回のセルフチェックの結果(項目は disk / backup / cert / tailscale の順。続けて family_recovery)。
type SelfCheckReport struct {
	CheckedAt int64
	Items     []SelfCheckItem
}

// OK はすべての項目が正常かを返す。
func (r SelfCheckReport) OK() bool { return len(r.FailedIDs()) == 0 }

// FailedIDs は異常の項目の ID を返す。
func (r SelfCheckReport) FailedIDs() []string {
	var ids []string
	for _, it := range r.Items {
		if !it.OK {
			ids = append(ids, it.ID)
		}
	}
	return ids
}

// SelfCheckNotifier は異常の通知先(メール)。未設定のときは SelfChecker に nil を渡す(何も送らない)。
type SelfCheckNotifier interface {
	// NotifySelfCheck は異常の項目 items を通知する。at は確認した時刻。
	NotifySelfCheck(ctx context.Context, at time.Time, items []SelfCheckItem) error
}

// SelfCheckConfig はセルフチェックの設定。0 の項目は既定値になる。
type SelfCheckConfig struct {
	// DataDir / BackupDir は空きを見るディレクトリ(同じなら 1 回だけ見る)。
	DataDir, BackupDir string
	// DiskMinFree は空きの下限(バイト)。
	DiskMinFree uint64
	// BackupMaxAge / BackupGrace / CertWarnBefore は上の既定値の説明を参照。
	BackupMaxAge, BackupGrace, CertWarnBefore time.Duration
	// CertNotAfter はサーバー証明書の期限。
	CertNotAfter time.Time
	// StartedAt はサーバーの起動時刻(最初のバックアップを待つ猶予の起点)。
	StartedAt time.Time

	// FamilyShares は、保存してある家族リカバリーのサーバーの断片を開いてみて、全体の件数と開けなかった件数を返す
	// (main が server_secret を使って組み立てる)。nil ならこの項目を出さない。
	FamilyShares func(ctx context.Context) (total, unreadable int, err error)

	// 以下は差し替えの口(テスト用)。nil なら実物を使う。
	// DiskFree は path のあるファイルシステムの、一般ユーザーが使える空き(バイト)を返す。
	DiskFree func(path string) (uint64, error)
	// InterfaceAddrs はこのネットワーク名前空間のインターフェースのアドレスを返す(既定は net.InterfaceAddrs)。
	InterfaceAddrs func() ([]net.Addr, error)
}

// SelfChecker はセルフチェックを実行し、最新の結果を持つ。Run は同時に 1 つだけ呼ぶ(Latest は並行に呼んでよい)。
type SelfChecker struct {
	st       *store.Store
	clock    store.Clock
	log      *slog.Logger
	cfg      SelfCheckConfig
	notifier SelfCheckNotifier

	mu       sync.Mutex // latest / streak / notified を守る
	latest   *SelfCheckReport
	streak   map[string]int  // 項目ごとの、異常が続いた回数
	notified map[string]bool // 項目ごとの、今の異常を通知済みか

	// 以下は Run だけが触る。
	ran      bool
	recorded string // 最後に ops_event へ記録した異常の組
}

// NewSelfChecker は SelfChecker を作る。notifier が nil なら通知しない。clock が nil なら実時計、log が nil なら出さない。
func NewSelfChecker(st *store.Store, clock store.Clock, log *slog.Logger, cfg SelfCheckConfig, notifier SelfCheckNotifier) *SelfChecker {
	if clock == nil {
		clock = store.SystemClock
	}
	if log == nil {
		log = slog.New(slog.DiscardHandler)
	}
	if cfg.DiskMinFree == 0 {
		cfg.DiskMinFree = DefaultSelfCheckDiskMinFree
	}
	if cfg.BackupMaxAge <= 0 {
		cfg.BackupMaxAge = DefaultSelfCheckBackupMaxAge
	}
	if cfg.BackupGrace <= 0 {
		cfg.BackupGrace = DefaultSelfCheckBackupGrace
	}
	if cfg.CertWarnBefore <= 0 {
		cfg.CertWarnBefore = DefaultSelfCheckCertWarnBefore
	}
	if cfg.StartedAt.IsZero() {
		cfg.StartedAt = clock.Now()
	}
	if cfg.DiskFree == nil {
		cfg.DiskFree = diskFree
	}
	if cfg.InterfaceAddrs == nil {
		cfg.InterfaceAddrs = net.InterfaceAddrs
	}
	return &SelfChecker{st: st, clock: clock, log: log, cfg: cfg, notifier: notifier,
		streak: map[string]int{}, notified: map[string]bool{}}
}

// Latest は最新の結果を返す。まだ 1 回も実行していなければ ok = false。
func (c *SelfChecker) Latest() (SelfCheckReport, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.latest == nil {
		return SelfCheckReport{}, false
	}
	r := *c.latest
	r.Items = append([]SelfCheckItem(nil), c.latest.Items...)
	return r, true
}

// Unconfirmed は、初めて異常になり、まだ通知の条件(連続 2 回)に達していない項目があるかを返す。
// 呼び出し側(main の定期処理)は、これが true なら短い間隔で確かめ直す。
func (c *SelfChecker) Unconfirmed() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, n := range c.streak {
		if n > 0 && n < selfCheckNotifyStreak {
			return true
		}
	}
	return false
}

// Run は 4 項目を確かめ、結果を保存して返す。
//   - 異常の組が前回と変わったとき(と最初の 1 回)に ops_event(self_check / self_check_failed)へ記録する。
//   - 同じ項目の異常が 2 回続いたら、通知先があれば 1 回だけ通知する(直って再び異常になれば、また通知する)。
//     通知に失敗したら次の Run でもう一度試す。
//   - 連続の回数と通知済みの印はメモリだけに持つ。再起動すると数え直すので、異常が続いたまま再起動すると、
//     確かめ直し(約 1 分後)でもう一度通知する(再起動後の知らせ直しとして許容。ops/setup.md §7.1)。
//   - ctx が取り消し済み(サーバーの停止中)なら何もせず、前回の結果を返す(止まりかけの DB の読み失敗を異常として残さない)。
func (c *SelfChecker) Run(ctx context.Context) SelfCheckReport {
	if ctx.Err() != nil {
		rep, _ := c.Latest()
		return rep
	}
	now := c.clock.Now()
	rep := SelfCheckReport{CheckedAt: now.Unix(), Items: []SelfCheckItem{
		c.checkDisk(), c.checkBackup(ctx, now), c.checkCert(now), c.checkTailscale(),
	}}
	if c.cfg.FamilyShares != nil {
		rep.Items = append(rep.Items, c.checkFamilyShares(ctx))
	}
	c.mu.Lock()
	c.latest = &rep
	c.mu.Unlock()

	failed := strings.Join(rep.FailedIDs(), ",")
	if rep.OK() {
		c.log.Info("セルフチェックを実行しました", "self_check_ok", true)
	} else {
		c.log.Warn("セルフチェックで異常が見つかりました(管理者のアプリの警告に直し方が出ます)", "self_check_ok", false, "self_check_failed", failed)
	}
	if !c.ran || failed != c.recorded {
		kind := OpsKindSelfCheck
		if !rep.OK() {
			kind = OpsKindSelfCheckFailed
		}
		if err := c.st.Update(ctx, func(q *store.Queries) error { return q.InsertOpsEvent(ctx, kind, failed) }); err != nil {
			if ctx.Err() == nil {
				c.log.Error("セルフチェックの結果を記録できませんでした", "err", err)
			}
		} else {
			c.ran, c.recorded = true, failed
		}
	}

	var notify []SelfCheckItem
	c.mu.Lock()
	for _, it := range rep.Items {
		if it.OK {
			c.streak[it.ID], c.notified[it.ID] = 0, false
			continue
		}
		c.streak[it.ID]++
		if c.streak[it.ID] >= selfCheckNotifyStreak && !c.notified[it.ID] {
			notify = append(notify, it)
		}
	}
	c.mu.Unlock()
	if len(notify) > 0 && c.notifier != nil {
		if err := c.notifier.NotifySelfCheck(ctx, now, notify); err != nil {
			if ctx.Err() == nil {
				c.log.Error("異常の通知メールを送れませんでした(次のセルフチェックでもう一度送ります)", "err", err)
			}
		} else {
			c.mu.Lock()
			for _, it := range notify {
				c.notified[it.ID] = true
			}
			c.mu.Unlock()
			c.log.Info("異常の通知メールを送りました", "self_check_failed", joinIDs(notify))
		}
	}
	return rep
}

// ---- 家族リカバリーの断片 ----

const titleFamilyRecovery = "家族リカバリーの断片"

// checkFamilyShares は、保存してあるサーバーの断片が今の server_secret で開くかを確かめる。
// server_secret を失う・取り違えると、全員の家族リカバリーが、使う段になって初めて失敗する(48 時間待った後)。
func (c *SelfChecker) checkFamilyShares(ctx context.Context) SelfCheckItem {
	const fix = "サーバーの秘密(DATA_DIR の server_secret)が、家族リカバリーを設定したときのものと違います。" +
		"バックアップから戻したときは、DB と一緒に server_secret も戻したかを確かめてください(ops/backup.md §6)。" +
		"元の server_secret を戻せないときは、家族リカバリーを使っている人が、アプリの設定から設定し直してください(設定し直すまで、その人の家族リカバリーは使えません)。"
	total, bad, err := c.cfg.FamilyShares(ctx)
	switch {
	case err != nil:
		return SelfCheckItem{ID: SelfCheckFamilyRecovery, Title: titleFamilyRecovery, Code: "family_recovery_unknown",
			Message: "家族リカバリーの断片を確認できませんでした。", Fix: "しばらくしても直らないときは、ホストで `docker compose logs gilkaxad` を確かめてください。"}
	case bad > 0:
		return SelfCheckItem{ID: SelfCheckFamilyRecovery, Title: titleFamilyRecovery, Code: "family_recovery_unreadable",
			Message: fmt.Sprintf("家族リカバリーの設定 %d 件のうち %d 件で、サーバーの断片を開けません。", total, bad), Fix: fix}
	}
	return okItem(SelfCheckFamilyRecovery, titleFamilyRecovery, fmt.Sprintf("家族リカバリーの断片を開けます(%d 件)。", total))
}

func joinIDs(items []SelfCheckItem) string {
	ids := make([]string, len(items))
	for i, it := range items {
		ids[i] = it.ID
	}
	return strings.Join(ids, ",")
}

func okItem(id, title, message string) SelfCheckItem {
	return SelfCheckItem{ID: id, Title: title, OK: true, Code: "ok", Message: message}
}

// ---- 1. ディスクの空き ----

const titleDisk = "ディスクの空き"

func (c *SelfChecker) checkDisk() SelfCheckItem {
	dirs := []string{c.cfg.DataDir}
	if c.cfg.BackupDir != "" && c.cfg.BackupDir != c.cfg.DataDir {
		dirs = append(dirs, c.cfg.BackupDir)
	}
	minFree, known, unreadable := uint64(0), false, false
	for i, d := range dirs {
		if d == "" {
			continue
		}
		free, err := c.cfg.DiskFree(d)
		if err != nil {
			// バックアップ先は最初のバックアップまで無いことがある(無いだけなら異常にしない)。
			// それ以外の失敗は、もう一方が読めても隠さない。
			if i == 0 || !errors.Is(err, fs.ErrNotExist) {
				unreadable = true
			}
			continue
		}
		if !known || free < minFree {
			minFree, known = free, true
		}
	}
	const mib = 1 << 20
	if known && minFree < c.cfg.DiskMinFree {
		note := ""
		if unreadable {
			note = "一部の場所の空きは確認できませんでした。"
		}
		return SelfCheckItem{ID: SelfCheckDisk, Title: titleDisk, Code: "disk_low",
			Message: fmt.Sprintf("ディスクの空きが少なくなっています(残り %d MB。下限 %d MB)。空きが無くなると保存とバックアップが失敗します。%s", minFree/mib, c.cfg.DiskMinFree/mib, note),
			Fix:     "ホストのディスクの空きを増やしてください(不要なファイルや使っていない Docker イメージの削除)。バックアップの世代を減らすには server/.env の GILKAXA_BACKUP_DAILY / GILKAXA_BACKUP_WEEKLY を小さくして `docker compose up -d gilkaxad` で再起動します(ops/backup.md)。"}
	}
	if !known || unreadable {
		return SelfCheckItem{ID: SelfCheckDisk, Title: titleDisk, Code: "disk_unknown",
			Message: "ディスクの空きを確認できませんでした(データかバックアップ先のどちらかを読めません)。",
			Fix:     "ホストで `docker compose ps` と `docker volume ls` を実行し、gilkaxad-data ボリュームがあることを確かめてください。GILKAXA_BACKUP_DIR を変えている場合は、その場所がコンテナにマウントされ、書き込めることを確かめてください。直らなければ `docker compose restart gilkaxad` で再起動してください。"}
	}
	return okItem(SelfCheckDisk, titleDisk, fmt.Sprintf("ディスクの空きは十分です(残り %d MB)。", minFree/mib))
}

// diskFree は path のあるファイルシステムの、一般ユーザーが使える空き(バイト)を返す。
func diskFree(path string) (uint64, error) {
	var s syscall.Statfs_t
	if err := syscall.Statfs(path, &s); err != nil {
		return 0, err
	}
	if s.Bsize <= 0 {
		return 0, errors.New("ファイルシステムのブロックの大きさを読めません")
	}
	return uint64(s.Bavail) * uint64(s.Bsize), nil // #nosec G115 -- Bsize は直前で正の値と確かめている
}

// ---- 2. 最後のバックアップの成否 ----

const titleBackup = "バックアップ"

func (c *SelfChecker) checkBackup(ctx context.Context, now time.Time) SelfCheckItem {
	fail := func(code, message, fix string) SelfCheckItem {
		return SelfCheckItem{ID: SelfCheckBackup, Title: titleBackup, Code: code, Message: message, Fix: fix}
	}
	const fixLogs = "ホストで `docker compose logs gilkaxad` を開き「バックアップに失敗」の行を確かめてください。多い原因はディスクの空き不足と、複製先(GILKAXA_BACKUP_COPY_DIR)に書き込めないことです。失敗したバックアップは 1 時間ごとに自動でやり直します(ops/backup.md)。"
	m, err := c.st.R.GetMeta(ctx)
	if err != nil {
		return fail("backup_unknown", "バックアップの設定を確認できませんでした。", fixLogs)
	}
	if m.AgeRecipient == nil || *m.AgeRecipient == "" {
		return fail("backup_not_configured", "バックアップが設定されていません。サーバーが壊れると保管したデータを戻せません。",
			"ops/backup.md の手順で age の鍵を作り、公開鍵(age1...)を server/.env の GILKAXA_AGE_RECIPIENT に入れて `docker compose up -d gilkaxad` で再起動してください。")
	}
	e, ok, err := c.st.R.LatestOpsEvent(ctx, store.OpsKindBackup, store.OpsKindBackupFailed)
	if err != nil {
		return fail("backup_unknown", "最後のバックアップの結果を確認できませんでした。", fixLogs)
	}
	switch {
	case !ok && now.Sub(c.cfg.StartedAt) < c.cfg.BackupGrace:
		return SelfCheckItem{ID: SelfCheckBackup, Title: titleBackup, OK: true, Code: "backup_pending", Message: "最初のバックアップを待っています。"}
	case !ok:
		return fail("backup_never", "バックアップがまだ 1 回も成功していません。", fixLogs)
	case e.Kind == store.OpsKindBackupFailed:
		return fail("backup_failed", "最後のバックアップが失敗しました("+formatTime(e.TS)+")。", fixLogs)
	case now.Sub(time.Unix(e.TS, 0)) > c.cfg.BackupMaxAge:
		return fail("backup_stale", "バックアップがしばらく作られていません(最後の成功は "+formatTime(e.TS)+")。",
			"`docker compose restart gilkaxad` で再起動すると、すぐにバックアップをやり直します。直らなければ `docker compose logs gilkaxad` の「バックアップ」の行を確かめてください(ops/backup.md)。")
	}
	return okItem(SelfCheckBackup, titleBackup, "最後のバックアップは成功しています("+formatTime(e.TS)+")。")
}

func formatTime(unix int64) string { return time.Unix(unix, 0).UTC().Format("2006-01-02 15:04 UTC") }

// ---- 3. 証明書の期限 ----

const titleCert = "証明書の期限"

func (c *SelfChecker) checkCert(now time.Time) SelfCheckItem {
	exp := c.cfg.CertNotAfter
	// 【仮定】証明書を入れ替える正式な手順は M3(FR-039。指紋の更新)で用意する。それまでの直し方は「最新版への更新」と手順書の案内に留める。
	const fix = "証明書を作り直すと指紋が変わり、すべての端末で接続のやり直しが必要になります。期限が来る前に GilKaxa のサーバーとアプリを最新版に更新し、ops/backup.md の「証明書」の説明を確かめてください。"
	day := exp.UTC().Format("2006-01-02")
	switch {
	case exp.IsZero():
		return SelfCheckItem{ID: SelfCheckCert, Title: titleCert, Code: "cert_unknown", Message: "証明書の期限を確認できませんでした。",
			Fix: "`docker compose restart gilkaxad` で再起動してください。直らなければ `docker compose logs gilkaxad` の「TLS 証明書」の行を確かめてください。"}
	case !now.Before(exp):
		return SelfCheckItem{ID: SelfCheckCert, Title: titleCert, Code: "cert_expired", Message: "サーバーの証明書の期限が切れています(" + day + ")。", Fix: fix}
	case exp.Sub(now) < c.cfg.CertWarnBefore:
		return SelfCheckItem{ID: SelfCheckCert, Title: titleCert, Code: "cert_expiring",
			Message: fmt.Sprintf("サーバーの証明書の期限が近づいています(%s。残り %d 日)。", day, int(exp.Sub(now)/(24*time.Hour))), Fix: fix}
	}
	return okItem(SelfCheckCert, titleCert, "サーバーの証明書は有効です(期限 "+day+")。")
}

// CertNotAfter は証明書(DER)の期限を返す。
func CertNotAfter(certDER []byte) (time.Time, error) {
	c, err := x509.ParseCertificate(certDER)
	if err != nil {
		return time.Time{}, fmt.Errorf("証明書の解析に失敗: %w", err)
	}
	return c.NotAfter, nil
}

// ---- 4. Tailscale の接続 ----

const titleTailscale = "Tailscale の接続"

// tailnet のアドレスの範囲(Tailscale が端末に割り当てる CGNAT の IPv4 と ULA の IPv6)。
var tailnetPrefixes = []netip.Prefix{
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("fd7a:115c:a1e0::/48"),
}

// IsTailnetAddr は ip が tailnet のアドレスの範囲にあるかを返す。
func IsTailnetAddr(ip netip.Addr) bool {
	ip = ip.Unmap()
	for _, p := range tailnetPrefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

// checkTailscale は、このネットワーク名前空間(compose ではサイドカーの tailscale と共有)に tailnet のアドレスが付いているかを見る。
// 【仮定】アドレスが付いていれば接続できているとみなす(tailscaled への問い合わせはしない。gilkaxad のコンテナからは届かないため)。
func (c *SelfChecker) checkTailscale() SelfCheckItem {
	const fix = "ホストで `docker compose ps` を実行し、tailscale コンテナが動いていることを確かめてください。止まっていれば `docker compose up -d` で起動します。動いているのに直らないときは、ops/tailscale.md の「うまくいかないとき」(§7.2)の順に確かめてください。"
	addrs, err := c.cfg.InterfaceAddrs()
	if err != nil {
		return SelfCheckItem{ID: SelfCheckTailscale, Title: titleTailscale, Code: "tailscale_unknown", Message: "Tailscale の接続を確認できませんでした。", Fix: fix}
	}
	for _, a := range addrs {
		var ip net.IP
		switch v := a.(type) {
		case *net.IPNet:
			ip = v.IP
		case *net.IPAddr:
			ip = v.IP
		}
		if addr, ok := netip.AddrFromSlice(ip); ok && IsTailnetAddr(addr) {
			return okItem(SelfCheckTailscale, titleTailscale, "Tailscale に接続しています。")
		}
	}
	return SelfCheckItem{ID: SelfCheckTailscale, Title: titleTailscale, Code: "tailscale_no_address",
		Message: "サーバーが Tailscale につながっていません(tailnet のアドレスがありません)。家族の端末からサーバーに届きません。", Fix: fix}
}
