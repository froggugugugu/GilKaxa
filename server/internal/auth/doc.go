// Package auth は端末署名認証(ARCH 付録 B.1 / §12.4、T12)。
//
// 使い方(各モジュールがハンドラを包む):
//
//	a := auth.New(auth.Config{Store: st})
//	mux.Handle("GET /v1/me", a.Require()(http.HandlerFunc(me)))
//	// ハンドラ内: p, _ := auth.FromContext(r.Context()) // p.Device / p.Member
//
// 検証順: ヘッダ解析 → 端末の存在・有効 → ±300 秒の時刻窓 → 署名検証 → ノンス記録 → メンバー状態 → レート制限。
// OpenAPI の記載(端末 → 窓 → ノンス → 署名)から、ノンスと署名だけを入れ替えている。
// 署名が正しいと確かめる前に request_nonce へ書き込まない(未認証者によるノンス表の肥大化を防ぐ)ためで、
// 複数の失敗が重なる場合(改ざん + 再利用)に返すコードだけが変わる。
//
// このパッケージは internal/api を import しない(api のモジュールが auth を import できるように)。
package auth
