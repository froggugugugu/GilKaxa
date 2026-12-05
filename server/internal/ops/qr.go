package ops

import (
	"fmt"
	"io"
	"net/url"
	"strings"

	"rsc.io/qr"
)

// ConnectInfo は接続 QR に入れる情報。
type ConnectInfo struct {
	// URL はサーバーの URL(https://<host>/)。
	URL string
	// Fingerprint は証明書の SPKI 指紋(SPKIFingerprint の形式)。
	Fingerprint string
	// ServerID は meta.server_id。
	ServerID string
	// InviteToken は招待トークン(Base64URL・パディングなし)。空なら QR に含めない。
	InviteToken string
	// InviteRole は招待の role(admin / member)。InviteToken がある時だけ使う。
	InviteRole string
}

// ServerURL は PublicHost から接続 URL(https://<host>/)を作る。tailnet 側は 443 で受ける前提(ARCH §11)。
func ServerURL(host string) string { return "https://" + host + "/" }

// Payload は QR に入れる文字列を返す(ARCH 付録 A.4 の gkx://invite)。形式:
//
//	gkx://invite?v=1&u=<URL>&fp=<SPKI 指紋(標準 Base64)>&sid=<サーバー ID>&t=<招待トークン>&r=<role>
//
// 値は URL エンコードされる。t / r は招待がある時だけ付く。管理者署名公開鍵(ak)は
// member 招待を管理者端末が作る時にアプリ側が足す(サーバーは署名公開鍵を持たない)。
func (c ConnectInfo) Payload() string {
	q := url.Values{}
	q.Set("v", "1")
	q.Set("u", c.URL)
	q.Set("fp", c.Fingerprint)
	q.Set("sid", c.ServerID)
	if c.InviteToken != "" {
		q.Set("t", c.InviteToken)
		q.Set("r", c.InviteRole)
	}
	return "gkx://invite?" + q.Encode()
}

// RenderQR は payload の QR を端末文字(半ブロック)で w に書く。
// 配色は ANSI で黒文字・白背景に固定し、端末のテーマに依存せず読み取れるようにする。
func RenderQR(w io.Writer, payload string) error {
	code, err := qr.Encode(payload, qr.M)
	if err != nil {
		return fmt.Errorf("QR の生成に失敗: %w", err)
	}
	const quiet = 2
	dark := func(x, y int) bool {
		if x < 0 || y < 0 || x >= code.Size || y >= code.Size {
			return false
		}
		return code.Black(x, y)
	}
	var b strings.Builder
	for y := -quiet; y < code.Size+quiet; y += 2 {
		b.WriteString("\x1b[30;47m")
		for x := -quiet; x < code.Size+quiet; x++ {
			top, bot := dark(x, y), dark(x, y+1)
			switch {
			case top && bot:
				b.WriteString("█")
			case top:
				b.WriteString("▀")
			case bot:
				b.WriteString("▄")
			default:
				b.WriteString(" ")
			}
		}
		b.WriteString("\x1b[0m\n")
	}
	_, err = io.WriteString(w, b.String())
	return err
}
