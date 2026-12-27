// Package api は gilkaxad の HTTP API。
//
// # ルート登録の仕組み(T15〜T18 向け)
//
// router.go を編集せずにエンドポイントを足せる。自分のファイルに次を書く:
//
//	func init() { RegisterModule(registerInvites) }
//
//	func registerInvites(mux *http.ServeMux, d Deps) {
//		mux.HandleFunc("POST /v1/invites/{token}/redeem", func(w http.ResponseWriter, r *http.Request) { ... })
//	}
//
// 規則:
//   - パターンは必ず "METHOD /path" の形(メソッド違いが JSON の 405 になる)。
//   - 本文は ReadBody で読む(1 MiB 上限。超過は JSON の 413)。応答は WriteJSON / WriteError。HTML は返さない。
//   - X-GK-Proto の検証は NewRouter が外側で行う(GET /v1/hello を除く全ルート)。モジュールは意識しない。
//   - 署名認証(T12)は各モジュールがハンドラを包んで適用する。
//   - store など追加の依存が要るモジュールは、init ではなく main から
//     NewRouter(deps, 追加の Module...) で渡す(クロージャで依存を捕まえる)。
//
// NewRouter は init で登録済みのモジュールと、引数のモジュールをすべて登録する。
package api

import (
	"errors"
	"io"
	"log/slog"
	"net/http"
	"path"
	"strings"

	"gilkaxa/server/internal/service"
)

// MaxBodyBytes はリクエスト本文の上限(OpenAPI: 1 MiB)。
const MaxBodyBytes = 1 << 20

// Deps はモジュールに渡す共通の依存。
type Deps struct {
	// Proto はサーバーの現行版。MinProto は受理する最小の版(現行の一つ前。M1 は現行と同じ 1)。
	Proto    int
	MinProto int
	// ServerID は meta.server_id。ServerVersion はサーバーのバージョン。
	ServerID      string
	ServerVersion string
	Logger        *slog.Logger
	// Restore は系統の識別子(restore_*)の読み出し元。hello が使う。nil なら restore_epoch = 0・全 0 の ID を返す(テスト用)。
	Restore *service.RestoreService
	// SelfCheck はセルフチェックの最新の結果を返す(GET /v1/admin/status の self_check)。nil、または結果が nil なら null を返す。
	// api は ops を import しないので、main が ops の結果をこの型に写す。
	SelfCheck func() *SelfCheckStatus
}

// SelfCheckStatus はセルフチェックの最新の結果(FR-028)。内容(アイテム・メンバーの情報・鍵)は含まない。
type SelfCheckStatus struct {
	CheckedAt int64
	Items     []SelfCheckItem
}

// SelfCheckItem はセルフチェックの 1 項目。Fix(直し方)は OK が false のときだけ応答に出す。
type SelfCheckItem struct {
	ID      string
	OK      bool
	Code    string
	Message string
	Fix     string
}

// Module は mux にルートを足す関数。
type Module func(mux *http.ServeMux, d Deps)

var modules []Module

// RegisterModule は init からモジュールを登録する(並行呼び出しは想定しない)。
func RegisterModule(m Module) { modules = append(modules, m) }

func init() { RegisterModule(registerHello) }

// helloPattern は X-GK-Proto を要求しない唯一のルート。
const helloPattern = "GET /v1/hello"

// NewRouter は全モジュールを登録したハンドラを返す。
func NewRouter(d Deps, extra ...Module) http.Handler {
	if d.Logger == nil {
		d.Logger = slog.New(slog.NewTextHandler(io.Discard, nil))
	}
	mux := http.NewServeMux()
	for _, m := range modules {
		m(mux, d)
	}
	for _, m := range extra {
		m(mux, d)
	}
	return &router{mux: mux, d: d}
}

type router struct {
	mux *http.ServeMux
	d   Deps
}

func (rt *router) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	// ServeMux は "//" や "." / ".." を含むパスを HTML 本文のリダイレクトで正規化するため、先に JSON の 404 にする。
	if !isCleanPath(r.URL.Path) {
		WriteError(w, http.StatusNotFound, "not_found", "not found")
		return
	}
	h, pattern := rt.mux.Handler(r)
	if pattern == "" {
		// 未知パス(404)・未対応メソッド(405)・パス正規化の 301 など、ServeMux 組み込みの応答を JSON に置き換える。
		cw := &captureWriter{header: http.Header{}, status: http.StatusOK}
		h.ServeHTTP(cw, r)
		switch {
		case cw.status == http.StatusMethodNotAllowed:
			if allow := cw.header.Get("Allow"); allow != "" {
				w.Header().Set("Allow", allow)
			}
			WriteError(w, http.StatusMethodNotAllowed, "method_not_allowed", "method not allowed")
		case cw.status >= 300 && cw.status < 400:
			// 組み込みのリダイレクト(本文は HTML)は使わず、JSON の 404 にする。
			WriteError(w, http.StatusNotFound, "not_found", "not found")
		default:
			WriteError(w, http.StatusNotFound, "not_found", "not found")
		}
		return
	}
	if pattern != helloPattern && !checkProto(w, r, rt.d) {
		return
	}
	if r.ContentLength > MaxBodyBytes {
		WriteError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body too large")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, MaxBodyBytes)
	// ハンドラを直接呼ばず mux 経由で呼ぶ(ServeMux がパターンの値を r.PathValue に入れるため)。
	// 上で pattern != "" を確かめてあるので、選ばれるのは同じハンドラ。
	rt.mux.ServeHTTP(w, r)
}

func isCleanPath(p string) bool {
	c := path.Clean(p)
	if strings.HasSuffix(p, "/") && c != "/" {
		c += "/"
	}
	return c == p
}

// ReadBody は本文を上限付きで読む。超過時は JSON の 413 を返して ok=false。
func ReadBody(w http.ResponseWriter, r *http.Request) (body []byte, ok bool) {
	b, err := io.ReadAll(r.Body)
	if err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			WriteError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body too large")
		} else {
			WriteError(w, http.StatusBadRequest, "bad_request", "could not read request body")
		}
		return nil, false
	}
	return b, true
}

// captureWriter は ServeMux 組み込み応答の状態とヘッダだけを取り出す(本文は捨てる)。
type captureWriter struct {
	header http.Header
	status int
}

func (c *captureWriter) Header() http.Header         { return c.header }
func (c *captureWriter) Write(p []byte) (int, error) { return len(p), nil }
func (c *captureWriter) WriteHeader(s int)           { c.status = s }
