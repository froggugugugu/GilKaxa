package ops

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"fmt"
	"mime"
	"net"
	"net/smtp"
	"strings"
	"time"

	"gilkaxa/server/internal/config"
)

// 異常の通知メール(T134 / FR-028)。標準ライブラリの net/smtp だけで送る(依存を足さない)。
//
// 送るのは通知先が設定されているときだけ(NewMailNotifier は Addr が空なら nil を返す)。
// 本文はセルフチェックの項目の名前・状態・直し方と、サーバーの名前・時刻だけ。内容(アイテム・メンバーの情報・鍵)は入れない。
// 既定では TLS(465 番の最初から TLS、またはそれ以外のポートの STARTTLS)を必須にする。TLS に上げられなければ送らない。
// AllowPlaintext を明示したときだけ、認証なしの中継へ平文で送る。認証情報(ユーザー名とパスワード)は、どの設定でも TLS の上でしか送らない。

// メール送信の時間の上限(定期処理を止めないため)。
const (
	mailDialTimeout  = 10 * time.Second
	mailTotalTimeout = 30 * time.Second
	smtpsPort        = "465"
)

// MailConfig はメール通知の設定。
type MailConfig struct {
	// Addr は SMTP サーバーの host:port。空ならメールを送らない。
	Addr string
	// From は差出人、To は宛先(どちらもアドレスだけ。表示名は付けない)。
	From string
	To   []string
	// Username / Password は SMTP の認証(両方空なら認証しない)。Password は fmt / slog / JSON で値が出ない型。
	Username string
	Password config.Secret
	// AllowPlaintext は、TLS に対応しないサーバーへ平文で送ることを許す(既定は false = TLS 必須)。
	// true でも、認証情報は TLS の上でしか送らない。
	AllowPlaintext bool
	// ServerName は本文に書くサーバーの名前(GILKAXA_PUBLIC_HOST)。
	ServerName string

	// tlsConfig はテスト用(nil なら host を検証する既定の設定)。
	tlsConfig *tls.Config
	// implicitTLS はテスト用(465 番以外のポートでも最初から TLS でつなぐ)。
	implicitTLS bool
}

// MailNotifier は SelfCheckNotifier のメールの実装。
// パスワードは cfg に残さず、関数の中に持つ(fmt は非公開フィールドの String を呼ばないので、%+v で構造体ごと出しても値が出ないようにする)。
type MailNotifier struct {
	cfg      MailConfig
	password func() string
}

// NewMailNotifier はメールの通知先を作る。cfg.Addr が空(未設定)なら nil を返す(呼び出し側は通知先なしとして扱う)。
func NewMailNotifier(cfg MailConfig) *MailNotifier {
	if cfg.Addr == "" {
		return nil
	}
	pw := cfg.Password.Reveal()
	cfg.Password = ""
	return &MailNotifier{cfg: cfg, password: func() string { return pw }}
}

// NotifySelfCheck は異常の項目をメールで送る。
func (m *MailNotifier) NotifySelfCheck(ctx context.Context, at time.Time, items []SelfCheckItem) error {
	if len(items) == 0 {
		return nil
	}
	titles := make([]string, len(items))
	for i, it := range items {
		titles[i] = it.Title
	}
	var body strings.Builder
	body.WriteString(fmt.Sprintf("GilKaxa サーバー(%s)のセルフチェックで異常が見つかりました。\r\n", m.cfg.ServerName))
	body.WriteString(fmt.Sprintf("確認した時刻: %s\r\n", at.UTC().Format("2006-01-02 15:04 UTC")))
	for _, it := range items {
		body.WriteString(fmt.Sprintf("\r\n■ %s\r\n状態: %s\r\n直し方: %s\r\n", it.Title, it.Message, it.Fix))
	}
	body.WriteString("\r\n現在の状態は、管理者の GilKaxa アプリでも確認できます。\r\n" +
		"このメールは、サーバーの設定(GILKAXA_SMTP_*)に従って送っています。同じ異常が続いているあいだは、送り直しません。\r\n")
	return m.send(ctx, "[GilKaxa] サーバーの異常: "+strings.Join(titles, "、"), body.String(), at)
}

