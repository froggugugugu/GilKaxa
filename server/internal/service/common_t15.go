// Package service は gilkaxad の業務ルール(メンバー・招待・同期・版管理)。依存は store だけ(ARCH §3.1)。
//
// 時計は store.Clock で注入する(NFR-010)。サーバーは暗号文・公開鍵・署名をそのまま保存するだけで、
// 復号や署名生成に必要な鍵を持たない(libsodium / nacl を import しない)。
package service

import (
	"errors"
	"fmt"
)

// T15(招待・メンバー・承認)が返すエラー。API 層が errors.Is / errors.As でステータスに変換する。
var (
	// ErrInviteInvalid は招待が無い・使用済み・期限切れのいずれか。理由は区別しない(FR-010)。
	ErrInviteInvalid = errors.New("service: invite invalid")
	// ErrAdminExists は管理者が既に居る(A-01)。
	ErrAdminExists = errors.New("service: admin already exists")
	// ErrIDConflict はメンバー・端末・保管庫の ID が既に使われている。
	ErrIDConflict = errors.New("service: id already exists")
	// ErrNotAdmin は呼び出し元が管理者ではない。
	ErrNotAdmin = errors.New("service: admin required")
	// ErrMemberNotFound は対象メンバーが居ない。
	ErrMemberNotFound = errors.New("service: member not found")
	// ErrNonceReused は redeem の署名ノンスが再利用された。
	ErrNonceReused = errors.New("service: nonce reused")
)

// InputError は入力の形式・組み合わせの不正(HTTP 400)。Msg は内容を含まない英語の定型文。
type InputError struct{ Msg string }

func (e *InputError) Error() string { return "service: invalid input: " + e.Msg }

func badInput(format string, a ...any) error { return &InputError{Msg: fmt.Sprintf(format, a...)} }
