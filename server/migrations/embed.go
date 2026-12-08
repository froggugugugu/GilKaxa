// Package migrations は番号付き SQL(前進のみ)をバイナリに埋め込む。
// 適用処理は internal/store(T11)が担う。
package migrations

import "embed"

// FS は 0001_init.sql など、番号付きの SQL ファイルを持つ。
//
//go:embed *.sql
var FS embed.FS