// NotifyFamilyRecovery は、家族リカバリーの要求が始まったことをメールで知らせる(ADR-004 改訂 判断 8)。
// 誰の要求かは書かない(メールは平文で届くことがある。詳しくは管理者のアプリで見る)。
func (m *MailNotifier) NotifyFamilyRecovery(ctx context.Context, at time.Time) error {
	body := fmt.Sprintf("GilKaxa サーバー(%s)で、家族リカバリーの要求がありました。\r\n", m.cfg.ServerName) +
		fmt.Sprintf("要求の時刻: %s\r\n", at.UTC().Format("2006-01-02 15:04 UTC")) +
		"\r\n48 時間たつと、復旧する人の新しい端末が保管庫を開けるようになります。\r\n" +
		"心当たりが無いときは、本人か承認者の GilKaxa アプリで止めてください。\r\n" +
		"このメールは、サーバーの設定(GILKAXA_SMTP_*)に従って送っています。\r\n"
	return m.send(ctx, "[GilKaxa] 家族リカバリーの要求がありました", body, at)
}

// NotifyFamilyRecoveryCompleted は、家族リカバリーが完了したことをメールで知らせる(ADR-004 改訂 判断 8)。誰の復旧かは書かない。
func (m *MailNotifier) NotifyFamilyRecoveryCompleted(ctx context.Context, at time.Time) error {
	body := fmt.Sprintf("GilKaxa サーバー(%s)で、家族リカバリーが完了しました。\r\n", m.cfg.ServerName) +
		fmt.Sprintf("完了の時刻: %s\r\n", at.UTC().Format("2006-01-02 15:04 UTC")) +
		"\r\n復旧した人の新しい端末が登録され、パスワードと復旧コードが置き換わりました。\r\n" +
		"心当たりが無いときは、管理者の GilKaxa アプリで、その人の端末の一覧を確かめてください。\r\n" +
		"このメールは、サーバーの設定(GILKAXA_SMTP_*)に従って送っています。\r\n"
	return m.send(ctx, "[GilKaxa] 家族リカバリーが完了しました", body, at)
}

// NotifyFamilyRecoveryUndone は、家族リカバリーの完了が取り消されたことをメールで知らせる。誰の復旧かは書かない。
func (m *MailNotifier) NotifyFamilyRecoveryUndone(ctx context.Context, at time.Time) error {
	body := fmt.Sprintf("GilKaxa サーバー(%s)で、家族リカバリーの完了が取り消されました。\r\n", m.cfg.ServerName) +
		fmt.Sprintf("取り消しの時刻: %s\r\n", at.UTC().Format("2006-01-02 15:04 UTC")) +
		"\r\n本人が、復旧の前から使っていた端末と前のパスワードで、復旧を取り消しました。\r\n" +
		"パスワードと復旧コードは復旧の前のものに戻り、復旧で登録された端末は無効になりました。\r\n" +
		"不正な復旧だった可能性があります。本人に確かめ、承認者を選び直してください。\r\n" +
		"このメールは、サーバーの設定(GILKAXA_SMTP_*)に従って送っています。\r\n"
	return m.send(ctx, "[GilKaxa] 家族リカバリーが取り消されました", body, at)
}

// message は RFC 5322 のメール(ヘッダ + Base64 の本文)を作る。
func (m *MailNotifier) message(subject, body string, at time.Time) []byte {
	var b strings.Builder
	b.WriteString(fmt.Sprintf("From: <%s>\r\n", m.cfg.From))
	b.WriteString(fmt.Sprintf("To: <%s>\r\n", strings.Join(m.cfg.To, ">, <")))
	// 符号化した語(75 文字以内)ごとに折り返す(1 行を 78 文字以内にする。RFC 5322 §2.2.3)。
	b.WriteString(fmt.Sprintf("Subject: %s\r\n", strings.ReplaceAll(mime.QEncoding.Encode("utf-8", subject), "?= =?", "?=\r\n =?")))
	b.WriteString(fmt.Sprintf("Date: %s\r\n", at.UTC().Format(time.RFC1123Z)))
	b.WriteString("MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n")
	enc := base64.StdEncoding.EncodeToString([]byte(body))
	for len(enc) > 76 {
		b.WriteString(enc[:76] + "\r\n")
		enc = enc[76:]
	}
	b.WriteString(enc + "\r\n")
	return []byte(b.String())
}

func (m *MailNotifier) send(ctx context.Context, subject, body string, at time.Time) error {
	host, port, err := net.SplitHostPort(m.cfg.Addr)
	if err != nil {
		return errors.New("SMTP サーバーの指定(host:port)が不正です")
	}
	tlsCfg := m.cfg.tlsConfig
	if tlsCfg == nil {
		tlsCfg = &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12}
	}
	ctx, cancel := context.WithTimeout(ctx, mailTotalTimeout)
	defer cancel()

	d := &net.Dialer{Timeout: mailDialTimeout}
	conn, err := d.DialContext(ctx, "tcp", m.cfg.Addr)
	if err != nil {
		return fmt.Errorf("SMTP サーバーに接続できません: %w", err)
	}
	defer conn.Close()
	// 親の ctx の取り消し(サーバーの停止)と時間切れで接続を閉じ、読み書きの途中でも戻る。
	raw := conn // 下で conn を TLS の接続に差し替えるので、閉じる対象は元の接続を別の変数で持つ
	stop := context.AfterFunc(ctx, func() { _ = raw.Close() })
	defer stop()
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	}
	encrypted := false
	if port == smtpsPort || m.cfg.implicitTLS { // 最初から TLS
		tc := tls.Client(conn, tlsCfg)
		if err := tc.HandshakeContext(ctx); err != nil {
			return fmt.Errorf("SMTP サーバーとの TLS に失敗: %w", err)
		}
		conn, encrypted = tc, true
	}
	c, err := smtp.NewClient(conn, host)
	if err != nil {
		return fmt.Errorf("SMTP の開始に失敗: %w", err)
	}
	defer c.Close()
	if !encrypted {
		if ok, _ := c.Extension("STARTTLS"); ok {
			if err := c.StartTLS(tlsCfg); err != nil {
				return fmt.Errorf("SMTP サーバーとの TLS(STARTTLS)に失敗: %w", err)
			}
			encrypted = true
		}
	}
	password := m.password()
	if !encrypted && (!m.cfg.AllowPlaintext || m.cfg.Username != "" || password != "") {
		return errors.New("SMTP サーバーが TLS に対応していないため、送りませんでした(TLS に対応したサーバーとポートを指定してください。" +
			"認証なしの中継へ平文で送るときだけ GILKAXA_SMTP_ALLOW_PLAINTEXT=true)")
	}
	if m.cfg.Username != "" || password != "" {
		if err := c.Auth(smtp.PlainAuth("", m.cfg.Username, password, host)); err != nil {
			return fmt.Errorf("SMTP の認証に失敗: %w", err)
		}
	}
	if err := c.Mail(m.cfg.From); err != nil {
		return fmt.Errorf("SMTP が差出人を受け付けません: %w", err)
	}
	for _, to := range m.cfg.To {
		if err := c.Rcpt(to); err != nil {
			return fmt.Errorf("SMTP が宛先を受け付けません: %w", err)
		}
	}
	w, err := c.Data()
	if err != nil {
		return fmt.Errorf("SMTP の本文の送信に失敗: %w", err)
	}
	if _, err := w.Write(m.message(subject, body, at)); err != nil {
		return fmt.Errorf("SMTP の本文の送信に失敗: %w", err)
	}
	if err := w.Close(); err != nil {
		return fmt.Errorf("SMTP の本文の送信に失敗: %w", err)
	}
	// 本文の終端が受理された時点で送信は成功。QUIT の失敗(応答の前に切られた等)をエラーにすると、
	// 受理済みのメールを次の周期でもう一度送ってしまう。
	_ = c.Quit()
	return nil
}
